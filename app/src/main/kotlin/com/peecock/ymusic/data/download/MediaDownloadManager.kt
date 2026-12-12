package com.peecock.ymusic.data.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.peecock.ymusic.data.model.ActiveDownloadTask
import com.peecock.ymusic.data.model.AudioDownloadFormat
import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.model.VideoDownloadQuality
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.repository.MusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer

/**
 * Play-policy-compliant offline download manager for MohiMusic.
 *
 * - Supports all music formats: FLAC Lossless, WAV PCM, AAC 320/160/96 kbps, and Opus.
 * - Supports video downloads up to 4K Ultra HD (2160p, 1440p, 1080p, 720p, 480p),
 *   including adaptive MP4 muxing and HLS (.m3u8) variant assembly.
 * - Stores offline playable files in app-private external media dirs and exports a copy
 *   to public Music/MohiMusic or Movies/MohiMusic via MediaStore on API 29+ (zero permissions).
 */
class MediaDownloadManager(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val repository: MusicRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeDownloads = MutableStateFlow<Map<String, ActiveDownloadTask>>(emptyMap())
    val activeDownloads: StateFlow<Map<String, ActiveDownloadTask>> = _activeDownloads.asStateFlow()

    fun downloadAudio(
        track: Track,
        format: AudioDownloadFormat,
        onComplete: (Result<DownloadedMedia>) -> Unit = {}
    ) {
        val key = "${track.id}_AUDIO_${format.name}"
        if (_activeDownloads.value.containsKey(key)) return

        updateTask(
            ActiveDownloadTask(
                key = key,
                track = track,
                mediaType = DownloadMediaType.AUDIO,
                formatLabel = format.label,
                progress = 0.04f,
                statusText = "Finding ${format.badge} stream…"
            )
        )

        scope.launch {
            val result = runCatching {
                val stream = repository.resolveExactDownloadStream(
                    track = track,
                    quality = format.preferredQuality,
                    preferFullVideo = false
                ).getOrThrow()

                val targetDir = getMediaDir(DownloadMediaType.AUDIO)
                val safeBaseName = sanitizeFileName("${track.title} - ${track.artist}")
                val idTag = track.id.take(6)
                val uniqueId = "${track.id}_audio_${format.name.lowercase()}"
                val needsTranscode = format == AudioDownloadFormat.FLAC_LOSSLESS ||
                    format == AudioDownloadFormat.WAV_LOSSLESS

                val downloadTarget = if (needsTranscode) {
                    File(context.cacheDir, "${uniqueId}_raw.m4a")
                } else {
                    File(targetDir, "${safeBaseName}_${idTag}_${format.badge.replace(" ", "")}.${format.extension}")
                }

                updateProgress(key, 0.1f, "Downloading audio…")
                val ua = stream.userAgent ?: VideoStreamClient.CHROME_UA
                val referer = if (stream.sourceClient == "DAILYMOTION") "https://www.dailymotion.com/" else null

                if (stream.audioUrl.contains(".m3u8", ignoreCase = true)) {
                    downloadHlsStream(
                        masterUrl = stream.audioUrl,
                        outputFile = downloadTarget,
                        maxHeight = 720,
                        userAgent = ua,
                        referer = referer
                    ) { p ->
                        val scaled = if (needsTranscode) 0.1f + p * 0.5f else 0.1f + p * 0.85f
                        updateProgress(key, scaled, "Downloading audio ${(p * 100).toInt()}%")
                    }
                } else {
                    downloadDirectFile(
                        url = stream.audioUrl,
                        outputFile = downloadTarget,
                        userAgent = ua,
                        referer = referer
                    ) { p ->
                        val scaled = if (needsTranscode) 0.1f + p * 0.55f else 0.1f + p * 0.85f
                        updateProgress(key, scaled, "Downloading ${(p * 100).toInt()}%")
                    }
                }

                val finalFile = if (needsTranscode) {
                    val outFile = File(targetDir, "${safeBaseName}_${idTag}.${format.extension}")
                    updateProgress(key, 0.7f, "Encoding ${format.badge} lossless…")
                    val ok = when (format) {
                        AudioDownloadFormat.FLAC_LOSSLESS -> AudioLosslessTranscoder.transcodeToFlac(
                            inputFile = downloadTarget,
                            outputFile = outFile
                        ) { p -> updateProgress(key, 0.7f + p * 0.26f, "Encoding FLAC ${(p * 100).toInt()}%") }
                        AudioDownloadFormat.WAV_LOSSLESS -> AudioLosslessTranscoder.transcodeToWav(
                            inputFile = downloadTarget,
                            outputFile = outFile
                        ) { p -> updateProgress(key, 0.7f + p * 0.26f, "Encoding WAV ${(p * 100).toInt()}%") }
                        else -> false
                    }
                    runCatching { downloadTarget.delete() }
                    if (!ok) {
                        throw IllegalStateException("Could not encode ${format.badge} on this device")
                    }
                    outFile
                } else {
                    downloadTarget
                }

                // Export a copy to public Music/MohiMusic on Android 10+ (zero permissions)
                exportToPublicMediaStore(
                    file = finalFile,
                    displayName = finalFile.name,
                    mimeType = format.mimeType,
                    mediaType = DownloadMediaType.AUDIO
                )

                val saved = DownloadedMedia(
                    id = uniqueId,
                    trackId = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    durationText = track.durationText,
                    durationMs = track.durationMs,
                    thumbnailUrl = track.thumbnailUrl,
                    mediaType = DownloadMediaType.AUDIO,
                    formatLabel = "${format.badge} • ${format.label}",
                    fileExtension = format.extension,
                    filePath = finalFile.absolutePath,
                    fileSizeBytes = finalFile.length(),
                    downloadedAt = System.currentTimeMillis()
                )
                repository.saveDownload(saved)
                saved
            }

            removeTask(key)
            withContext(Dispatchers.Main) {
                onComplete(result)
            }
        }
    }

    fun downloadVideo(
        track: Track,
        quality: VideoDownloadQuality,
        onComplete: (Result<DownloadedMedia>) -> Unit = {}
    ) {
        val key = "${track.id}_VIDEO_${quality.name}"
        if (_activeDownloads.value.containsKey(key)) return

        updateTask(
            ActiveDownloadTask(
                key = key,
                track = track,
                mediaType = DownloadMediaType.VIDEO,
                formatLabel = quality.badge,
                progress = 0.04f,
                statusText = "Finding ${quality.badge} video…"
            )
        )

        scope.launch {
            val result = runCatching {
                val stream = repository.resolveExactDownloadStream(
                    track = track,
                    quality = AudioQuality.HIGH,
                    preferFullVideo = true,
                    maxVideoHeight = quality.maxHeight
                ).getOrNull()

                // Only look up full-length fallback videos if exact-ID stream failed (never download 30s previews!)
                val videoCandidates = if (stream == null || !stream.hasFullVideo) {
                    repository.resolveVideoCandidatesForTrack(
                        track = track,
                        preferredVlink = null
                    ).filter { it.isFullLength }
                } else {
                    emptyList()
                }

                val targetDir = getMediaDir(DownloadMediaType.VIDEO)
                val safeBaseName = sanitizeFileName("${track.title} - ${track.artist}")
                val idTag = track.id.take(6)
                val uniqueId = "${track.id}_video_${quality.name.lowercase()}"

                val finalFile: File
                val actualResLabel: String
                val ext: String
                val mime: String

                when {
                    // Case 1: YouTube adaptive high-res video (up to 4K 2160p) + audio -> mux to MP4
                    stream != null && !stream.videoUrl.isNullOrBlank() && stream.audioUrl != stream.videoUrl -> {
                        val tempVideo = File(context.cacheDir, "${uniqueId}_v.mp4")
                        val tempAudio = File(context.cacheDir, "${uniqueId}_a.m4a")
                        val outFile = File(targetDir, "${safeBaseName}_${idTag}_${quality.badge.replace(" ", "")}.mp4")
                        val ua = stream.userAgent ?: VideoStreamClient.CHROME_UA

                        updateProgress(key, 0.1f, "Downloading ${stream.videoResolutionLabel ?: quality.badge} video…")
                        downloadDirectFile(stream.videoUrl, tempVideo, ua, null) { p ->
                            updateProgress(key, 0.1f + p * 0.55f, "Downloading video ${(p * 100).toInt()}%")
                        }
                        updateProgress(key, 0.68f, "Downloading Hi-Fi audio…")
                        downloadDirectFile(stream.audioUrl, tempAudio, ua, null) { p ->
                            updateProgress(key, 0.68f + p * 0.18f, "Downloading audio ${(p * 100).toInt()}%")
                        }
                        updateProgress(key, 0.88f, "Muxing video & audio…")
                        val muxed = muxVideoAndAudioToMp4(tempVideo, tempAudio, outFile)
                        runCatching { tempVideo.delete() }
                        runCatching { tempAudio.delete() }
                        if (!muxed) throw IllegalStateException("Could not merge video and audio tracks")

                        finalFile = outFile
                        actualResLabel = stream.videoResolutionLabel ?: quality.badge
                        ext = "mp4"
                        mime = "video/mp4"
                    }

                    // Case 2: Direct muxed progressive MP4
                    stream != null && !stream.muxedVideoUrl.isNullOrBlank() -> {
                        val outFile = File(targetDir, "${safeBaseName}_${idTag}_${quality.badge.replace(" ", "")}.mp4")
                        val ua = stream.userAgent ?: VideoStreamClient.CHROME_UA
                        downloadDirectFile(stream.muxedVideoUrl, outFile, ua, null) { p ->
                            updateProgress(key, 0.1f + p * 0.86f, "Downloading video ${(p * 100).toInt()}%")
                        }
                        finalFile = outFile
                        actualResLabel = stream.videoResolutionLabel ?: quality.badge
                        ext = "mp4"
                        mime = "video/mp4"
                    }

                    // Case 3: Direct HLS manifest from stream or Dailymotion full-length HD video
                    stream != null && !stream.hlsManifestUrl.isNullOrBlank() -> {
                        val outFile = File(targetDir, "${safeBaseName}_${idTag}_${quality.badge.replace(" ", "")}.ts")
                        val ua = stream.userAgent ?: VideoStreamClient.CHROME_UA
                        val ref = if (stream.sourceClient == "DAILYMOTION") "https://www.dailymotion.com/" else null
                        downloadHlsStream(
                            masterUrl = stream.hlsManifestUrl,
                            outputFile = outFile,
                            maxHeight = quality.maxHeight,
                            userAgent = ua,
                            referer = ref
                        ) { p ->
                            updateProgress(key, 0.1f + p * 0.86f, "Downloading HD video ${(p * 100).toInt()}%")
                        }
                        finalFile = outFile
                        actualResLabel = stream.videoResolutionLabel ?: quality.badge
                        ext = "ts"
                        mime = "video/mp2t"
                    }

                    // Case 4: Full-length verified VideoStreamClient candidates (never 30s preview clips)
                    videoCandidates.isNotEmpty() -> {
                        val best = videoCandidates.first()
                        val ref = if (best.source == "DAILYMOTION") "https://www.dailymotion.com/" else null
                        if (best.isHls) {
                            val outFile = File(targetDir, "${safeBaseName}_${idTag}_${quality.badge.replace(" ", "")}.ts")
                            downloadHlsStream(
                                masterUrl = best.url,
                                outputFile = outFile,
                                maxHeight = quality.maxHeight,
                                userAgent = VideoStreamClient.CHROME_UA,
                                referer = ref
                            ) { p ->
                                updateProgress(key, 0.1f + p * 0.86f, "Downloading video ${(p * 100).toInt()}%")
                            }
                            finalFile = outFile
                            actualResLabel = best.resolutionLabel
                            ext = "ts"
                            mime = "video/mp2t"
                        } else {
                            val outFile = File(targetDir, "${safeBaseName}_${idTag}_${quality.badge.replace(" ", "")}.mp4")
                            downloadDirectFile(best.url, outFile, VideoStreamClient.CHROME_UA, ref) { p ->
                                updateProgress(key, 0.1f + p * 0.86f, "Downloading video ${(p * 100).toInt()}%")
                            }
                            finalFile = outFile
                            actualResLabel = best.resolutionLabel
                            ext = "mp4"
                            mime = "video/mp4"
                        }
                    }

                    else -> throw IllegalStateException("No downloadable video stream found for this track")
                }

                exportToPublicMediaStore(
                    file = finalFile,
                    displayName = finalFile.name,
                    mimeType = mime,
                    mediaType = DownloadMediaType.VIDEO
                )

                val saved = DownloadedMedia(
                    id = uniqueId,
                    trackId = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    durationText = track.durationText,
                    durationMs = track.durationMs,
                    thumbnailUrl = track.thumbnailUrl,
                    mediaType = DownloadMediaType.VIDEO,
                    formatLabel = "$actualResLabel • ${ext.uppercase()}",
                    fileExtension = ext,
                    filePath = finalFile.absolutePath,
                    fileSizeBytes = finalFile.length(),
                    downloadedAt = System.currentTimeMillis()
                )
                repository.saveDownload(saved)
                saved
            }

            removeTask(key)
            withContext(Dispatchers.Main) {
                onComplete(result)
            }
        }
    }

    suspend fun deleteDownload(item: DownloadedMedia) = withContext(Dispatchers.IO) {
        runCatching { File(item.filePath).delete() }
        repository.deleteDownload(item.id)
    }

    private fun downloadDirectFile(
        url: String,
        outputFile: File,
        userAgent: String,
        referer: String?,
        onProgress: (Float) -> Unit
    ) {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
        }
        okHttpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Download failed with HTTP ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("Empty download response")
            val totalBytes = body.contentLength()
            var copied = 0L
            val buffer = ByteArray(32 * 1024)

            var lastEmitMs = 0L
            FileOutputStream(outputFile).use { fos ->
                BufferedOutputStream(fos, 64 * 1024).use { bos ->
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            bos.write(buffer, 0, read)
                            copied += read
                            if (totalBytes > 0L) {
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 200L) {
                                    lastEmitMs = now
                                    onProgress((copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw IllegalStateException("Downloaded file is empty")
        }
        onProgress(1f)
    }

    private fun downloadHlsStream(
        masterUrl: String,
        outputFile: File,
        maxHeight: Int,
        userAgent: String,
        referer: String?,
        onProgress: (Float) -> Unit
    ) {
        val masterText = fetchText(masterUrl, userAgent, referer)
        val mediaPlaylistUrl = selectHlsVariantPlaylist(masterUrl, masterText, maxHeight) ?: masterUrl
        val mediaPlaylistText = if (mediaPlaylistUrl == masterUrl) {
            masterText
        } else {
            fetchText(mediaPlaylistUrl, userAgent, referer)
        }

        val segmentUrls = parseHlsSegmentUrls(mediaPlaylistUrl, mediaPlaylistText)
        if (segmentUrls.isEmpty()) {
            throw IllegalStateException("No playable HLS segments found")
        }

        var lastHlsEmitMs = 0L
        FileOutputStream(outputFile).use { fos ->
            BufferedOutputStream(fos, 64 * 1024).use { bos ->
                segmentUrls.forEachIndexed { idx, segUrl ->
                    val reqBuilder = Request.Builder()
                        .url(segUrl)
                        .header("User-Agent", userAgent)
                    if (!referer.isNullOrBlank()) {
                        reqBuilder.header("Referer", referer)
                    }
                    okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            resp.body?.byteStream()?.use { input ->
                                input.copyTo(bos, 32 * 1024)
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastHlsEmitMs >= 200L || idx == segmentUrls.lastIndex) {
                        lastHlsEmitMs = now
                        onProgress(((idx + 1).toFloat() / segmentUrls.size.toFloat()).coerceIn(0f, 1f))
                    }
                }
            }
        }
        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw IllegalStateException("Downloaded HLS video is empty")
        }
    }

    private fun fetchText(url: String, userAgent: String, referer: String?): String {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
        }
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Playlist HTTP ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    private fun muxVideoAndAudioToMp4(videoFile: File, audioFile: File, outputFile: File): Boolean {
        return runCatching {
            val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val videoExtractor = MediaExtractor()
            val audioExtractor = MediaExtractor()
            try {
                videoExtractor.setDataSource(videoFile.absolutePath)
                audioExtractor.setDataSource(audioFile.absolutePath)

                var videoTrackIdx = -1
                var muxVideoTrack = -1
                for (i in 0 until videoExtractor.trackCount) {
                    val fmt = videoExtractor.getTrackFormat(i)
                    if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        videoTrackIdx = i
                        videoExtractor.selectTrack(i)
                        muxVideoTrack = muxer.addTrack(fmt)
                        break
                    }
                }

                var audioTrackIdx = -1
                var muxAudioTrack = -1
                for (i in 0 until audioExtractor.trackCount) {
                    val fmt = audioExtractor.getTrackFormat(i)
                    if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                        audioTrackIdx = i
                        audioExtractor.selectTrack(i)
                        muxAudioTrack = muxer.addTrack(fmt)
                        break
                    }
                }

                if (videoTrackIdx < 0 || audioTrackIdx < 0) return false
                muxer.start()

                val buffer = ByteBuffer.allocate(512 * 1024)
                val info = MediaCodec.BufferInfo()

                fun copyTrack(extractor: MediaExtractor, outTrack: Int) {
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = extractor.sampleTime
                        info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        muxer.writeSampleData(outTrack, buffer, info)
                        extractor.advance()
                    }
                }

                copyTrack(videoExtractor, muxVideoTrack)
                copyTrack(audioExtractor, muxAudioTrack)
                muxer.stop()
                outputFile.exists() && outputFile.length() > 1024L
            } finally {
                runCatching { videoExtractor.release() }
                runCatching { audioExtractor.release() }
                runCatching { muxer.release() }
            }
        }.getOrDefault(false)
    }

    private fun exportToPublicMediaStore(
        file: File,
        displayName: String,
        mimeType: String,
        mediaType: DownloadMediaType
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val resolver = context.contentResolver
            val collection = if (mediaType == DownloadMediaType.VIDEO) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relDir = if (mediaType == DownloadMediaType.VIDEO) {
                "${Environment.DIRECTORY_MOVIES}/MohiMusic"
            } else {
                "${Environment.DIRECTORY_MUSIC}/MohiMusic"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, 32 * 1024) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    private fun getMediaDir(type: DownloadMediaType): File {
        val envDir = if (type == DownloadMediaType.VIDEO) {
            Environment.DIRECTORY_MOVIES
        } else {
            Environment.DIRECTORY_MUSIC
        }
        val dir = File(context.getExternalFilesDir(envDir) ?: context.filesDir, "MohiMusic")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun updateTask(task: ActiveDownloadTask) {
        _activeDownloads.update { it + (task.key to task) }
    }

    private fun updateProgress(key: String, progress: Float, statusText: String) {
        _activeDownloads.update { map ->
            val current = map[key] ?: return@update map
            map + (key to current.copy(progress = progress.coerceIn(0f, 1f), statusText = statusText))
        }
    }

    private fun removeTask(key: String) {
        _activeDownloads.update { it - key }
    }

    companion object {
        fun sanitizeFileName(raw: String): String {
            val cleaned = raw.replace(Regex("[^\\p{L}\\p{N}\\s._-]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(72)
            return cleaned.ifBlank { "MohiMusic_Track" }
        }

        fun formatFileSize(bytes: Long): String {
            if (bytes <= 0L) return "0 KB"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 1.0 -> "%.1f MB".format(mb)
                else -> "%.0f KB".format(kb.coerceAtLeast(1.0))
            }
        }

        internal fun selectHlsVariantPlaylist(
            masterUrl: String,
            playlistText: String,
            maxHeight: Int
        ): String? {
            if (!playlistText.contains("#EXT-X-STREAM-INF")) return null
            val lines = playlistText.lines()
            val variants = mutableListOf<Triple<Int, Int, String>>() // height, bandwidth, url
            var i = 0
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val resMatch = Regex("RESOLUTION=\\d+x(\\d+)").find(line)
                    val bwMatch = Regex("BANDWIDTH=(\\d+)").find(line)
                    val height = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    val bw = bwMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    val nextUrlLine = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
                    if (!nextUrlLine.isNullOrBlank()) {
                        val resolved = resolveUrl(masterUrl, nextUrlLine)
                        variants.add(Triple(height, bw, resolved))
                    }
                }
                i++
            }
            if (variants.isEmpty()) return null
            val withinCap = variants.filter { it.first in 1..maxHeight }
            val chosen = if (withinCap.isNotEmpty()) {
                withinCap.maxWith(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
            } else {
                variants.maxWith(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
            }
            return chosen.third
        }

        internal fun parseHlsSegmentUrls(playlistUrl: String, playlistText: String): List<String> {
            return playlistText.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { resolveUrl(playlistUrl, it) }
        }

        private fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
            return if (relativeOrAbsolute.startsWith("http://") || relativeOrAbsolute.startsWith("https://")) {
                relativeOrAbsolute
            } else {
                runCatching { URI(baseUrl).resolve(relativeOrAbsolute).toString() }
                    .getOrDefault(relativeOrAbsolute)
            }
        }
    }
}
