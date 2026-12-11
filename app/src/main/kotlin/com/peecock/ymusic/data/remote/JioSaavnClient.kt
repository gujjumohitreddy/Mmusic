package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ResolvedMediaStream
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves full-length Hi-Fi AAC audio streams (up to 320 kbps) via JioSaavn's official
 * web API (with DES URL decryption) plus official HD music video streams from JioSaavn
 * vlink / iTunes Music Videos, giving instant native ExoPlayer playback for Indian and
 * global tracks even on IP ranges where YouTube direct streams require sign-in.
 */
class JioSaavnClient(
    private val videoStreamClient: VideoStreamClient = VideoStreamClient()
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(4, TimeUnit.SECONDS)
                readTimeout(5, TimeUnit.SECONDS)
                followRedirects(true)
                followSslRedirects(true)
            }
        }
    }

    suspend fun resolveStream(
        title: String,
        artist: String,
        quality: AudioQuality = AudioQuality.AUTO,
        includeVideoLookup: Boolean = false
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = cleanTrackTitle(title)
        val cleanArtist = cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        coroutineScope {
            val saavnDeferred = async {
                withTimeoutOrNull(4_500L) {
                    resolveFromJioSaavn(cleanTitle, cleanArtist, quality)
                }
            }
            val videoDeferred = if (includeVideoLookup) {
                async {
                    withTimeoutOrNull(4_500L) {
                        videoStreamClient.resolveVideoCandidates(cleanTitle, cleanArtist)
                    }.orEmpty()
                }
            } else {
                null
            }

            val saavnStream = saavnDeferred.await() ?: return@coroutineScope null
            if (!includeVideoLookup) {
                return@coroutineScope saavnStream
            }

            val videoCandidates = videoDeferred?.await().orEmpty()
            val mergedUrls = buildList {
                videoCandidates.forEach { add(it.url) }
                saavnStream.ambientVideoUrl?.takeIf { it.isNotBlank() }?.let { add(it) }
            }.distinct()

            val primaryVideo = videoCandidates.firstOrNull()
            val bestAmbientUrl = mergedUrls.firstOrNull()
            val fallbacks = mergedUrls.drop(1)

            if (!bestAmbientUrl.isNullOrBlank()) {
                saavnStream.copy(
                    ambientVideoUrl = bestAmbientUrl,
                    fallbackVideoUrls = fallbacks,
                    ambientVideoIsFullLength = primaryVideo?.isFullLength == true,
                    videoResolutionLabel = primaryVideo?.resolutionLabel
                        ?: saavnStream.videoResolutionLabel
                        ?: "HD Video"
                )
            } else {
                saavnStream
            }
        }
    }

    private suspend fun resolveFromJioSaavn(
        cleanTitle: String,
        cleanArtist: String,
        quality: AudioQuality
    ): ResolvedMediaStream? {
        val queries = buildList {
            if (cleanArtist.isNotBlank() && !cleanArtist.equals("Unknown Artist", ignoreCase = true)) {
                add("$cleanTitle $cleanArtist")
            }
            add(cleanTitle)
        }.distinct()

        for (query in queries) {
            val candidates = fetchJioSaavnSearchResults(query)
            if (candidates.isEmpty()) continue

            val best = pickBestCandidate(candidates, cleanTitle, cleanArtist) ?: continue
            val decryptedBase = decryptMediaUrl(best.encryptedUrl) ?: continue

            val preferredUrls = buildBitrateFallbackUrls(
                baseDecryptedUrl = decryptedBase,
                has320 = best.has320Kbps,
                quality = quality
            )

            val verified = selectPlayableUrl(preferredUrls) ?: continue
            val bitrateKbps = when {
                verified.contains("_320.") -> 320
                verified.contains("_160.") -> 160
                else -> 96
            }

            return ResolvedMediaStream(
                audioUrl = verified,
                ambientVideoUrl = best.vlink,
                audioCodecLabel = "AAC • $bitrateKbps kbps",
                audioBitrateKbps = bitrateKbps,
                videoResolutionLabel = if (!best.vlink.isNullOrBlank()) "HD Video" else null,
                userAgent = CHROME_UA,
                sourceClient = "JIOSAAVN"
            )
        }
        return null
    }

    private data class SaavnCandidate(
        val title: String,
        val subtitle: String,
        val encryptedUrl: String,
        val has320Kbps: Boolean,
        val vlink: String?
    )

    private suspend fun fetchJioSaavnSearchResults(query: String): List<SaavnCandidate> {
        val response = runCatching {
            httpClient.get("https://www.jiosaavn.com/api.php") {
                parameter("__call", "search.getResults")
                parameter("_format", "json")
                parameter("_marker", "0")
                parameter("api_version", "4")
                parameter("ctx", "web6dot0")
                parameter("q", query)
                parameter("p", "1")
                parameter("n", "8")
                header("User-Agent", CHROME_UA)
                header("Referer", "https://www.jiosaavn.com/")
                header("Accept", "application/json, text/plain, */*")
            }
        }.getOrNull() ?: return emptyList()

        if (!response.status.isSuccess()) return emptyList()
        val rawBody = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
        if (rawBody.isBlank()) return emptyList()

        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()

        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val moreInfo = obj["more_info"] as? JsonObject
            val encrypted = moreInfo?.get("encrypted_media_url")?.jsonPrimitive?.contentOrNull
                ?: obj["encrypted_media_url"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            if (encrypted.isBlank()) return@mapNotNull null

            val songTitle = (obj["title"]?.jsonPrimitive?.contentOrNull
                ?: obj["song"]?.jsonPrimitive?.contentOrNull
                ?: "")
                .decodeHtmlEntities()
            val subtitle = (obj["subtitle"]?.jsonPrimitive?.contentOrNull
                ?: moreInfo?.get("artistMap")?.jsonObject?.toString()
                ?: obj["primary_artists"]?.jsonPrimitive?.contentOrNull
                ?: "")
                .decodeHtmlEntities()
            val has320 = (moreInfo?.get("320kbps")?.jsonPrimitive?.contentOrNull
                ?: obj["320kbps"]?.jsonPrimitive?.contentOrNull)
                .equals("true", ignoreCase = true)
            val vlink = moreInfo?.get("vlink")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }

            SaavnCandidate(
                title = songTitle,
                subtitle = subtitle,
                encryptedUrl = encrypted,
                has320Kbps = has320,
                vlink = vlink
            )
        }
    }

    private fun pickBestCandidate(
        candidates: List<SaavnCandidate>,
        cleanTitle: String,
        cleanArtist: String
    ): SaavnCandidate? {
        val targetTitleTokens = tokenize(cleanTitle)
        val targetArtistTokens = tokenize(cleanArtist)

        return candidates.maxByOrNull { cand ->
            val candTitleTokens = tokenize(cand.title)
            val candSubTokens = tokenize(cand.subtitle)
            val titleOverlap = targetTitleTokens.count { it in candTitleTokens }
            val artistOverlap = targetArtistTokens.count { it in candSubTokens || it in candTitleTokens }
            val exactBoost = if (cand.title.equals(cleanTitle, ignoreCase = true)) 10 else 0
            val qualityBoost = if (cand.has320Kbps) 1 else 0
            (titleOverlap * 5) + (artistOverlap * 3) + exactBoost + qualityBoost
        }
    }

    private suspend fun selectPlayableUrl(urls: List<String>): String? {
        var sawTimeout = false
        for (url in urls) {
            val status = runCatching {
                withTimeoutOrNull(1_800L) {
                    val headResp = httpClient.head(url) {
                        header("User-Agent", CHROME_UA)
                    }
                    if (headResp.status.isSuccess()) {
                        200
                    } else if (headResp.status.value == 405 || headResp.status.value == 403) {
                        val rangeResp = httpClient.get(url) {
                            header("User-Agent", CHROME_UA)
                            header("Range", "bytes=0-1")
                        }
                        rangeResp.status.value
                    } else {
                        headResp.status.value
                    }
                }
            }.getOrNull()

            if (status == null) {
                sawTimeout = true
            } else if (status in 200..299) {
                return url
            }
        }
        return if (sawTimeout) urls.firstOrNull() else null
    }

    private fun buildBitrateFallbackUrls(
        baseDecryptedUrl: String,
        has320: Boolean,
        quality: AudioQuality
    ): List<String> {
        val httpsUrl = baseDecryptedUrl.replace("http://", "https://")
        val url320 = httpsUrl.replace("_96.mp4", "_320.mp4").replace("_160.mp4", "_320.mp4")
        val url160 = httpsUrl.replace("_96.mp4", "_160.mp4").replace("_320.mp4", "_160.mp4")
        val url96 = httpsUrl.replace("_320.mp4", "_96.mp4").replace("_160.mp4", "_96.mp4")

        return when (quality) {
            AudioQuality.HIGH -> if (has320) listOf(url320, url160, url96) else listOf(url160, url96)
            AudioQuality.AUTO -> if (has320) listOf(url320, url160, url96) else listOf(url160, url96)
            AudioQuality.LOW -> listOf(url96, url160)
        }.distinct()
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }
            .toSet()

    private fun String.decodeHtmlEntities(): String = this
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    companion object {
        private const val SAAVN_DES_KEY = "38346591"
        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        fun cleanTrackTitle(raw: String): String {
            var cleaned = raw
            cleaned = cleaned.replace(Regex("\\s*\\((?:official|full|lyrical|lyric|video|audio|hd|4k|extended|from\\s+[^)]*|feat\\.?[^)]*|ft\\.?[^)]*)[^)]*\\)", RegexOption.IGNORE_CASE), "")
            cleaned = cleaned.replace(Regex("\\s*\\[(?:official|full|lyrical|lyric|video|audio|hd|4k)[^\\]]*\\]", RegexOption.IGNORE_CASE), "")
            cleaned = cleaned.substringBefore("|").substringBefore(" - Official")
            return cleaned.trim().ifBlank { raw.trim() }
        }

        fun cleanArtistName(raw: String): String {
            return raw
                .removeSuffix(" - Topic")
                .substringBefore(",")
                .substringBefore("&")
                .substringBefore("feat.")
                .substringBefore("ft.")
                .trim()
        }

        fun decryptMediaUrl(encryptedUrl: String): String? {
            return runCatching {
                val keySpec = SecretKeySpec(SAAVN_DES_KEY.toByteArray(Charsets.UTF_8), "DES")
                val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, keySpec)
                val encryptedBytes = decodeBase64(encryptedUrl.trim())
                val decrypted = String(cipher.doFinal(encryptedBytes), Charsets.UTF_8).trim()
                decrypted.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            }.getOrNull()
        }

        internal fun decodeBase64(input: String): ByteArray {
            val cleaned = input.filterNot { it.isWhitespace() }
            val table = IntArray(256) { -1 }
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            for (i in alphabet.indices) {
                table[alphabet[i].code] = i
            }
            val out = ArrayList<Byte>((cleaned.length * 3) / 4)
            var buffer = 0
            var bits = 0
            for (ch in cleaned) {
                if (ch == '=') break
                val code = ch.code
                if (code >= 256) continue
                val value = table[code]
                if (value < 0) continue
                buffer = (buffer shl 6) or value
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.add(((buffer shr bits) and 0xFF).toByte())
                }
            }
            return out.toByteArray()
        }
    }
}
