package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ResolvedMediaStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Additional open-source GitHub audio & video streaming clients:
 *  - **Cobalt API** (`imputnet/cobalt`): multi-instance direct MP4 HD video & MP3/Opus audio extractor
 *  - **Hyperpipe / Piped Music** (`Hyperpipe/Hyperpipe`): open-source YouTube Music client backend
 *  - **Odysee / LBRY** (`OdyseeTeam/odysee-android`): decentralized Lighthouse + LBRY CDN MP4/HLS video & audio
 *
 * Every resolved URL is verified with an HTTP 200/206 probe before returning to ExoPlayer.
 */
class GitHubMediaClients(
    sharedOkHttpClient: OkHttpClient? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient: OkHttpClient = (sharedOkHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val probeClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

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

    /**
     * Cobalt (`imputnet/cobalt`) exact-ID direct MP4 video / MP3-Opus audio extraction.
     * Races top 3 healthy public Cobalt instances in parallel.
     */
    suspend fun resolveViaCobalt(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO,
        maxVideoHeight: Int? = null,
        preferFullVideo: Boolean = false
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val candidates = (COBALT_INSTANCES.filter { isHealthy(it) }.ifEmpty { COBALT_INSTANCES }).take(3)
        if (candidates.isEmpty()) return@withContext null

        val targetHeight = maxVideoHeight ?: when (quality) {
            AudioQuality.HIGH -> 1080
            AudioQuality.AUTO -> 720
            AudioQuality.LOW -> 480
        }

        withTimeoutOrNull(3_800L) {
            coroutineScope {
                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                candidates.forEach { baseUrl ->
                    launch {
                        val stream = withTimeoutOrNull(3_200L) {
                            fetchCobaltStream(baseUrl, videoId, targetHeight, preferFullVideo)
                        }
                        if (stream != null) markSucceeded(baseUrl) else markFailed(baseUrl)
                        results.trySend(true to stream)
                    }
                }

                var received = 0
                while (received < candidates.size) {
                    val entry = withTimeoutOrNull(3_400L) { results.receive() } ?: break
                    received++
                    val next = entry.second
                    if (next != null && (!preferFullVideo || next.hasFullVideo)) {
                        coroutineContext.cancelChildren()
                        return@coroutineScope next
                    }
                }
                coroutineContext.cancelChildren()
                null
            }
        }
    }

    private suspend fun fetchCobaltStream(
        baseUrl: String,
        videoId: String,
        targetHeight: Int,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? {
        val cleanBase = baseUrl.trimEnd('/')
        val qualityStr = when {
            targetHeight >= 1080 -> "1080"
            targetHeight >= 720 -> "720"
            targetHeight >= 480 -> "480"
            else -> "360"
        }
        val payload = buildJsonObject {
            put("url", "https://www.youtube.com/watch?v=$videoId")
            put("videoQuality", qualityStr)
            put("youtubeVideoCodec", "h264")
            put("downloadMode", if (preferFullVideo) "auto" else "audio")
            put("audioFormat", "mp3")
            put("audioBitrate", "192")
        }.toString()

        val bodyText = runCatching {
            val req = Request.Builder()
                .url("$cleanBase/")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("User-Agent", CLIENT_UA)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()
            }
        }.getOrNull() ?: return null

        val parsed = parseCobaltResponseJson(
            rawJson = bodyText,
            preferFullVideo = preferFullVideo,
            qualityLabel = "${qualityStr}p"
        ) ?: return null

        val targetUrl = if (preferFullVideo) (parsed.muxedVideoUrl ?: parsed.audioUrl) else parsed.audioUrl
        return if (verifyPlayableUrl(targetUrl)) parsed else null
    }

    /**
     * Hyperpipe (`Hyperpipe/Hyperpipe`) open-source YouTube Music client audio extractor.
     * Queries Hyperpipe backend instances for direct high-bitrate M4A/Opus audio streams.
     */
    suspend fun resolveViaHyperpipeAudio(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val candidates = (HYPERPIPE_INSTANCES.filter { isHealthy(it) }.ifEmpty { HYPERPIPE_INSTANCES }).take(3)
        if (candidates.isEmpty()) return@withContext null

        withTimeoutOrNull(3_600L) {
            coroutineScope {
                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                candidates.forEach { baseUrl ->
                    launch {
                        val stream = withTimeoutOrNull(3_000L) {
                            val cleanBase = baseUrl.trimEnd('/')
                            val body = fetchGetText("$cleanBase/streams/$videoId") ?: return@withTimeoutOrNull null
                            val parsed = parseHyperpipeStreamJson(body, quality) ?: return@withTimeoutOrNull null
                            if (verifyPlayableUrl(parsed.audioUrl)) parsed else null
                        }
                        if (stream != null) markSucceeded(baseUrl) else markFailed(baseUrl)
                        results.trySend(true to stream)
                    }
                }

                var received = 0
                while (received < candidates.size) {
                    val entry = withTimeoutOrNull(3_200L) { results.receive() } ?: break
                    received++
                    val next = entry.second
                    if (next != null) {
                        coroutineContext.cancelChildren()
                        return@coroutineScope next
                    }
                }
                coroutineContext.cancelChildren()
                null
            }
        }
    }

    /**
     * Odysee / LBRY (`OdyseeTeam/odysee-android`) decentralized video & audio streaming.
     * Searches Odysee Lighthouse, resolves via LBRY JSON-RPC, and verifies the direct MP4/HLS CDN stream.
     */
    suspend fun resolveViaOdyseeLbry(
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
        val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrDefault(query)
        val searchUrl = "https://lighthouse.odysee.tv/search?s=$encoded&size=8&from=0&nsfw=false&mediaType=video"
        val searchBody = withTimeoutOrNull(2_200L) { fetchGetText(searchUrl) } ?: return@withContext null

        val rawUris = extractOdyseeRawClaimUris(searchBody)
        val claimUrls = if (rawUris.isNotEmpty()) {
            val resolvedJson = withTimeoutOrNull(2_200L) { fetchOdyseeResolvedMetadata(rawUris.take(6)) }
            val resolvedMatches = if (!resolvedJson.isNullOrBlank()) {
                parseOdyseeResolvedClaims(
                    rawJson = resolvedJson,
                    rawTargetTitle = title,
                    cleanTargetTitle = cleanTitle,
                    cleanTargetArtist = cleanArtist,
                    expectedDurationMs = expectedDurationMs
                )
            } else {
                emptyList()
            }
            resolvedMatches.ifEmpty {
                parseOdyseeSearchClaims(
                    rawJson = searchBody,
                    rawTargetTitle = title,
                    cleanTargetTitle = cleanTitle,
                    cleanTargetArtist = cleanArtist,
                    expectedDurationMs = expectedDurationMs
                )
            }
        } else {
            emptyList()
        }
        if (claimUrls.isEmpty()) return@withContext null

        for (claimUrl in claimUrls.take(2)) {
            val streamUrl = withTimeoutOrNull(2_400L) { fetchOdyseeStreamingUrl(claimUrl) } ?: continue
            if (verifyPlayableUrl(streamUrl)) {
                val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
                return@withContext ResolvedMediaStream(
                    audioUrl = streamUrl,
                    hlsManifestUrl = if (isHls) streamUrl else null,
                    muxedVideoUrl = if (!isHls && preferFullVideo) streamUrl else null,
                    audioCodecLabel = if (preferFullVideo) "Odysee HD • Synced" else "Odysee • LBRY Audio",
                    audioBitrateKbps = 160,
                    videoResolutionLabel = if (preferFullVideo) "HD Video" else null,
                    userAgent = CLIENT_UA,
                    sourceClient = "ODYSEE_LBRY"
                )
            }
        }
        null
    }

    private fun fetchOdyseeResolvedMetadata(claimUrls: List<String>): String? {
        val rpcPayload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "resolve")
            put("params", buildJsonObject {
                put("urls", buildJsonArray {
                    claimUrls.forEach { add(JsonPrimitive(it)) }
                })
            })
        }.toString()

        return runCatching {
            val req = Request.Builder()
                .url(ODYSEE_LBRY_RPC_URL)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("User-Agent", CLIENT_UA)
                .post(rpcPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()
            }
        }.getOrNull()
    }

    private fun fetchOdyseeStreamingUrl(claimUrl: String): String? {
        val rpcPayload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "get")
            put("params", buildJsonObject {
                put("uri", claimUrl)
                put("save_file", false)
            })
        }.toString()

        val bodyText = runCatching {
            val req = Request.Builder()
                .url(ODYSEE_LBRY_RPC_URL)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("User-Agent", CLIENT_UA)
                .post(rpcPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()
            }
        }.getOrNull() ?: return null

        return parseOdyseeRpcStreamUrl(bodyText)
    }

    private fun fetchGetText(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", CLIENT_UA)
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string()
            }
        }.getOrNull()
    }

    private suspend fun verifyPlayableUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        return withTimeoutOrNull(2_000L) {
            MediaUrlValidator.verifyDirectOrHls(
                client = probeClient,
                url = url,
                userAgent = CLIENT_UA
            )
        } == true
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val CLIENT_UA = "Mozilla/5.0 (Android 14; Mobile; rv:135.0) Gecko/135.0 Firefox/135.0"
        const val ODYSEE_LBRY_RPC_URL = "https://api.na-backend.odysee.com/api/v1/proxy"

        val COBALT_INSTANCES = listOf(
            "https://cobalt-api.kwiatekmiki.com",
            "https://cobalt.canine.tools",
            "https://api.cobalt.tools",
            "https://cobalt.meowing.de",
            "https://cbl.bloat.cat"
        )

        val HYPERPIPE_INSTANCES = listOf(
            "https://hyperpipeapi.onrender.com",
            "https://api.hyperpipe.surge.sh",
            "https://pipedapi.kavin.rocks",
            "https://api.piped.private.coffee"
        )

        private val parserJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parseCobaltResponseJson(
            rawJson: String,
            preferFullVideo: Boolean,
            qualityLabel: String = "720p"
        ): ResolvedMediaStream? {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            val status = root["status"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            if (status != "tunnel" && status != "redirect" && status != "stream") return null
            val url = root["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return null

            return ResolvedMediaStream(
                audioUrl = url,
                muxedVideoUrl = if (preferFullVideo) url else null,
                audioCodecLabel = if (preferFullVideo) "Cobalt MP4 • $qualityLabel" else "Cobalt Audio • 192 kbps",
                audioBitrateKbps = 192,
                videoResolutionLabel = if (preferFullVideo) qualityLabel else null,
                userAgent = CLIENT_UA,
                sourceClient = "COBALT_YT"
            )
        }

        fun parseHyperpipeStreamJson(
            rawJson: String,
            quality: AudioQuality = AudioQuality.AUTO
        ): ResolvedMediaStream? {
            val parsed = OpenYouTubeClients.parsePipedStreamJson(rawJson, quality, maxVideoHeight = null)
                ?: return null
            return parsed.copy(
                audioCodecLabel = parsed.audioCodecLabel.replace("LibreTube", "Hyperpipe"),
                sourceClient = "HYPERPIPE"
            )
        }

        fun extractOdyseeRawClaimUris(rawJson: String): List<String> {
            val arr = runCatching { parserJson.parseToJsonElement(rawJson).jsonArray }.getOrNull()
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val claimId = obj["claimId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                "lbry://$name#$claimId"
            }.distinct()
        }

        fun parseOdyseeResolvedClaims(
            rawJson: String,
            rawTargetTitle: String,
            cleanTargetTitle: String,
            cleanTargetArtist: String,
            expectedDurationMs: Long = 0L
        ): List<String> {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val result = root["result"]?.jsonObject ?: return emptyList()
            return result.entries.mapNotNull { (requestedUri, elem) ->
                val claim = elem as? JsonObject ?: return@mapNotNull null
                if (claim["error"] != null) return@mapNotNull null
                val value = claim["value"]?.jsonObject ?: return@mapNotNull null
                val candTitle = value["title"]?.jsonPrimitive?.contentOrNull
                    ?: claim["name"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                val channelName = claim["signing_channel"]?.jsonObject?.get("value")?.jsonObject
                    ?.get("title")?.jsonPrimitive?.contentOrNull
                    ?: claim["signing_channel"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: ""
                val durationSec = value["video"]?.jsonObject?.get("duration")?.jsonPrimitive?.intOrNull
                    ?: value["audio"]?.jsonObject?.get("duration")?.jsonPrimitive?.intOrNull
                    ?: 0
                if (durationSec in 1..25 || durationSec > 900) return@mapNotNull null

                val score = JioSaavnClient.scoreTrackMatch(
                    rawTargetTitle = rawTargetTitle,
                    cleanTargetTitle = cleanTargetTitle,
                    cleanTargetArtist = cleanTargetArtist,
                    candidateTitle = candTitle,
                    candidateArtistOrMeta = "$channelName $candTitle",
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationSec = durationSec
                ) ?: return@mapNotNull null
                val uri = claim["canonical_url"]?.jsonPrimitive?.contentOrNull ?: requestedUri
                uri to score
            }
                .sortedByDescending { it.second }
                .map { it.first }
        }

        fun parseOdyseeSearchClaims(
            rawJson: String,
            rawTargetTitle: String,
            cleanTargetTitle: String,
            cleanTargetArtist: String,
            expectedDurationMs: Long = 0L
        ): List<String> {
            val arr = runCatching { parserJson.parseToJsonElement(rawJson).jsonArray }.getOrNull()
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val claimId = obj["claimId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val candTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { name } ?: name
                val candChannel = obj["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val durationSec = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
                if (durationSec in 1..25 || durationSec > 900) return@mapNotNull null

                val score = JioSaavnClient.scoreTrackMatch(
                    rawTargetTitle = rawTargetTitle,
                    cleanTargetTitle = cleanTargetTitle,
                    cleanTargetArtist = cleanTargetArtist,
                    candidateTitle = candTitle,
                    candidateArtistOrMeta = "$candChannel $candTitle",
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationSec = durationSec
                ) ?: return@mapNotNull null
                "lbry://$name#$claimId" to score
            }
                .sortedByDescending { it.second }
                .map { it.first }
        }

        fun parseOdyseeRpcStreamUrl(rawJson: String): String? {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            val result = root["result"]?.jsonObject ?: return null
            return result["streaming_url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        }
    }
}
