package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.ResolvedMediaStream
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit

data class ResolvedVideoCandidate(
    val url: String,
    val resolutionLabel: String,
    val isFullLength: Boolean,
    val isHls: Boolean,
    val source: String
)

/**
 * Resolves real, directly playable HD music video streams (HLS .m3u8 and progressive .m4v/.mp4)
 * from open public media endpoints (Dailymotion full-length music videos + Apple iTunes official
 * HD music videos) that work reliably on both phones and cloud emulators without bot-checks.
 */
class VideoStreamClient {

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

    suspend fun resolveVideoCandidates(
        title: String,
        artist: String,
        preferredVlink: String? = null,
        expectedDurationMs: Long = 0L
    ): List<ResolvedVideoCandidate> = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext emptyList()

        coroutineScope {
            val dailymotionDeferred = async {
                withTimeoutOrNull(4_500L) {
                    fetchDailymotionMusicVideo(title, cleanTitle, cleanArtist, expectedDurationMs)
                }
            }
            val itunesDeferred = async {
                withTimeoutOrNull(3_800L) {
                    fetchItunesMusicVideos(title, cleanTitle, cleanArtist)
                }.orEmpty()
            }

            val result = mutableListOf<ResolvedVideoCandidate>()

            // 1. Dailymotion full-length official HD music video (HLS .m3u8)
            dailymotionDeferred.await()?.let { result.add(it) }

            // 2. JioSaavn direct vlink if provided
            if (!preferredVlink.isNullOrBlank() && preferredVlink.startsWith("http")) {
                result.add(
                    ResolvedVideoCandidate(
                        url = preferredVlink,
                        resolutionLabel = "HD Video",
                        isFullLength = false,
                        isHls = preferredVlink.contains(".m3u8", ignoreCase = true),
                        source = "JIOSAAVN_VIDEO"
                    )
                )
            }

            // 3. Apple iTunes official HD music video clips (.m4v / .mp4)
            result.addAll(itunesDeferred.await())

            result.distinctBy { it.url }
        }
    }

    private suspend fun fetchDailymotionMusicVideo(
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String,
        expectedDurationMs: Long
    ): ResolvedVideoCandidate? = coroutineScope {
        val queries = buildList {
            if (cleanArtist.isNotBlank() && !isGenericLabel(cleanArtist)) {
                add("$cleanTitle $cleanArtist official video")
                add("$cleanTitle $cleanArtist")
            } else {
                add("$cleanTitle video song")
                add(cleanTitle)
            }
        }.distinct().take(2)

        val candidateIds = queries.map { query ->
            async {
                val response = runCatching {
                    withTimeoutOrNull(2_200L) {
                        httpClient.get("https://api.dailymotion.com/videos") {
                            parameter("search", query)
                            parameter("fields", "id,title,duration,channel")
                            parameter("limit", "12")
                            parameter("sort", "relevance")
                            header("User-Agent", CHROME_UA)
                        }
                    }
                }.getOrNull() ?: return@async emptyList()

                if (!response.status.isSuccess()) return@async emptyList()
                val root = runCatching {
                    json.parseToJsonElement(response.bodyAsText()).jsonObject
                }.getOrNull() ?: return@async emptyList()
                val list = root["list"]?.jsonArray ?: return@async emptyList()
                if (list.isEmpty()) return@async emptyList()

                scoreDailymotionCandidates(list, rawTitle, cleanTitle, cleanArtist, expectedDurationMs)
            }
        }.flatMap { it.await() }.distinct()

        for (videoId in candidateIds.take(3)) {
            val stream = fetchDailymotionMetadataStream(videoId)
            if (stream != null) return@coroutineScope stream
        }
        null
    }

    suspend fun resolveFullLengthVideoStream(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val candidate = withTimeoutOrNull(4_200L) {
            fetchDailymotionMusicVideo(title, cleanTitle, cleanArtist, expectedDurationMs)
        } ?: return@withContext null

        ResolvedMediaStream(
            audioUrl = candidate.url,
            hlsManifestUrl = if (candidate.isHls) candidate.url else null,
            muxedVideoUrl = if (!candidate.isHls) candidate.url else null,
            audioCodecLabel = "HD Video • Synced Audio",
            videoResolutionLabel = candidate.resolutionLabel,
            userAgent = CHROME_UA,
            sourceClient = candidate.source
        )
    }

    suspend fun resolveVimeoVideoStream(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val query = if (cleanArtist.isNotBlank() && !isGenericLabel(cleanArtist)) {
            "$cleanTitle $cleanArtist"
        } else {
            "$cleanTitle music video"
        }

        val searchHtml = runCatching {
            withTimeoutOrNull(2_400L) {
                httpClient.get("https://vimeo.com/search") {
                    parameter("q", query)
                    header("User-Agent", CHROME_UA)
                    header("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            }
        }.getOrNull() ?: return@withContext null

        val videoIds = Regex("\"uri\":\"/videos/(\\d{6,12})\"")
            .findAll(searchHtml)
            .map { it.groupValues[1] }
            .distinct()
            .take(3)
            .toList()

        for (videoId in videoIds) {
            val configResp = runCatching {
                withTimeoutOrNull(2_000L) {
                    httpClient.get("https://player.vimeo.com/video/$videoId/config") {
                        header("User-Agent", CHROME_UA)
                        header("Referer", "https://vimeo.com/")
                    }
                }
            }.getOrNull() ?: continue
            if (!configResp.status.isSuccess()) continue

            val root = runCatching {
                json.parseToJsonElement(configResp.bodyAsText()).jsonObject
            }.getOrNull() ?: continue

            val videoObj = root["video"]?.jsonObject ?: continue
            val candTitle = videoObj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ownerName = videoObj["owner"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
            val durationSec = videoObj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            if (durationSec in 1..25 || durationSec > 900) continue

            JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = title,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = candTitle,
                candidateArtistOrMeta = "$ownerName $candTitle",
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = durationSec
            ) ?: continue

            val files = root["request"]?.jsonObject?.get("files")?.jsonObject ?: continue
            val hlsCdns = files["hls"]?.jsonObject?.get("cdns")?.jsonObject
            val hlsUrl = hlsCdns?.values?.firstOrNull()?.jsonObject
                ?.get("url")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") }

            val progressive = files["progressive"]?.jsonArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                    ?: return@mapNotNull null
                val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 360
                url to height
            }
            val bestProg = progressive.filter { it.second in 360..1080 }.maxByOrNull { it.second }
                ?: progressive.maxByOrNull { it.second }

            val verifiedHls = hlsUrl?.takeIf { probeReachable(it, "https://vimeo.com/") }
            val verifiedProg = if (verifiedHls == null) {
                bestProg?.first?.takeIf { probeReachable(it, "https://vimeo.com/") }
            } else {
                bestProg?.first
            }

            if (verifiedHls != null || verifiedProg != null) {
                val primaryUrl = verifiedHls ?: verifiedProg!!
                val resLabel = bestProg?.second?.takeIf { it > 0 }?.let { "${it}p HD" } ?: "HD Video"
                return@withContext ResolvedMediaStream(
                    audioUrl = primaryUrl,
                    hlsManifestUrl = verifiedHls,
                    muxedVideoUrl = verifiedProg,
                    audioCodecLabel = "Vimeo HD • Synced",
                    videoResolutionLabel = resLabel,
                    userAgent = CHROME_UA,
                    sourceClient = "VIMEO"
                )
            }
        }
        null
    }

    private suspend fun probeReachable(url: String, referer: String): Boolean {
        return runCatching {
            withTimeoutOrNull(2_200L) {
                val isHls = url.contains(".m3u8", ignoreCase = true)
                val probe = httpClient.get(url) {
                    header("User-Agent", CHROME_UA)
                    header("Referer", referer)
                    if (!isHls) {
                        header("Range", "bytes=0-1")
                    }
                }
                if (probe.status.value !in 200..299) return@withTimeoutOrNull false
                if (isHls) {
                    MediaUrlValidator.isPlayableHlsManifest(probe.headers["Content-Type"], probe.bodyAsText())
                } else {
                    MediaUrlValidator.isPlayableMediaContentType(probe.headers["Content-Type"])
                }
            }
        }.getOrNull() == true
    }

    private suspend fun fetchDailymotionMetadataStream(videoId: String): ResolvedVideoCandidate? {
        val response = runCatching {
            httpClient.get("https://www.dailymotion.com/player/metadata/video/$videoId") {
                header("User-Agent", CHROME_UA)
                header("Referer", "https://www.dailymotion.com/")
                header("Accept", "application/json")
            }
        }.getOrNull() ?: return null

        if (!response.status.isSuccess()) return null
        val root = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        }.getOrNull() ?: return null

        val candidate = parseDailymotionMetadataQualities(root) ?: return null
        // Verify the HLS manifest / video stream is actually reachable (HTTP 200) before returning
        val reachable = probeReachable(candidate.url, "https://www.dailymotion.com/")
        return if (reachable) candidate else null
    }

    private suspend fun fetchItunesMusicVideos(
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String
    ): List<ResolvedVideoCandidate> = coroutineScope {
        val queries = buildList {
            if (cleanArtist.isNotBlank() && !isGenericLabel(cleanArtist)) {
                add("$cleanTitle $cleanArtist" to "IN")
                add("$cleanTitle $cleanArtist" to "US")
            }
            add(cleanTitle to "IN")
            add(cleanTitle to "US")
        }.distinct()

        val deferredLists = queries.map { (term, country) ->
            async {
                queryItunesVideoSingle(term, country, rawTitle, cleanTitle, cleanArtist)
            }
        }

        deferredLists.flatMap { it.await() }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.url }
            .take(2)
    }

    private suspend fun queryItunesVideoSingle(
        term: String,
        country: String,
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String
    ): List<Pair<ResolvedVideoCandidate, Int>> {
        val response = runCatching {
            httpClient.get("https://itunes.apple.com/search") {
                parameter("term", term)
                parameter("media", "musicVideo")
                parameter("entity", "musicVideo")
                parameter("country", country)
                parameter("limit", "6")
                header("User-Agent", CHROME_UA)
            }
        }.getOrNull() ?: return emptyList()

        if (!response.status.isSuccess()) return emptyList()
        val root = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()

        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val preview = obj["previewUrl"]?.jsonPrimitive?.contentOrNull
                ?.replace("http://", "https://")
                ?.takeIf {
                    it.startsWith("https://") &&
                        (it.contains(".m4v", ignoreCase = true) || it.contains(".mp4", ignoreCase = true))
                }
                ?: return@mapNotNull null

            val trackName = obj["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val artistName = obj["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = rawTitle,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = trackName,
                candidateArtistOrMeta = artistName
            ) ?: return@mapNotNull null

            ResolvedVideoCandidate(
                url = preview,
                resolutionLabel = "HD Video",
                isFullLength = false,
                isHls = false,
                source = "ITUNES_VIDEO"
            ) to score
        }
    }

    private fun scoreDailymotionCandidates(
        list: JsonArray,
        rawTitle: String,
        cleanTitle: String,
        cleanArtist: String,
        expectedDurationMs: Long
    ): List<String> {
        return list.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val dmTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val duration = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            val channel = obj["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()

            if (duration in 1..25 || duration > 900) return@mapNotNull null

            val baseScore = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = rawTitle,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = dmTitle,
                candidateArtistOrMeta = dmTitle,
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = duration
            ) ?: return@mapNotNull null

            val musicChannelBoost = if (channel.equals("music", ignoreCase = true)) 4 else 0
            val durationBoost = if (duration in 90..480) 3 else 0
            id to (baseScore + musicChannelBoost + durationBoost)
        }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun isGenericLabel(artist: String): Boolean = JioSaavnClient.isGenericLabel(artist)

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }
            .toSet()

    companion object {
        const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        fun parseDailymotionMetadataQualities(root: JsonObject): ResolvedVideoCandidate? {
            if (root["error"] != null) return null
            val qualities = root["qualities"] as? JsonObject ?: return null

            // Prefer adaptive HLS manifest ("auto"), then highest progressive/HLS quality
            val priorityKeys = listOf("auto", "1080", "720", "480", "380", "240")
            for (key in priorityKeys) {
                val arr = qualities[key] as? JsonArray ?: continue
                for (entry in arr) {
                    val obj = entry as? JsonObject ?: continue
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        ?: continue
                    val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val isHls = type.contains("mpegURL", ignoreCase = true) ||
                        url.contains(".m3u8", ignoreCase = true)
                    val label = when (key) {
                        "auto" -> "HD Video"
                        "1080", "720", "480", "380", "240" -> "${key}p HD"
                        else -> "HD Video"
                    }
                    return ResolvedVideoCandidate(
                        url = url.replace("http://", "https://"),
                        resolutionLabel = label,
                        isFullLength = true,
                        isHls = isHls,
                        source = "DAILYMOTION"
                    )
                }
            }
            return null
        }
    }
}
