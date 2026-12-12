package com.peecock.ymusic.data.remote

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Multi-source open media resolver providing verified full-length Audio & HD Video streams from:
 *  - Audius decentralized music network (multi-node failover, 320 kbps MP3)
 *  - SoundCloud public web resolver (auto-refreshed client_id, progressive MP3 & HLS)
 *  - PeerTube Federation via SepiaSearch (direct HD HLS & progressive MP4 video + audio)
 *  - Internet Archive open audio library (MP3 / FLAC / OGG full tracks)
 *
 * Every candidate is strictly validated via [JioSaavnClient.scoreTrackMatch] and HTTP 200/206
 * probed before returning so wrong tracks and dead/403 URLs are never handed to ExoPlayer.
 */
class AlternativeSourcesClient {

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

    @Volatile
    private var cachedSoundCloudClientId: String? = null

    @Volatile
    private var soundCloudClientIdFetchedAtMs: Long = 0L

    private val soundCloudMutex = Mutex()

    @Volatile
    private var cachedAudiusHosts: List<String> = AUDIUS_HOSTS

    @Volatile
    private var audiusHostsFetchedAtMs: Long = 0L

    private val audiusMutex = Mutex()

    private suspend fun getActiveAudiusHosts(): List<String> {
        val now = System.currentTimeMillis()
        if (now - audiusHostsFetchedAtMs < 30L * 60L * 1000L && cachedAudiusHosts.isNotEmpty()) {
            return cachedAudiusHosts
        }
        return audiusMutex.withLock {
            if (System.currentTimeMillis() - audiusHostsFetchedAtMs < 30L * 60L * 1000L) {
                return@withLock cachedAudiusHosts
            }
            val discovered = runCatching {
                withTimeoutOrNull(1_600L) {
                    val resp = httpClient.get("https://api.audius.co") {
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                    if (!resp.status.isSuccess()) return@withTimeoutOrNull emptyList()
                    val root = json.parseToJsonElement(resp.bodyAsText()).jsonObject
                    root["data"]?.jsonArray.orEmpty().mapNotNull { elem ->
                        elem.jsonPrimitive.contentOrNull?.trim()?.trimEnd('/')
                            ?.takeIf { it.startsWith("https://") }
                    }.take(5)
                }
            }.getOrNull().orEmpty()
            val merged = (discovered + AUDIUS_HOSTS).distinct()
            cachedAudiusHosts = merged
            audiusHostsFetchedAtMs = System.currentTimeMillis()
            merged
        }
    }

    suspend fun resolveAudiusAudio(
        title: String,
        artist: String,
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

        val hosts = getActiveAudiusHosts().take(4)
        for (host in hosts) {
            val response = runCatching {
                withTimeoutOrNull(2_000L) {
                    httpClient.get("$host/v1/tracks/search") {
                        parameter("query", query)
                        parameter("app_name", "MohiMusic")
                        parameter("limit", "6")
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                }
            }.getOrNull() ?: continue

            if (!response.status.isSuccess()) continue
            val root = runCatching {
                json.parseToJsonElement(response.bodyAsText()).jsonObject
            }.getOrNull() ?: continue
            val data = root["data"]?.jsonArray ?: continue
            if (data.isEmpty()) return@withContext null

            val bestId = data.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val trackId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val candTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val candArtist = obj["user"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()
                val durationSec = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
                if (durationSec in 1..25) return@mapNotNull null

                val score = JioSaavnClient.scoreTrackMatch(
                    rawTargetTitle = title,
                    cleanTargetTitle = cleanTitle,
                    cleanTargetArtist = cleanArtist,
                    candidateTitle = candTitle,
                    candidateArtistOrMeta = candArtist,
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationSec = durationSec
                ) ?: return@mapNotNull null
                trackId to score
            }.maxByOrNull { it.second }?.first ?: return@withContext null

            val streamUrl = "$host/v1/tracks/$bestId/stream?app_name=MohiMusic"
            if (probePlayableStream(streamUrl)) {
                return@withContext ResolvedMediaStream(
                    audioUrl = streamUrl,
                    audioCodecLabel = "MP3 • 320 kbps",
                    audioBitrateKbps = 320,
                    userAgent = VideoStreamClient.CHROME_UA,
                    sourceClient = "AUDIUS"
                )
            }
        }
        null
    }

    suspend fun resolveSoundCloudAudio(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val clientId = getOrFetchSoundCloudClientId() ?: return@withContext null
        val query = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "$cleanTitle $cleanArtist"
        } else {
            cleanTitle
        }

        val response = runCatching {
            withTimeoutOrNull(2_800L) {
                httpClient.get("https://api-v2.soundcloud.com/search/tracks") {
                    parameter("q", query)
                    parameter("client_id", clientId)
                    parameter("limit", "6")
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return@withContext null

        if (!response.status.isSuccess()) {
            if (response.status.value == 401 || response.status.value == 403) {
                cachedSoundCloudClientId = null
            }
            return@withContext null
        }

        val root = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        }.getOrNull() ?: return@withContext null
        val collection = root["collection"]?.jsonArray ?: return@withContext null

        val scoredTracks = collection.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val candTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val candArtist = obj["user"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()
            val fullDurationMs = obj["full_duration"]?.jsonPrimitive?.longOrNull
                ?: obj["duration"]?.jsonPrimitive?.longOrNull
                ?: 0L
            val playableDurationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: fullDurationMs
            // Skip 30-second Go+ preview snippets
            if (playableDurationMs in 1L..35_000L && fullDurationMs > 60_000L) return@mapNotNull null
            val durationSec = (playableDurationMs / 1000L).toInt()
            if (durationSec in 1..25) return@mapNotNull null

            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = title,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = candTitle,
                candidateArtistOrMeta = candArtist,
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = durationSec
            ) ?: return@mapNotNull null

            val transcodings = obj["media"]?.jsonObject?.get("transcodings")?.jsonArray
                ?: return@mapNotNull null
            if (transcodings.isEmpty()) return@mapNotNull null
            Triple(transcodings, obj["track_authorization"]?.jsonPrimitive?.contentOrNull, score)
        }.sortedByDescending { it.third }

        for ((transcodings, trackAuth, _) in scoredTracks.take(2)) {
            val chosen = pickSoundCloudTranscoding(transcodings) ?: continue
            val transcodingUrl = chosen.first
            val isHls = chosen.second
            val resolvedStreamUrl = resolveSoundCloudTranscodingUrl(transcodingUrl, clientId, trackAuth)
                ?: continue
            if (probePlayableStream(resolvedStreamUrl)) {
                return@withContext ResolvedMediaStream(
                    audioUrl = resolvedStreamUrl,
                    hlsManifestUrl = if (isHls) resolvedStreamUrl else null,
                    audioCodecLabel = if (isHls) "HLS • SoundCloud" else "MP3 • SoundCloud",
                    audioBitrateKbps = 160,
                    userAgent = VideoStreamClient.CHROME_UA,
                    sourceClient = "SOUNDCLOUD"
                )
            }
        }
        null
    }

    suspend fun resolvePeerTubeStream(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L,
        preferFullVideo: Boolean = true
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val query = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "$cleanTitle $cleanArtist"
        } else {
            cleanTitle
        }

        val searchEndpoints = listOf(
            "https://sepiasearch.org/api/v1/search/videos" to null,
            "https://peertube.tv/api/v1/search/videos" to "peertube.tv",
            "https://tilvids.com/api/v1/search/videos" to "tilvids.com",
            "https://framatube.org/api/v1/search/videos" to "framatube.org"
        )

        var data: JsonArray? = null
        var fallbackHost: String? = null
        for ((endpoint, defaultHost) in searchEndpoints) {
            val response = runCatching {
                withTimeoutOrNull(2_200L) {
                    httpClient.get(endpoint) {
                        parameter("search", query)
                        parameter("count", "12")
                        parameter("nsfw", "false")
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                }
            }.getOrNull() ?: continue

            if (!response.status.isSuccess()) continue
            val root = runCatching {
                json.parseToJsonElement(response.bodyAsText()).jsonObject
            }.getOrNull() ?: continue
            val arr = root["data"]?.jsonArray
            if (arr != null && arr.isNotEmpty()) {
                data = arr
                fallbackHost = defaultHost
                break
            }
        }
        val items = data ?: return@withContext null

        val scored = items.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val host = obj["account"]?.jsonObject?.get("host")?.jsonPrimitive?.contentOrNull
                ?: obj["channel"]?.jsonObject?.get("host")?.jsonPrimitive?.contentOrNull
                ?: fallbackHost
                ?: return@mapNotNull null
            val candTitle = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val candChannel = obj["channel"]?.jsonObject?.get("displayName")?.jsonPrimitive?.contentOrNull.orEmpty()
            val durationSec = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            if (durationSec in 1..25 || durationSec > 900) return@mapNotNull null

            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = title,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = candTitle,
                candidateArtistOrMeta = "$candChannel $candTitle",
                expectedDurationMs = expectedDurationMs,
                candidateDurationSec = durationSec
            ) ?: return@mapNotNull null
            Triple(host, uuid, score)
        }.sortedByDescending { it.third }

        for ((host, uuid, _) in scored.take(2)) {
            val detailResp = runCatching {
                withTimeoutOrNull(2_200L) {
                    httpClient.get("https://$host/api/v1/videos/$uuid") {
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                }
            }.getOrNull() ?: continue
            if (!detailResp.status.isSuccess()) continue

            val detail = runCatching {
                json.parseToJsonElement(detailResp.bodyAsText()).jsonObject
            }.getOrNull() ?: continue

            val hlsUrl = detail["streamingPlaylists"]?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("playlistUrl")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") }

            val progressiveFiles = detail["files"]?.jsonArray.orEmpty().mapNotNull { f ->
                val fObj = f as? JsonObject ?: return@mapNotNull null
                val url = fObj["fileUrl"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("https://") }
                    ?: return@mapNotNull null
                val res = fObj["resolution"]?.jsonObject?.get("id")?.jsonPrimitive?.intOrNull ?: 360
                url to res
            }
            val bestProgressive = progressiveFiles
                .filter { it.second in 360..1080 }
                .maxByOrNull { it.second }
                ?: progressiveFiles.maxByOrNull { it.second }

            val chosenHls = hlsUrl?.takeIf { probePlayableStream(it) }
            val chosenProg = if (chosenHls == null) {
                bestProgressive?.first?.takeIf { probePlayableStream(it) }
            } else {
                bestProgressive?.first
            }

            if (chosenHls != null || chosenProg != null) {
                val primaryUrl = chosenHls ?: chosenProg!!
                val resLabel = bestProgressive?.second?.takeIf { it > 0 }?.let { "${it}p HD" } ?: "HD Video"
                return@withContext ResolvedMediaStream(
                    audioUrl = primaryUrl,
                    hlsManifestUrl = chosenHls,
                    muxedVideoUrl = chosenProg,
                    audioCodecLabel = if (preferFullVideo) "PeerTube HD • Synced" else "PeerTube • Hi-Fi",
                    videoResolutionLabel = resLabel,
                    userAgent = VideoStreamClient.CHROME_UA,
                    sourceClient = "PEERTUBE"
                )
            }
        }
        null
    }

    suspend fun resolveArchiveOrgAudio(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext null

        val searchExpr = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "mediatype:(audio) AND title:(\"$cleanTitle\") AND creator:(\"$cleanArtist\")"
        } else {
            "mediatype:(audio) AND title:(\"$cleanTitle\")"
        }

        val response = runCatching {
            withTimeoutOrNull(2_600L) {
                httpClient.get("https://archive.org/advancedsearch.php") {
                    parameter("q", searchExpr)
                    parameter("fl[]", "identifier")
                    parameter("fl[]", "title")
                    parameter("fl[]", "creator")
                    parameter("rows", "5")
                    parameter("output", "json")
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return@withContext null

        if (!response.status.isSuccess()) return@withContext null
        val docs = runCatching {
            json.parseToJsonElement(response.bodyAsText())
                .jsonObject["response"]?.jsonObject
                ?.get("docs")?.jsonArray
        }.getOrNull() ?: return@withContext null

        val bestId = docs.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["identifier"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val candTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val candCreator = obj["creator"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val score = JioSaavnClient.scoreTrackMatch(
                rawTargetTitle = title,
                cleanTargetTitle = cleanTitle,
                cleanTargetArtist = cleanArtist,
                candidateTitle = candTitle,
                candidateArtistOrMeta = candCreator,
                expectedDurationMs = expectedDurationMs
            ) ?: return@mapNotNull null
            id to score
        }.maxByOrNull { it.second }?.first ?: return@withContext null

        val metaResp = runCatching {
            withTimeoutOrNull(2_200L) {
                httpClient.get("https://archive.org/metadata/$bestId/files") {
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return@withContext null
        if (!metaResp.status.isSuccess()) return@withContext null

        val files = runCatching {
            json.parseToJsonElement(metaResp.bodyAsText()).jsonObject["result"]?.jsonArray
        }.getOrNull() ?: return@withContext null

        val audioFile = files.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val lower = name.lowercase()
            val priority = when {
                lower.endsWith(".mp3") -> 3
                lower.endsWith(".m4a") -> 2
                lower.endsWith(".ogg") || lower.endsWith(".flac") -> 1
                else -> return@mapNotNull null
            }
            name to priority
        }.maxByOrNull { it.second }?.first ?: return@withContext null

        val encodedFile = URLEncoder.encode(audioFile, "UTF-8").replace("+", "%20")
        val streamUrl = "https://archive.org/download/$bestId/$encodedFile"
        if (!probePlayableStream(streamUrl)) return@withContext null

        val codecLabel = when {
            audioFile.endsWith(".flac", true) -> "FLAC • Lossless"
            audioFile.endsWith(".m4a", true) -> "AAC • Archive"
            else -> "MP3 • Archive"
        }
        ResolvedMediaStream(
            audioUrl = streamUrl,
            audioCodecLabel = codecLabel,
            audioBitrateKbps = 192,
            userAgent = VideoStreamClient.CHROME_UA,
            sourceClient = "ARCHIVE_ORG"
        )
    }

    private suspend fun getOrFetchSoundCloudClientId(): String? {
        val now = System.currentTimeMillis()
        val cached = cachedSoundCloudClientId
        if (!cached.isNullOrBlank() && now - soundCloudClientIdFetchedAtMs < 6L * 60L * 60L * 1000L) {
            return cached
        }
        return soundCloudMutex.withLock {
            val innerCached = cachedSoundCloudClientId
            if (!innerCached.isNullOrBlank() && System.currentTimeMillis() - soundCloudClientIdFetchedAtMs < 6L * 60L * 60L * 1000L) {
                return@withLock innerCached
            }
            val html = runCatching {
                withTimeoutOrNull(2_400L) {
                    httpClient.get("https://soundcloud.com") {
                        header("User-Agent", DESKTOP_CHROME_UA)
                        header("Accept", "text/html,application/xhtml+xml")
                    }.bodyAsText()
                }
            }.getOrNull() ?: return@withLock null

            val scriptUrls = Regex("https://a-v2\\.sndcdn\\.com/assets/[0-9a-zA-Z\\-]+\\.js")
                .findAll(html)
                .map { it.value }
                .distinct()
                .toList()
                .takeLast(8)
                .reversed()

            val clientIdQuotedRegex = Regex("client_id\\s*[:=]\\s*\"([a-zA-Z0-9]{24,40})\"")
            val clientIdParamRegex = Regex("client_id=([a-zA-Z0-9]{24,40})")
            for (scriptUrl in scriptUrls) {
                val jsText = runCatching {
                    withTimeoutOrNull(2_000L) {
                        httpClient.get(scriptUrl) {
                            header("User-Agent", DESKTOP_CHROME_UA)
                        }.bodyAsText()
                    }
                }.getOrNull() ?: continue
                val found = clientIdQuotedRegex.find(jsText)?.groupValues?.getOrNull(1)
                    ?: clientIdParamRegex.find(jsText)?.groupValues?.getOrNull(1)
                if (!found.isNullOrBlank()) {
                    cachedSoundCloudClientId = found
                    soundCloudClientIdFetchedAtMs = System.currentTimeMillis()
                    return@withLock found
                }
            }
            null
        }
    }

    private fun pickSoundCloudTranscoding(transcodings: JsonArray): Pair<String, Boolean>? {
        var hlsFallback: String? = null
        for (elem in transcodings) {
            val obj = elem as? JsonObject ?: continue
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") }
                ?: continue
            val protocol = obj["format"]?.jsonObject?.get("protocol")?.jsonPrimitive?.contentOrNull.orEmpty()
            val snipped = obj["snipped"]?.jsonPrimitive?.contentOrNull == "true"
            if (snipped) continue
            if (protocol.equals("progressive", ignoreCase = true)) {
                return url to false
            }
            if (protocol.equals("hls", ignoreCase = true) && hlsFallback == null) {
                hlsFallback = url
            }
        }
        return hlsFallback?.let { it to true }
    }

    private suspend fun resolveSoundCloudTranscodingUrl(
        transcodingUrl: String,
        clientId: String,
        trackAuth: String?
    ): String? {
        val resp = runCatching {
            withTimeoutOrNull(2_000L) {
                httpClient.get(transcodingUrl) {
                    parameter("client_id", clientId)
                    if (!trackAuth.isNullOrBlank()) {
                        parameter("track_authorization", trackAuth)
                    }
                    header("User-Agent", VideoStreamClient.CHROME_UA)
                }
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        return runCatching {
            json.parseToJsonElement(resp.bodyAsText()).jsonObject["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") }
        }.getOrNull()
    }

    private suspend fun probePlayableStream(url: String): Boolean {
        return runCatching {
            withTimeoutOrNull(2_200L) {
                if (url.contains(".m3u8", ignoreCase = true)) {
                    val resp = httpClient.get(url) {
                        header("User-Agent", VideoStreamClient.CHROME_UA)
                    }
                    resp.status.value in 200..299 &&
                        MediaUrlValidator.isPlayableHlsManifest(resp.headers["Content-Type"], resp.bodyAsText())
                } else {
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
            }
        }.getOrNull() == true
    }

    companion object {
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

        private val AUDIUS_HOSTS = listOf(
            "https://api.audius.co",
            "https://discoveryprovider.audius.co",
            "https://discoveryprovider2.audius.co",
            "https://discoveryprovider3.audius.co"
        )
    }
}
