package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Kotlin integration of TeamNewPipe/NewPipeExtractor.
 *
 * Uses NewPipeExtractor's built-in Rhino JavaScript deobfuscator to decrypt YouTube's
 * `signatureCipher` and `n`-parameter throttling directly on-device, and provides
 * direct extraction for YouTube (Audio + Muxed + Adaptive HD/4K Video), SoundCloud,
 * Bandcamp, and PeerTube without external proxy bottlenecks.
 */
class NewPipeStreamClient(
    sharedOkHttpClient: OkHttpClient? = null
) {
    private val httpClient: OkHttpClient = (sharedOkHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val probeClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    private val downloader: Downloader = OkHttpNewPipeDownloader(httpClient)

    private fun ensureInitialized() {
        if (initialized.compareAndSet(false, true)) {
            runCatching {
                NewPipe.init(downloader, Localization.DEFAULT, ContentCountry.DEFAULT)
            }.onFailure {
                initialized.set(false)
            }
        }
    }

    suspend fun resolveYouTubeStream(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO,
        maxVideoHeight: Int? = null,
        preferFullVideo: Boolean = false
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        ensureInitialized()
        val info = runCatching {
            StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        }.getOrNull() ?: return@withContext null

        val bestAudio = pickBestAudio(info.audioStreams, quality)
        val bestMuxed = pickBestVideo(info.videoStreams, quality, maxVideoHeight)
        val bestAdaptiveVideo = pickBestVideo(info.videoOnlyStreams, quality, maxVideoHeight)
        val rawHls = info.hlsUrl?.takeIf { it.startsWith("http") }

        val rawAudioUrl = bestAudio?.content?.takeIf { it.startsWith("http") }
            ?: bestMuxed?.content?.takeIf { it.startsWith("http") }
            ?: rawHls
            ?: return@withContext null

        val rawMuxedUrl = bestMuxed?.content?.takeIf { it.startsWith("http") }
        val rawAdaptiveVideoUrl = bestAdaptiveVideo?.content?.takeIf { it.startsWith("http") }

        // Verify actual HTTP 200/206 playability (including deep HLS segment check!) before returning
        coroutineScope {
            val audioDeferred = async { verifyPlayableUrl(rawAudioUrl) }
            val muxedDeferred = rawMuxedUrl?.let { url -> async { verifyPlayableUrl(url) } }
            val videoDeferred = if (preferFullVideo && rawAdaptiveVideoUrl != null) {
                async { verifyPlayableUrl(rawAdaptiveVideoUrl) }
            } else {
                null
            }
            val hlsDeferred = if (preferFullVideo && rawHls != null) {
                async { verifyPlayableUrl(rawHls) }
            } else {
                null
            }

            val audioOk = audioDeferred.await()
            val muxedOk = muxedDeferred?.await() == true
            val videoOk = videoDeferred?.await() == true
            val hlsOk = hlsDeferred?.await() == true

            val validMuxed = if (muxedOk) rawMuxedUrl else null
            val validHls = if (hlsOk) rawHls else null
            val validAdaptiveVideo = if (videoOk && audioOk) rawAdaptiveVideoUrl else null
            val validAudio = when {
                audioOk -> rawAudioUrl
                validMuxed != null -> validMuxed
                validHls != null -> validHls
                else -> return@coroutineScope null
            }

            if (preferFullVideo && validMuxed == null && validAdaptiveVideo == null && validHls == null) {
                return@coroutineScope null
            }

            val bitrateKbps = (bestAudio?.averageBitrate ?: 128).coerceAtLeast(64)
            val codecName = when (bestAudio?.format) {
                MediaFormat.WEBMA, MediaFormat.WEBMA_OPUS, MediaFormat.OPUS -> "OPUS"
                MediaFormat.M4A -> "AAC"
                MediaFormat.MP3 -> "MP3"
                else -> "AAC"
            }
            val resLabel = when {
                validAdaptiveVideo != null && !bestAdaptiveVideo?.resolution.isNullOrBlank() -> bestAdaptiveVideo?.resolution
                validMuxed != null && !bestMuxed?.resolution.isNullOrBlank() -> bestMuxed?.resolution
                validHls != null -> "HD HLS"
                else -> null
            }

            ResolvedMediaStream(
                audioUrl = validAudio,
                videoUrl = validAdaptiveVideo,
                muxedVideoUrl = validMuxed,
                hlsManifestUrl = validHls,
                audioCodecLabel = "NewPipe $codecName • $bitrateKbps kbps",
                audioBitrateKbps = bitrateKbps,
                videoResolutionLabel = resLabel,
                userAgent = DESKTOP_UA,
                sourceClient = "NEWPIPE_YT"
            )
        }
    }

    suspend fun resolveSoundCloudAudio(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        resolveSearchServiceAudio(
            serviceId = ServiceList.SoundCloud.serviceId,
            sourceLabel = "NEWPIPE_SC",
            codecPrefix = "SoundCloud",
            title = title,
            artist = artist,
            expectedDurationMs = expectedDurationMs
        )
    }

    suspend fun resolveBandcampAudio(
        title: String,
        artist: String,
        expectedDurationMs: Long = 0L
    ): ResolvedMediaStream? = withContext(Dispatchers.IO) {
        resolveSearchServiceAudio(
            serviceId = ServiceList.Bandcamp.serviceId,
            sourceLabel = "NEWPIPE_BC",
            codecPrefix = "Bandcamp",
            title = title,
            artist = artist,
            expectedDurationMs = expectedDurationMs
        )
    }

    /**
     * Native NewPipeExtractor YouTube / YouTube Music search.
     * Uses TeamNewPipe's maintained YouTube search parser so queries always return accurate,
     * up-to-date songs and music videos even if InnerTube client versions drift.
     */
    suspend fun searchYouTube(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
        maxResults: Int = 25
    ): List<Track> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        ensureInitialized()

        val primaryFilter = when (filter) {
            SearchFilter.SONGS -> listOf("music_songs")
            SearchFilter.VIDEOS -> listOf("music_videos")
            SearchFilter.ALL -> listOf("videos")
        }

        val primaryTracks = runCatching {
            withTimeoutOrNull(4_200L) {
                executeNewPipeYouTubeSearch(trimmed, primaryFilter, forceVideoFlag = filter == SearchFilter.VIDEOS)
            }
        }.getOrNull().orEmpty()

        // If YouTube Music filter returned sparse results (< 10), supplement with standard YouTube video search
        val combined = if (primaryTracks.size >= 10 || filter == SearchFilter.ALL) {
            primaryTracks
        } else {
            val fallbackQuery = when (filter) {
                SearchFilter.VIDEOS -> if (trimmed.contains("video", ignoreCase = true) || trimmed.contains("song", ignoreCase = true)) {
                    trimmed
                } else {
                    "$trimmed official video song"
                }
                else -> if (trimmed.contains("song", ignoreCase = true) || trimmed.contains("music", ignoreCase = true)) {
                    trimmed
                } else {
                    "$trimmed song"
                }
            }
            val secondaryTracks = runCatching {
                withTimeoutOrNull(3_500L) {
                    executeNewPipeYouTubeSearch(
                        query = fallbackQuery,
                        contentFilters = listOf("videos"),
                        forceVideoFlag = filter == SearchFilter.VIDEOS
                    )
                }
            }.getOrNull().orEmpty()
            (primaryTracks + secondaryTracks).distinctBy { it.id }
        }

        combined.take(maxResults)
    }

    private fun executeNewPipeYouTubeSearch(
        query: String,
        contentFilters: List<String>,
        forceVideoFlag: Boolean
    ): List<Track> {
        val service = ServiceList.YouTube
        val handler = service.searchQHFactory.fromQuery(query, contentFilters, "")
        val info = SearchInfo.getInfo(service, handler)
        return info.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val url = item.url.orEmpty()
                val videoId = YouTubeMusicClient.extractYouTubeVideoId(url) ?: return@mapNotNull null
                val title = item.name?.trim().orEmpty()
                if (title.isBlank()) return@mapNotNull null
                val durationSec = item.duration.coerceAtLeast(0L)
                // Skip ultra-short clips/shorts (< 35s) when duration is known
                if (durationSec in 1L..34L) return@mapNotNull null
                val artist = item.uploaderName
                    ?.removeSuffix(" - Topic")
                    ?.trim()
                    ?.ifBlank { null }
                    ?: "Unknown Artist"
                val bestThumb = item.thumbnails
                    ?.maxByOrNull { it.width }
                    ?.url
                    ?.takeIf { it.startsWith("http") }
                    ?: Track.defaultThumbnailUrl(videoId)
                Track(
                    id = videoId,
                    title = title,
                    artist = artist,
                    durationText = if (durationSec > 0L) YouTubeMusicClient.formatDurationSeconds(durationSec) else null,
                    durationMs = durationSec * 1000L,
                    thumbnailUrl = bestThumb,
                    isVideo = forceVideoFlag || contentFilters.contains("music_videos")
                )
            }
            .distinctBy { it.id }
    }

    private suspend fun resolveSearchServiceAudio(
        serviceId: Int,
        sourceLabel: String,
        codecPrefix: String,
        title: String,
        artist: String,
        expectedDurationMs: Long
    ): ResolvedMediaStream? {
        ensureInitialized()
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return null

        val query = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "$cleanTitle $cleanArtist"
        } else {
            cleanTitle
        }

        val service = runCatching { NewPipe.getService(serviceId) }.getOrNull() ?: return null
        val searchInfo = runCatching {
            val handler = service.searchQHFactory.fromQuery(query)
            SearchInfo.getInfo(service, handler)
        }.getOrNull() ?: return null

        val candidates = searchInfo.relatedItems
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { item ->
                val durSec = item.duration.toInt()
                if (durSec in 1..25) return@mapNotNull null
                val score = JioSaavnClient.scoreTrackMatch(
                    rawTargetTitle = title,
                    cleanTargetTitle = cleanTitle,
                    cleanTargetArtist = cleanArtist,
                    candidateTitle = item.name.orEmpty(),
                    candidateArtistOrMeta = item.uploaderName.orEmpty(),
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationSec = durSec
                ) ?: return@mapNotNull null
                item to score
            }
            .sortedByDescending { it.second }
            .take(2)

        for ((item, _) in candidates) {
            val streamInfo = runCatching { StreamInfo.getInfo(service, item.url) }.getOrNull() ?: continue
            val bestAudio = pickBestAudio(streamInfo.audioStreams, AudioQuality.HIGH)
            val audioUrl = bestAudio?.content?.takeIf { it.startsWith("http") }
                ?: streamInfo.hlsUrl?.takeIf { it.startsWith("http") }
                ?: continue
            if (verifyPlayableUrl(audioUrl)) {
                val kbps = (bestAudio?.averageBitrate ?: 128).coerceAtLeast(64)
                val isHls = audioUrl.contains(".m3u8", ignoreCase = true)
                return ResolvedMediaStream(
                    audioUrl = audioUrl,
                    hlsManifestUrl = if (isHls) audioUrl else null,
                    audioCodecLabel = "$codecPrefix • $kbps kbps",
                    audioBitrateKbps = kbps,
                    userAgent = DESKTOP_UA,
                    sourceClient = sourceLabel
                )
            }
        }
        return null
    }

    private fun pickBestAudio(
        streams: List<AudioStream>?,
        quality: AudioQuality
    ): AudioStream? {
        val valid = streams.orEmpty().filter { it.content?.startsWith("http") == true }
        if (valid.isEmpty()) return null
        fun m4aBoost(stream: AudioStream): Int = if (stream.format == MediaFormat.M4A) 1 else 0
        return when (quality) {
            AudioQuality.HIGH -> valid.maxWith(compareBy<AudioStream> { it.averageBitrate }.thenBy { m4aBoost(it) })
            AudioQuality.LOW -> valid.minWith(compareBy<AudioStream> { it.averageBitrate }.thenByDescending { m4aBoost(it) })
            AudioQuality.AUTO -> valid.minBy {
                kotlin.math.abs(it.averageBitrate - 140) - (m4aBoost(it) * 20)
            }
        }
    }

    private fun pickBestVideo(
        streams: List<VideoStream>?,
        quality: AudioQuality,
        maxHeightOverride: Int?
    ): VideoStream? {
        val valid = streams.orEmpty().filter { it.content?.startsWith("http") == true }
        if (valid.isEmpty()) return null
        val maxHeight = maxHeightOverride ?: when (quality) {
            AudioQuality.HIGH -> 1080
            AudioQuality.AUTO -> 720
            AudioQuality.LOW -> 480
        }
        val mp4Pool = if (maxHeight <= 1080) {
            valid.filter { it.format == MediaFormat.MPEG_4 }.ifEmpty { valid }
        } else {
            valid
        }
        val withinCap = mp4Pool.filter { parseResolutionHeight(it.resolution) in 1..maxHeight }
        val pool = withinCap.ifEmpty { mp4Pool }
        return pool.maxWith(
            compareBy<VideoStream> { parseResolutionHeight(it.resolution) }
                .thenBy { it.fps }
                .thenBy { it.bitrate }
        )
    }

    private fun parseResolutionHeight(res: String?): Int {
        if (res.isNullOrBlank()) return 0
        return Regex("(\\d{3,4})").find(res)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    /**
     * Verifies direct media URLs with a Range byte check AND deeply verifies HLS `.m3u8`
     * playlists by probing an actual media segment inside the manifest (rejecting playlists
     * whose master returns 200 OK but whose segments return HTTP 403).
     */
    private suspend fun verifyPlayableUrl(url: String): Boolean {
        return withTimeoutOrNull(2_400L) {
            verifyPlayableUrlInternal(url, depth = 0)
        } == true
    }

    private fun verifyPlayableUrlInternal(url: String, depth: Int): Boolean {
        if (!url.startsWith("http") || depth > 2) return false
        return runCatching {
            val isHls = url.contains(".m3u8", ignoreCase = true) || url.contains("/manifest/hls", ignoreCase = true)
            if (isHls) {
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", DESKTOP_UA)
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.code !in 200..299) return@runCatching false
                    val body = resp.body?.string().orEmpty()
                    val firstEntry = extractFirstHlsEntryUrl(url, body) ?: return@runCatching false
                    if (firstEntry.contains(".m3u8", ignoreCase = true) && depth < 2) {
                        verifyPlayableUrlInternal(firstEntry, depth + 1)
                    } else {
                        probeDirectByteRange(firstEntry)
                    }
                }
            } else {
                probeDirectByteRange(url)
            }
        }.getOrDefault(false)
    }

    private fun probeDirectByteRange(url: String): Boolean {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Range", "bytes=0-1")
            .get()
            .build()
        probeClient.newCall(req).execute().use { resp ->
            if (resp.code in 200..299) return true
            if (resp.code == 416 || resp.code == 405) {
                val headReq = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", DESKTOP_UA)
                    .head()
                    .build()
                probeClient.newCall(headReq).execute().use { headResp ->
                    return headResp.code in 200..299
                }
            }
            return false
        }
    }

    private class OkHttpNewPipeDownloader(
        private val client: OkHttpClient
    ) : Downloader() {
        @Throws(IOException::class, ReCaptchaException::class)
        override fun execute(request: Request): Response {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val dataToSend = request.dataToSend()

            val requestBody = when {
                dataToSend != null -> dataToSend.toRequestBody(null)
                httpMethod.equals("POST", ignoreCase = true) || httpMethod.equals("PUT", ignoreCase = true) -> {
                    ByteArray(0).toRequestBody("application/json".toMediaTypeOrNull())
                }
                else -> null
            }

            val builder = okhttp3.Request.Builder()
                .method(httpMethod, requestBody)
                .url(url)
                .header("User-Agent", DESKTOP_UA)

            if (url.contains("youtube.com", ignoreCase = true)) {
                builder.header("Cookie", YOUTUBE_CONSENT_COOKIE)
            }

            headers.forEach { (key, values) ->
                if (!key.equals("User-Agent", ignoreCase = true)) {
                    builder.removeHeader(key)
                    values.forEach { value ->
                        builder.addHeader(key, value)
                    }
                }
            }

            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", url)
                }
                val bodyString = response.body?.string().orEmpty()
                val latestUrl = response.request.url.toString()
                return Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    bodyString,
                    latestUrl
                )
            }
        }
    }

    companion object {
        private val initialized = AtomicBoolean(false)

        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:135.0) Gecko/20100101 Firefox/135.0"

        const val YOUTUBE_CONSENT_COOKIE =
            "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg; CONSENT=YES+cb.20250101-00-p0.en+FX+111"

        fun extractFirstHlsEntryUrl(playlistUrl: String, playlistBody: String): String? {
            val baseUri = runCatching { URI(playlistUrl) }.getOrNull()
            for (rawLine in playlistBody.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("http://") || line.startsWith("https://")) {
                    return line
                }
                if (baseUri != null) {
                    val resolved = runCatching { baseUri.resolve(line).toString() }.getOrNull()
                    if (!resolved.isNullOrBlank() && resolved.startsWith("http")) {
                        return resolved
                    }
                }
            }
            return null
        }
    }
}
