package com.peecock.ymusic.data.model

import androidx.compose.runtime.Immutable

enum class DownloadMediaType(val label: String) {
    AUDIO("Audio"),
    VIDEO("Video")
}

enum class AudioDownloadFormat(
    val label: String,
    val badge: String,
    val description: String,
    val extension: String,
    val mimeType: String,
    val preferredQuality: AudioQuality
) {
    FLAC_LOSSLESS(
        label = "FLAC Lossless",
        badge = "FLAC",
        description = "16-bit lossless studio audio (.flac)",
        extension = "flac",
        mimeType = "audio/flac",
        preferredQuality = AudioQuality.HIGH
    ),
    WAV_LOSSLESS(
        label = "WAV Studio PCM",
        badge = "WAV",
        description = "Uncompressed 16-bit PCM audio (.wav)",
        extension = "wav",
        mimeType = "audio/wav",
        preferredQuality = AudioQuality.HIGH
    ),
    AAC_320(
        label = "Hi-Fi AAC / M4A",
        badge = "320 kbps",
        description = "Crystal-clear 320 kbps high bitrate (.m4a)",
        extension = "m4a",
        mimeType = "audio/mp4",
        preferredQuality = AudioQuality.HIGH
    ),
    OPUS_160(
        label = "Opus Hi-Res",
        badge = "OPUS",
        description = "Modern high-efficiency audio (.webm)",
        extension = "webm",
        mimeType = "audio/webm",
        preferredQuality = AudioQuality.HIGH
    ),
    AAC_160(
        label = "Balanced AAC",
        badge = "160 kbps",
        description = "Great quality with smaller file size (.m4a)",
        extension = "m4a",
        mimeType = "audio/mp4",
        preferredQuality = AudioQuality.AUTO
    ),
    AAC_96(
        label = "Data Saver AAC",
        badge = "96 kbps",
        description = "Compact file for low storage (.m4a)",
        extension = "m4a",
        mimeType = "audio/mp4",
        preferredQuality = AudioQuality.LOW
    )
}

enum class VideoDownloadQuality(
    val label: String,
    val badge: String,
    val description: String,
    val maxHeight: Int
) {
    UHD_4K(
        label = "4K Ultra HD",
        badge = "2160p 4K",
        description = "Ultra-sharp cinema clarity (up to 2160p)",
        maxHeight = 2160
    ),
    QHD_2K(
        label = "2K Quad HD",
        badge = "1440p 2K",
        description = "High-detail QHD music video (up to 1440p)",
        maxHeight = 1440
    ),
    FHD_1080(
        label = "Full HD",
        badge = "1080p",
        description = "Crisp Full HD standard (up to 1080p)",
        maxHeight = 1080
    ),
    HD_720(
        label = "HD Ready",
        badge = "720p",
        description = "Smooth HD playback with faster download",
        maxHeight = 720
    ),
    SD_480(
        label = "Standard",
        badge = "480p",
        description = "Compact video size for saving storage",
        maxHeight = 480
    )
}

@Immutable
data class DownloadedMedia(
    val id: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String,
    val mediaType: DownloadMediaType,
    val formatLabel: String,
    val fileExtension: String,
    val filePath: String,
    val fileSizeBytes: Long,
    val downloadedAt: Long
) {
    fun toTrack(): Track = Track(
        id = trackId,
        title = title,
        artist = artist,
        album = album,
        durationText = durationText,
        durationMs = durationMs,
        thumbnailUrl = thumbnailUrl,
        isVideo = mediaType == DownloadMediaType.VIDEO
    )
}

@Immutable
data class ActiveDownloadTask(
    val key: String,
    val track: Track,
    val mediaType: DownloadMediaType,
    val formatLabel: String,
    val progress: Float = 0f,
    val statusText: String = "Preparing…"
)
