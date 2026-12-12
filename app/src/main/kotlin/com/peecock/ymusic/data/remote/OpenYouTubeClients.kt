package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Dedicated open-source GitHub YouTube video & audio client implementations:
 *  - LibreTube / TeamPiped API (with dynamic live instance discovery from piped-instances.kavin.rocks)
 *  - Invidious API (iv-org/invidious with live health-ranked discovery from api.invidious.io)
 *
 * Prioritizes hardware-accelerated H.264/MP4 muxed and adaptive HLS streams so ExoPlayer plays
 * smoothly without software-decoder freezes or dual-socket desync stutters.
 */
class OpenYouTubeClients(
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

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val instanceCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val isRefreshingPiped = java.util.concurrent.atomic.AtomicBoolean(false)
    private val isRefreshingInvidious = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var cachedPipedInstances: List<String> = DEFAULT_PIPED_INSTANCES

    @Volatile
    private var pipedRefreshedAtMs: Long = 0L

    @Volatile
    private var cachedInvidiousInstances: List<String> = DEFAULT_INVIDIOUS_INSTANCES

    @Volatile
    private var invidiousRefreshedAtMs: Long = 0L

    private fun isHealthy(instance: String): Boolean {
        val until = instanceCooldownUntilMs[instance] ?: return true
        return System.currentTimeMillis() >= until
    }

    private fun markFailed(instance: String) {
        instanceCooldownUntilMs[instance] = System.currentTimeMillis() + 180_000L
    }

    private fun markSucceeded(instance: String) {
        instanceCooldownUntilMs.remove(instance)
    }

    /**
     * LibreTube / Piped API exact-ID stream extraction.
     * Races top 3 healthy Piped API instances in parallel and verifies actual HTTP playability.
     */
    suspend fun resolveViaLibreTubePiped(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO,
        maxVideoHeight: Int? = null,
        preferFullVideo: Boolean = false
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val instances = getActivePipedInstances()
        val candidates = (instances.filter { isHealthy(it) }.ifEmpty { instances }).take(3)
        if (candidates.isEmpty()) return@withContext null

        withTimeoutOrNull(3_800L) {
            coroutineScope {
                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                candidates.forEach { baseUrl ->
                    launch {
                        val stream = withTimeoutOrNull(3_300L) {
                            fetchPipedStreamFromInstance(baseUrl, videoId, quality, maxVideoHeight, preferFullVideo)
                        }
                        if (stream != null) markSucceeded(baseUrl) else markFailed(baseUrl)
                        results.trySend(true to stream)
                    }
                }

                var received = 0
                while (received < candidates.size) {
                    val entry = withTimeoutOrNull(3_500L) { results.receive() } ?: break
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

    /**
     * Invidious API exact-ID stream extraction (with automatic local proxy fallback when
     * direct GoogleVideo links are geo/IP-restricted).
     */
    suspend fun resolveViaInvidiousClient(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO,
        maxVideoHeight: Int? = null,
        preferFullVideo: Boolean = false
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        val instances = getActiveInvidiousInstances()
        val candidates = (instances.filter { isHealthy(it) }.ifEmpty { instances }).take(3)
        if (candidates.isEmpty()) return@withContext null

        withTimeoutOrNull(4_000L) {
            coroutineScope {
                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                candidates.forEach { baseUrl ->
                    launch {
                        val stream = withTimeoutOrNull(3_500L) {
                            fetchInvidiousStreamFromInstance(baseUrl, videoId, quality, maxVideoHeight, preferFullVideo)
                        }
                        if (stream != null) markSucceeded(baseUrl) else markFailed(baseUrl)
                        results.trySend(true to stream)
                    }
                }

                var received = 0
                while (received < candidates.size) {
                    val entry = withTimeoutOrNull(3_600L) { results.receive() } ?: break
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

    /**
     * LibreTube / Piped search fallback for songs and music videos.
     */
    suspend fun searchViaLibreTubePiped(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
        maxResults: Int = 20
    ): List<Track> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val encoded = runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrDefault(trimmed)
        val pipedFilter = when (filter) {
            SearchFilter.SONGS -> "music_songs"
            SearchFilter.VIDEOS -> "music_videos"
            SearchFilter.ALL -> "videos"
        }
        val instances = (getActivePipedInstances().filter { isHealthy(it) }.ifEmpty { DEFAULT_PIPED_INSTANCES }).take(2)
        for (base in instances) {
            val body = fetchGetText("${base.trimEnd('/')}/search?q=$encoded&filter=$pipedFilter")
            if (!body.isNullOrBlank()) {
                val parsed = parsePipedSearchJson(body, forceVideo = filter == SearchFilter.VIDEOS)
                if (parsed.isNotEmpty()) {
                    markSucceeded(base)
                    return@withContext parsed.take(maxResults)
                }
            }
            markFailed(base)
        }
        emptyList()
    }

    /**
     * Returns curated/cached Piped instances IMMEDIATELY (0ms latency) and refreshes
     * live instances asynchronously in the background so playback never stalls on registry HTTP calls.
     */
    private fun getActivePipedInstances(): List<String> {
        val now = System.currentTimeMillis()
        if (now - pipedRefreshedAtMs >= INSTANCE_REFRESH_INTERVAL_MS && isRefreshingPiped.compareAndSet(false, true)) {
            backgroundScope.launch {
                try {
                    val discovered = withTimeoutOrNull(2_500L) {
                        val body = fetchGetText(PIPED_INSTANCES_REGISTRY_URL) ?: return@withTimeoutOrNull emptyList()
                        parsePipedInstancesJson(body)
                    }.orEmpty()
                    if (discovered.isNotEmpty()) {
                        cachedPipedInstances = (discovered + DEFAULT_PIPED_INSTANCES).distinct()
                    }
                    pipedRefreshedAtMs = System.currentTimeMillis()
                } finally {
                    isRefreshingPiped.set(false)
                }
            }
        }
        return cachedPipedInstances
    }

    private fun getActiveInvidiousInstances(): List<String> {
        val now = System.currentTimeMillis()
        if (now - invidiousRefreshedAtMs >= INSTANCE_REFRESH_INTERVAL_MS && isRefreshingInvidious.compareAndSet(false, true)) {
            backgroundScope.launch {
                try {
                    val discovered = withTimeoutOrNull(2_500L) {
                        val body = fetchGetText(INVIDIOUS_INSTANCES_REGISTRY_URL) ?: return@withTimeoutOrNull emptyList()
                        parseInvidiousInstancesJson(body)
                    }.orEmpty()
                    if (discovered.isNotEmpty()) {
                        cachedInvidiousInstances = (discovered + DEFAULT_INVIDIOUS_INSTANCES).distinct()
                    }
                    invidiousRefreshedAtMs = System.currentTimeMillis()
                } finally {
                    isRefreshingInvidious.set(false)
                }
            }
        }
        return cachedInvidiousInstances
    }

    private suspend fun fetchPipedStreamFromInstance(
        baseUrl: String,
        videoId: String,
        quality: AudioQuality,
        maxVideoHeight: Int?,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? {
        val body = fetchGetText("${baseUrl.trimEnd('/')}/streams/$videoId") ?: return null
        val parsed = parsePipedStreamJson(
            rawJson = body,
            quality = quality,
            maxVideoHeight = maxVideoHeight
        ) ?: return null
        return verifyAndSanitize(parsed, preferFullVideo)
    }

    private suspend fun fetchInvidiousStreamFromInstance(
        baseUrl: String,
        videoId: String,
        quality: AudioQuality,
        maxVideoHeight: Int?,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? {
        val cleanBase = baseUrl.trimEnd('/')
        val body = fetchGetText("$cleanBase/api/v1/videos/$videoId?local=true")
        if (!body.isNullOrBlank()) {
            val parsed = parseInvidiousVideoJson(
                rawJson = body,
                instanceBaseUrl = cleanBase,
                quality = quality,
                maxVideoHeight = maxVideoHeight
            )
            if (parsed != null) {
                val verified = verifyAndSanitize(parsed, preferFullVideo)
                if (verified != null) return verified
            }
        }
        // Fallback to Invidious local-proxy /latest_version stream when direct googlevideo links 403
        return resolveInvidiousProxyFallback(cleanBase, videoId, preferFullVideo)
    }

    private suspend fun resolveInvidiousProxyFallback(
        cleanBase: String,
        videoId: String,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? {
        if (preferFullVideo) {
            val proxy720 = "$cleanBase/latest_version?id=$videoId&itag=22&local=true"
            val proxy360 = "$cleanBase/latest_version?id=$videoId&itag=18&local=true"
            val chosen = when {
                verifyPlayableUrl(proxy720) -> proxy720 to "720p Proxy"
                verifyPlayableUrl(proxy360) -> proxy360 to "360p Proxy"
                else -> return null
            }
            return ResolvedMediaStream(
                audioUrl = chosen.first,
                muxedVideoUrl = chosen.first,
                audioCodecLabel = "Invidious Proxy • AAC",
                audioBitrateKbps = 128,
                videoResolutionLabel = chosen.second,
                userAgent = CLIENT_UA,
                sourceClient = "INVIDIOUS_YT"
            )
        } else {
            val proxyAudio = "$cleanBase/latest_version?id=$videoId&itag=140&local=true"
            if (!verifyPlayableUrl(proxyAudio)) return null
            return ResolvedMediaStream(
                audioUrl = proxyAudio,
                audioCodecLabel = "Invidious Proxy • 128 kbps",
                audioBitrateKbps = 128,
                userAgent = CLIENT_UA,
                sourceClient = "INVIDIOUS_YT"
            )
        }
    }

    private suspend fun verifyAndSanitize(
        stream: ResolvedMediaStream,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? = coroutineScope {
        if (!preferFullVideo) {
            if (verifyPlayableUrl(stream.audioUrl)) return@coroutineScope stream
            val alt = stream.hlsManifestUrl ?: stream.muxedVideoUrl
            if (alt != null && alt != stream.audioUrl && verifyPlayableUrl(alt)) {
                return@coroutineScope stream.copy(audioUrl = alt)
            }
            return@coroutineScope null
        }

        val hlsJob = stream.hlsManifestUrl?.let { url -> async { verifyPlayableUrl(url) } }
        val muxedJob = stream.muxedVideoUrl?.let { url -> async { verifyPlayableUrl(url) } }
        val audioJob = async { verifyPlayableUrl(stream.audioUrl) }
        val videoJob = stream.videoUrl?.let { url -> async { verifyPlayableUrl(url) } }

        val hlsOk = hlsJob?.await() == true
        val muxedOk = muxedJob?.await() == true
        val audioOk = audioJob.await()
        val videoOk = videoJob?.await() == true

        val validHls = if (hlsOk) stream.hlsManifestUrl else null
        val validMuxed = if (muxedOk) stream.muxedVideoUrl else null
        val validVideo = if (videoOk && audioOk) stream.videoUrl else null
        val validAudio = when {
            audioOk -> stream.audioUrl
            validMuxed != null -> validMuxed
            validHls != null -> validHls
            else -> return@coroutineScope null
        }

        if (validHls == null && validMuxed == null && validVideo == null) {
            return@coroutineScope null
        }

        stream.copy(
            audioUrl = validAudio,
            videoUrl = validVideo,
            muxedVideoUrl = validMuxed,
            hlsManifestUrl = validHls
        )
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
        private const val INSTANCE_REFRESH_INTERVAL_MS = 20L * 60L * 1000L
        const val PIPED_INSTANCES_REGISTRY_URL = "https://piped-instances.kavin.rocks/"
        const val INVIDIOUS_INSTANCES_REGISTRY_URL = "https://api.invidious.io/instances.json?sort_by=health"
        const val CLIENT_UA = "Mozilla/5.0 (Android 14; Mobile; rv:135.0) Gecko/135.0 Firefox/135.0"

        val DEFAULT_PIPED_INSTANCES = listOf(
            "https://api.piped.private.coffee",
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.adminforge.de",
            "https://pipedapi.drgns.space",
            "https://pipedapi.r4fo.com",
            "https://pipedapi.leptons.xyz",
            "https://pipedapi.reallyaweso.me",
            "https://pipedapi.smnz.de"
        )

        val DEFAULT_INVIDIOUS_INSTANCES = listOf(
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://yewtu.be",
            "https://inv.perditum.com",
            "https://invidious.privacyredirect.com",
            "https://invidious.fdn.fr",
            "https://inv.tux.pizza",
            "https://invidious.protokolla.fi"
        )

        private val parserJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parsePipedInstancesJson(rawJson: String): List<String> {
            val arr = runCatching { parserJson.parseToJsonElement(rawJson).jsonArray }.getOrNull()
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val apiUrl = obj["api_url"]?.jsonPrimitive?.contentOrNull?.trim()?.trimEnd('/')
                    ?.takeIf { it.startsWith("https://") }
                    ?: return@mapNotNull null
                val upToDate = obj["up_to_date"]?.jsonPrimitive?.booleanOrNull ?: true
                if (!upToDate) return@mapNotNull null
                apiUrl
            }.distinct().take(12)
        }

        fun parseInvidiousInstancesJson(rawJson: String): List<String> {
            val arr = runCatching { parserJson.parseToJsonElement(rawJson).jsonArray }.getOrNull()
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                val entry = elem as? JsonArray ?: return@mapNotNull null
                val meta = entry.getOrNull(1) as? JsonObject ?: return@mapNotNull null
                val apiEnabled = meta["api"]?.jsonPrimitive?.booleanOrNull == true
                val type = meta["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val uri = meta["uri"]?.jsonPrimitive?.contentOrNull?.trim()?.trimEnd('/')
                    ?.takeIf { it.startsWith("https://") }
                    ?: return@mapNotNull null
                if (!apiEnabled || !type.equals("https", ignoreCase = true)) return@mapNotNull null
                uri
            }.distinct().take(12)
        }

        fun parsePipedStreamJson(
            rawJson: String,
            quality: AudioQuality = AudioQuality.AUTO,
            maxVideoHeight: Int? = null
        ): ResolvedMediaStream? {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            if (root["error"] != null) return null

            val hlsUrl = root["hls"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }

            val audioEntries = root["audioStreams"]?.jsonArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 128_000
                val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                Triple(url, bitrate, mime)
            }
            val bestAudio = when (quality) {
                AudioQuality.HIGH -> audioEntries.maxByOrNull { it.second }
                AudioQuality.LOW -> audioEntries.minByOrNull { it.second }
                AudioQuality.AUTO -> audioEntries.minByOrNull {
                    kotlin.math.abs(it.second - 135_000) - if (it.third.contains("mp4", true)) 15_000 else 0
                }
            }

            data class PipedVideo(
                val url: String,
                val height: Int,
                val bitrate: Int,
                val videoOnly: Boolean,
                val isAvcMp4: Boolean
            )

            val capHeight = maxVideoHeight ?: when (quality) {
                AudioQuality.HIGH -> 1080
                AudioQuality.AUTO -> 720
                AudioQuality.LOW -> 480
            }

            val videoEntries = root["videoStreams"]?.jsonArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                    ?: return@mapNotNull null
                val height = obj["height"]?.jsonPrimitive?.intOrNull
                    ?: Regex("(\\d{3,4})").find(obj["quality"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 0
                val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
                val videoOnly = obj["videoOnly"]?.jsonPrimitive?.booleanOrNull ?: true
                val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val codec = obj["codec"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val isAvc = mime.contains("mp4", true) && (codec.isBlank() || codec.contains("avc", true))
                PipedVideo(url, height, bitrate, videoOnly, isAvc)
            }

            val muxedCandidates = videoEntries.filter { !it.videoOnly }
            val bestMuxed = muxedCandidates
                .filter { it.height in 1..capHeight }
                .ifEmpty { muxedCandidates }
                .maxWithOrNull(compareBy<PipedVideo> { it.isAvcMp4 }.thenBy { it.height }.thenBy { it.bitrate })

            val adaptiveCandidates = videoEntries.filter { it.videoOnly }
            val avcAdaptive = adaptiveCandidates.filter { it.isAvcMp4 }.ifEmpty { adaptiveCandidates }
            val bestAdaptive = avcAdaptive
                .filter { it.height in 1..capHeight }
                .ifEmpty { avcAdaptive }
                .maxWithOrNull(compareBy<PipedVideo> { it.height }.thenBy { it.bitrate })

            val primaryAudio = bestAudio?.first ?: bestMuxed?.url ?: hlsUrl ?: return null
            val kbps = ((bestAudio?.second ?: 128_000) / 1000).coerceAtLeast(64)
            val codecLabel = if (bestAudio?.third?.contains("webm", true) == true) "OPUS" else "AAC"
            val resLabel = when {
                hlsUrl != null -> "HD HLS"
                bestMuxed != null && bestMuxed.height > 0 -> "${bestMuxed.height}p"
                bestAdaptive != null && bestAdaptive.height > 0 -> "${bestAdaptive.height}p"
                else -> null
            }

            return ResolvedMediaStream(
                audioUrl = primaryAudio,
                videoUrl = bestAdaptive?.url,
                muxedVideoUrl = bestMuxed?.url,
                hlsManifestUrl = hlsUrl,
                audioCodecLabel = "LibreTube $codecLabel • $kbps kbps",
                audioBitrateKbps = kbps,
                videoResolutionLabel = resLabel,
                userAgent = CLIENT_UA,
                sourceClient = "LIBRETUBE_PIPED"
            )
        }

        fun parseInvidiousVideoJson(
            rawJson: String,
            instanceBaseUrl: String,
            quality: AudioQuality = AudioQuality.AUTO,
            maxVideoHeight: Int? = null
        ): ResolvedMediaStream? {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            if (root["error"] != null) return null

            fun resolveAbsolute(rawUrl: String?): String? {
                val u = rawUrl?.trim() ?: return null
                return when {
                    u.startsWith("https://") || u.startsWith("http://") -> u
                    u.startsWith("/") -> "${instanceBaseUrl.trimEnd('/')}$u"
                    else -> null
                }
            }

            val hlsUrl = resolveAbsolute(root["hlsUrl"]?.jsonPrimitive?.contentOrNull)

            val capHeight = maxVideoHeight ?: when (quality) {
                AudioQuality.HIGH -> 1080
                AudioQuality.AUTO -> 720
                AudioQuality.LOW -> 480
            }

            data class InvFormat(
                val url: String,
                val height: Int,
                val bitrate: Int,
                val type: String
            )

            val muxed = root["formatStreams"]?.jsonArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = resolveAbsolute(obj["url"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val res = obj["resolution"]?.jsonPrimitive?.contentOrNull
                    ?: obj["qualityLabel"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val height = Regex("(\\d{3,4})").find(res)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 360
                val bitrate = obj["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 500_000
                InvFormat(url, height, bitrate, type)
            }

            val adaptive = root["adaptiveFormats"]?.jsonArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = resolveAbsolute(obj["url"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val res = obj["resolution"]?.jsonPrimitive?.contentOrNull
                    ?: obj["qualityLabel"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val height = Regex("(\\d{3,4})").find(res)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val bitrate = obj["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 128_000
                InvFormat(url, height, bitrate, type)
            }

            val audioPool = adaptive.filter { it.type.startsWith("audio/", ignoreCase = true) }
            val bestAudio = when (quality) {
                AudioQuality.HIGH -> audioPool.maxByOrNull { it.bitrate }
                AudioQuality.LOW -> audioPool.minByOrNull { it.bitrate }
                AudioQuality.AUTO -> audioPool.minByOrNull {
                    kotlin.math.abs(it.bitrate - 135_000) - if (it.type.contains("mp4", true)) 15_000 else 0
                }
            }

            val bestMuxed = muxed
                .filter { it.height in 1..capHeight }
                .ifEmpty { muxed }
                .maxWithOrNull(compareBy<InvFormat> { it.type.contains("mp4", true) }.thenBy { it.height })

            val videoPool = adaptive.filter { it.type.startsWith("video/", ignoreCase = true) }
            val avcPool = videoPool.filter {
                it.type.contains("mp4", true) && (it.type.contains("avc", true) || !it.type.contains("av01", true))
            }.ifEmpty { videoPool }
            val bestAdaptive = avcPool
                .filter { it.height in 1..capHeight }
                .ifEmpty { avcPool }
                .maxWithOrNull(compareBy<InvFormat> { it.height }.thenBy { it.bitrate })

            val primaryAudio = bestAudio?.url ?: bestMuxed?.url ?: hlsUrl ?: return null
            val kbps = ((bestAudio?.bitrate ?: 128_000) / 1000).coerceAtLeast(64)
            val codecLabel = if (bestAudio?.type?.contains("webm", true) == true) "OPUS" else "AAC"
            val resLabel = when {
                hlsUrl != null -> "HD HLS"
                bestMuxed != null && bestMuxed.height > 0 -> "${bestMuxed.height}p"
                bestAdaptive != null && bestAdaptive.height > 0 -> "${bestAdaptive.height}p"
                else -> null
            }

            return ResolvedMediaStream(
                audioUrl = primaryAudio,
                videoUrl = bestAdaptive?.url,
                muxedVideoUrl = bestMuxed?.url,
                hlsManifestUrl = hlsUrl,
                audioCodecLabel = "Invidious $codecLabel • $kbps kbps",
                audioBitrateKbps = kbps,
                videoResolutionLabel = resLabel,
                userAgent = CLIENT_UA,
                sourceClient = "INVIDIOUS_YT"
            )
        }

        fun parsePipedSearchJson(rawJson: String, forceVideo: Boolean = false): List<Track> {
            val root = runCatching { parserJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val items = root["items"]?.jsonArray ?: return emptyList()
            return items.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val videoId = YouTubeMusicClient.extractYouTubeVideoId(url)
                    ?: Regex("v=([a-zA-Z0-9_-]{11})").find(url)?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isBlank()) return@mapNotNull null
                val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull?.coerceAtLeast(0L) ?: 0L
                if (durationSec in 1L..34L) return@mapNotNull null
                val artist = obj["uploaderName"]?.jsonPrimitive?.contentOrNull
                    ?.removeSuffix(" - Topic")
                    ?.trim()
                    ?.ifBlank { null }
                    ?: "Unknown Artist"
                val thumb = obj["thumbnail"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("http") }
                    ?: Track.defaultThumbnailUrl(videoId)
                Track(
                    id = videoId,
                    title = title,
                    artist = artist,
                    durationText = if (durationSec > 0L) YouTubeMusicClient.formatDurationSeconds(durationSec) else null,
                    durationMs = durationSec * 1000L,
                    thumbnailUrl = thumb,
                    isVideo = forceVideo
                )
            }.distinctBy { it.id }
        }
    }
}
