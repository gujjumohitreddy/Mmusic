package com.peecock.ymusic.data.remote

import android.util.Base64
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionPool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Native Kotlin implementation of Mornye-Extension-compatible HiFi & Lossless audio providers
 * (inspired by `mornyeapp/Mornye-Extension`, `binimum/hifi-api`, and `monochrome-music/monochrome`).
 *
 * Supports:
 *  - Public & user-configured `hifi-api` / Monochrome Tidal endpoints (`/search/?s=...`, `/track/?id=...&quality=...`)
 *  - User-configured `qobuz-rest-api` endpoints (`/search`, `/download-url/{id}?quality=...`)
 *
 * Strictly native Kotlin with zero dynamic code loading (fully Play Policy compliant).
 * Every resolved stream is strictly matched by title/artist/duration and HTTP 200/206 verified.
 */
class MornyeProvidersClient(
    private val customHifiEndpointProvider: () -> String? = { null },
    private val customQobuzEndpointProvider: () -> String? = { null }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
                retryOnConnectionFailure(true)
                connectTimeout(3, TimeUnit.SECONDS)
                readTimeout(4, TimeUnit.SECONDS)
                followRedirects(true)
                followSslRedirects(true)
            }
        }
    }

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun isHealthy(host: String): Boolean {
        val until = cooldownUntilMs[host] ?: return true
        return System.currentTimeMillis() >= until
    }

    private fun markFailed(host: String) {
        cooldownUntilMs[host] = System.currentTimeMillis() + 180_000L
    }

    private fun markSucceeded(host: String) {
        cooldownUntilMs.remove(host)
    }

    suspend fun resolveHiFiAudio(
        title: String,
        artist: String,
        quality: AudioQuality = AudioQuality.AUTO,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val query = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "$cleanTitle $cleanArtist"
        } else {
            cleanTitle
        }

        // Try custom Qobuz REST endpoint first if the user configured one
        val customQobuz = normalizeEndpoint(customQobuzEndpointProvider())
        if (customQobuz != null && isHealthy(customQobuz)) {
            val qobuzStream = resolveViaQobuzRestApi(
                baseUrl = customQobuz,
                query = query,
                rawTitle = title,
                cleanTitle = cleanTitle,
                cleanArtist = cleanArtist,
                quality = quality,
                expectedDurationMs = expectedDurationMs
            )
            if (qobuzStream != null) {
                markSucceeded(customQobuz)
                return@withContext qobuzStream
            } else {
                markFailed(customQobuz)
            }
        }

        // Build candidate HiFi-API / Monochrome endpoints (user custom endpoint first, then public mirrors)
        val customHifi = normalizeEndpoint(customHifiEndpointProvider())
        val endpoints = buildList {
            if (customHifi != null) add(customHifi)
            addAll(PUBLIC_HIFI_ENDPOINTS)
        }.distinct()

        val activeEndpoints = endpoints.filter { isHealthy(it) }.ifEmpty { endpoints }.take(3)
        val qualityParam = when (quality) {
            AudioQuality.HIGH -> "LOSSLESS"
            AudioQuality.AUTO -> "HIGH"
            AudioQuality.LOW -> "LOW"
        }

        for (baseUrl in activeEndpoints) {
            val resolved = resolveViaHifiApi(
                baseUrl = baseUrl,
                query = query,
                rawTitle = title,
                cleanTitle = cleanTitle,
                cleanArtist = cleanArtist,
                qualityParam = qualityParam,
                expectedDurationMs = expectedDurationMs
            )
            if (resolved != null) {
                markSucceeded(baseUrl)
                return@withContext resolved
            } else {
                markFailed(baseUrl)
            }
        }

        null
    }

    private suspend fun resolveViaHifiApi(
        baseUrl: String,
        query: String,
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String,
        qualityParam: String,
        expectedDurationMs: Long
    ): ResolvedMediaStream? {
        val searchResp = runCatching {
            withTimeoutOrNull(2_400L) {
                httpClient.get("$baseUrl/search/") {
                    parameter("s", query)
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                    header("Accept", "application/json")
                }
            }
        }.getOrNull() ?: return null

        if (!searchResp.status.isSuccess()) return null
        val searchRoot = runCatching {
            json.parseToJsonElement(searchResp.bodyAsText())
        }.getOrNull() ?: return null

        val items = parseHifiSearchTracks(searchRoot)
        if (items.isEmpty()) return null

        val bestMatch = items.mapNotNull { item ->
            if (item.durationSec in 1..25) return@mapNotNull null
            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = rawTitle,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = item.title,
                candidateArtistOrMeta = item.artist,
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = item.durationSec
            ) ?: return@mapNotNull null
            item to score
        }.maxByOrNull { it.second }?.first ?: return null

        val trackResp = runCatching {
            withTimeoutOrNull(2_400L) {
                httpClient.get("$baseUrl/track/") {
                    parameter("id", bestMatch.id)
                    parameter("quality", qualityParam)
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                    header("Accept", "application/json")
                }
            }
        }.getOrNull() ?: return null

        if (!trackResp.status.isSuccess()) return null
        val trackRoot = runCatching {
            json.parseToJsonElement(trackResp.bodyAsText())
        }.getOrNull() ?: return null

        val streamUrl = parseHifiTrackStreamUrl(trackRoot) ?: return null
        if (!probeStreamUrl(streamUrl)) return null

        val isLossless = qualityParam == "LOSSLESS" || streamUrl.contains(".flac", ignoreCase = true)
        val label = if (isLossless) "HiFi FLAC • Lossless" else "HiFi AAC • 320 kbps"
        return ResolvedMediaStream(
            audioUrl = streamUrl,
            audioCodecLabel = label,
            audioBitrateKbps = if (isLossless) 960 else 320,
            userAgent = VideoStreamClient.CHROME_UA,
            sourceClient = "MORNYE_HIFI"
        )
    }

    private suspend fun resolveViaQobuzRestApi(
        baseUrl: String,
        query: String,
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String,
        quality: AudioQuality,
        expectedDurationMs: Long
    ): ResolvedMediaStream? {
        val searchResp = runCatching {
            withTimeoutOrNull(2_400L) {
                httpClient.get("$baseUrl/search") {
                    parameter("q", query)
                    parameter("type", "tracks")
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return null
        if (!searchResp.status.isSuccess()) return null

        val root = runCatching { json.parseToJsonElement(searchResp.bodyAsText()) }.getOrNull() ?: return null
        val tracks = parseHifiSearchTracks(root)
        val best = tracks.mapNotNull { item ->
            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = rawTitle,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = item.title,
                candidateArtistOrMeta = item.artist,
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = item.durationSec
            ) ?: return@mapNotNull null
            item to score
        }.maxByOrNull { it.second }?.first ?: return null

        val qCode = when (quality) {
            AudioQuality.HIGH -> "27"
            AudioQuality.AUTO -> "6"
            AudioQuality.LOW -> "5"
        }
        val dlResp = runCatching {
            withTimeoutOrNull(2_400L) {
                httpClient.get("$baseUrl/download-url/${best.id}") {
                    parameter("quality", qCode)
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return null
        if (!dlResp.status.isSuccess()) return null

        val dlRoot = runCatching { json.parseToJsonElement(dlResp.bodyAsText()) }.getOrNull() ?: return null
        val streamUrl = parseHifiTrackStreamUrl(dlRoot) ?: return null
        if (!probeStreamUrl(streamUrl)) return null

        return ResolvedMediaStream(
            audioUrl = streamUrl,
            audioCodecLabel = if (qCode == "5") "Qobuz MP3 • 320 kbps" else "Qobuz FLAC • Hi-Res",
            audioBitrateKbps = if (qCode == "5") 320 else 960,
            userAgent = VideoStreamClient.CHROME_UA,
            sourceClient = "MORNYE_QOBUZ"
        )
    }

    private suspend fun probeStreamUrl(url: String): Boolean {
        return runCatching {
            withTimeoutOrNull(2_000L) {
                val rangeResp = httpClient.get(url) {
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                    header("Range", "bytes=0-1")
                }
                if (rangeResp.status.value in 200..299) {
                    MediaUrlValidator.isPlayableMediaContentType(rangeResp.headers["Content-Type"])
                } else if (rangeResp.status.value == 405 || rangeResp.status.value == 416) {
                    val headResp = httpClient.head(url) {
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                    headResp.status.value in 200..299 &&
                        MediaUrlValidator.isPlayableMediaContentType(headResp.headers["Content-Type"])
                } else {
                    false
                }
            }
        }.getOrNull() == true
    }

    private fun normalizeEndpoint(raw: String?): String? {
        val trimmed = raw?.trim()?.trimEnd('/') ?: return null
        return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) trimmed else null
    }

    data class HiFiTrackCandidate(
        val id: String,
        val title: String,
        val artist: String,
        val durationSec: Int
    )

    companion object {
        private val manifestJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        val PUBLIC_HIFI_ENDPOINTS = listOf(
            "https://api.monochrome.tf",
            "https://tidal.401658.xyz",
            "https://hifi.401658.xyz",
            "https://wolf.qqdl.site"
        )

        fun parseHifiSearchTracks(root: JsonElement): List<HiFiTrackCandidate> {
            val itemsArray: JsonArray = when (root) {
                is JsonArray -> root
                is JsonObject -> {
                    root["data"]?.jsonObject?.get("items")?.jsonArray
                        ?: root["items"]?.jsonArray
                        ?: root["tracks"]?.jsonObject?.get("items")?.jsonArray
                        ?: root["tracks"]?.jsonArray
                        ?: root["data"]?.jsonObject?.get("tracks")?.jsonObject?.get("items")?.jsonArray
                        ?: return emptyList()
                }
                else -> return emptyList()
            }

            return itemsArray.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val artist = obj["artist"]?.let { a ->
                    when (a) {
                        is JsonObject -> a["name"]?.jsonPrimitive?.contentOrNull
                        else -> a.jsonPrimitive.contentOrNull
                    }
                } ?: obj["artists"]?.jsonArray?.firstOrNull()?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: obj["performer"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: ""
                val duration = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
                HiFiTrackCandidate(id = id, title = title, artist = artist, durationSec = duration)
            }
        }

        fun parseHifiTrackStreamUrl(root: JsonElement): String? {
            val candidates = mutableListOf<JsonObject>()
            when (root) {
                is JsonObject -> {
                    candidates.add(root)
                    (root["data"] as? JsonObject)?.let { candidates.add(it) }
                }
                is JsonArray -> {
                    root.forEach { elem ->
                        (elem as? JsonObject)?.let { obj ->
                            candidates.add(obj)
                            (obj["data"] as? JsonObject)?.let { candidates.add(it) }
                        }
                    }
                }
                else -> return null
            }

            // 1. Direct URL fields (`OriginalTrackUrl`, `url`, `streamUrl`)
            for (obj in candidates) {
                val direct = listOf("OriginalTrackUrl", "originalTrackUrl", "url", "streamUrl")
                    .firstNotNullOfOrNull { key ->
                        obj[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                    }
                if (direct != null) return direct
            }

            // 2. Base64-encoded JSON manifest (`manifest` -> `{"urls":["https://..."]}`)
            for (obj in candidates) {
                val manifestB64 = obj["manifest"]?.jsonPrimitive?.contentOrNull ?: continue
                val decoded = decodeBase64Utf8(manifestB64) ?: continue
                if (decoded.trimStart().startsWith("{")) {
                    val mObj = runCatching { manifestJson.parseToJsonElement(decoded).jsonObject }.getOrNull()
                    val firstUrl = mObj?.get("urls")?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("http") }
                    if (firstUrl != null) return firstUrl
                }
            }
            return null
        }

        private fun decodeBase64Utf8(encoded: String): String? {
            return runCatching {
                val bytes = try {
                    Base64.decode(encoded, Base64.DEFAULT)
                } catch (_: Throwable) {
                    java.util.Base64.getDecoder().decode(encoded)
                }
                String(bytes, Charsets.UTF_8)
            }.getOrNull()
        }
    }
}
