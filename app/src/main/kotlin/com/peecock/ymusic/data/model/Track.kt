package com.peecock.ymusic.data.model

import kotlinx.serialization.Serializable

@Serializable
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationText: String? = null,
    val durationMs: Long = 0L,
    val thumbnailUrl: String = defaultThumbnailUrl(id),
    val isVideo: Boolean = false
) {
    companion object {
        fun defaultThumbnailUrl(videoId: String): String =
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
    }
}

data class PlaylistSummary(
    val id: String,
    val name: String,
    val coverUrl: String?,
    val songCount: Int,
    val createdAt: Long = 0L
)

data class ResolvedMediaStream(
    val audioUrl: String,
    val videoUrl: String? = null,
    val muxedVideoUrl: String? = null,
    val hlsManifestUrl: String? = null,
    val ambientVideoUrl: String? = null,
    val fallbackVideoUrls: List<String> = emptyList(),
    val ambientVideoIsFullLength: Boolean = false,
    val audioCodecLabel: String = "AAC • 128 kbps",
    val audioBitrateKbps: Int = 128,
    val videoResolutionLabel: String? = null,
    val userAgent: String? = null,
    val sourceClient: String = "InnerTube"
) {
    val hasFullVideo: Boolean
        get() = !videoUrl.isNullOrBlank() ||
            !muxedVideoUrl.isNullOrBlank() ||
            !hlsManifestUrl.isNullOrBlank()

    val hasVideo: Boolean
        get() = hasFullVideo || !ambientVideoUrl.isNullOrBlank() || fallbackVideoUrls.isNotEmpty()
}

enum class PlaybackMode(val label: String) {
    AUDIO("Audio"),
    VIDEO("Video")
}

enum class ThemeMode(val label: String, val description: String) {
    MORNYE_DARK("Mornye Dark", "Deep obsidian glass with luminous accents"),
    AMOLED_BLACK("AMOLED Black", "True pure-black surface for OLED displays"),
    MORNYE_LIGHT("Mornye Light", "Crisp porcelain daylight workspace")
}

data class EqualizerPreset(
    val id: String,
    val label: String,
    val bandLevelsDb: List<Float> // 5 bands: 60Hz, 230Hz, 910Hz, 3.6kHz, 14kHz (-12f..12f dB)
)

object EqualizerPresets {
    val all = listOf(
        EqualizerPreset("flat", "Flat", listOf(0f, 0f, 0f, 0f, 0f)),
        EqualizerPreset("mornye_hifi", "Mornye Hi-Fi", listOf(3.5f, 1.5f, 0.5f, 2.5f, 4.0f)),
        EqualizerPreset("bass_boost", "Bass Boost", listOf(6.0f, 4.0f, 0.5f, 0.0f, 1.0f)),
        EqualizerPreset("vocal", "Vocal Clarity", listOf(-1.5f, 0.5f, 4.5f, 3.5f, 1.0f)),
        EqualizerPreset("acoustic", "Acoustic", listOf(2.0f, 1.5f, 1.0f, 2.5f, 2.0f)),
        EqualizerPreset("electronic", "Electronic", listOf(5.0f, 2.0f, -1.0f, 3.0f, 5.0f)),
        EqualizerPreset("late_night", "Late Night", listOf(3.0f, 1.0f, 1.5f, -1.0f, -2.5f))
    )
}

data class MusicSection(
    val title: String,
    val subtitle: String? = null,
    val tracks: List<Track>
)

data class LyricLine(
    val timestampMs: Long,
    val text: String
)

data class LyricsResult(
    val syncedLines: List<LyricLine> = emptyList(),
    val plainLyrics: String? = null,
    val instrumental: Boolean = false
) {
    val hasLyrics: Boolean
        get() = syncedLines.isNotEmpty() || !plainLyrics.isNullOrBlank() || instrumental
}

enum class SearchFilter(val label: String, val params: String) {
    SONGS("Songs", "EgWKAQIIAWoKEAkQBRAKEAMQBA=="),
    VIDEOS("Videos", "EgWKAQIQAWoKEAkQBRAKEAMQBA=="),
    ALL("All", "")
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE
}

enum class AudioQuality(val label: String, val description: String) {
    AUTO("Balanced", "Adaptive bitrate for instant, smooth streaming"),
    HIGH("Hi-Res / High", "Highest available Opus/AAC audio & HD video"),
    LOW("Data Saver", "Efficient lower bitrate for slower networks")
}

data class ContentCountry(
    val code: String,
    val name: String,
    val subtitle: String,
    val musicQuery: String,
    val videoQuery: String
)

object ContentCountries {
    const val DEFAULT_CODE = "IN"

    val all = listOf(
        ContentCountry(
            code = "IN",
            name = "India",
            subtitle = "Bollywood, Telugu, Tamil, Punjabi & Indie",
            musicQuery = "Bollywood Hindi Telugu Tamil Punjabi trending hit songs 2025",
            videoQuery = "Indian Bollywood Telugu Tamil official music video 2025"
        ),
        ContentCountry(
            code = "US",
            name = "United States",
            subtitle = "Billboard Pop, Hip-Hop & R&B",
            musicQuery = "US Billboard Top 100 trending hit songs 2025",
            videoQuery = "US trending official music video 2025"
        ),
        ContentCountry(
            code = "GB",
            name = "United Kingdom",
            subtitle = "UK Official Charts, Pop & Indie",
            musicQuery = "UK Official Top 40 trending songs 2025",
            videoQuery = "UK Pop official music video 2025"
        ),
        ContentCountry(
            code = "KR",
            name = "South Korea",
            subtitle = "K-Pop, K-Indie & OSTs",
            musicQuery = "K-Pop Korean trending hit songs 2025",
            videoQuery = "K-Pop official music video 2025"
        ),
        ContentCountry(
            code = "JP",
            name = "Japan",
            subtitle = "J-Pop, Anime OST & City Pop",
            musicQuery = "J-Pop Japanese trending hit songs 2025",
            videoQuery = "J-Pop official music video 2025"
        ),
        ContentCountry(
            code = "PK",
            name = "Pakistan",
            subtitle = "Coke Studio, Sufi & Pop",
            musicQuery = "Pakistani hit songs Coke Studio Atif Aslam 2025",
            videoQuery = "Pakistani official music video 2025"
        ),
        ContentCountry(
            code = "ES",
            name = "Spain & Latin",
            subtitle = "Latin Pop, Reggaeton & Urbano",
            musicQuery = "Latin Spanish Reggaeton top hits 2025",
            videoQuery = "Latin Reggaeton official music video 2025"
        ),
        ContentCountry(
            code = "BR",
            name = "Brazil",
            subtitle = "Brazilian Pop, Sertanejo & Funk",
            musicQuery = "Brazil top trending songs Sertanejo Pop 2025",
            videoQuery = "Brazil official music video 2025"
        ),
        ContentCountry(
            code = "CA",
            name = "Canada",
            subtitle = "Canadian Pop, Rap & Indie",
            musicQuery = "Canadian top trending songs 2025",
            videoQuery = "Canada official music video 2025"
        ),
        ContentCountry(
            code = "AU",
            name = "Australia",
            subtitle = "Australian Pop, Dance & Indie",
            musicQuery = "Australia top trending songs 2025",
            videoQuery = "Australia official music video 2025"
        ),
        ContentCountry(
            code = "DE",
            name = "Germany",
            subtitle = "German Pop, Rap & Electronic",
            musicQuery = "Germany top charts songs 2025",
            videoQuery = "Germany official music video 2025"
        ),
        ContentCountry(
            code = "FR",
            name = "France",
            subtitle = "French Pop, Rap & Chanson",
            musicQuery = "France top trending songs 2025",
            videoQuery = "France official music video 2025"
        )
    )

    fun byCode(code: String): ContentCountry? = all.firstOrNull { it.code.equals(code, ignoreCase = true) }

    fun defaultSelection(): List<ContentCountry> = listOf(all.first())
}

data class MoodCategory(
    val id: String,
    val label: String,
    val query: String?,
    val preferVideo: Boolean = false,
    val regionAware: Boolean = true
)

object MoodCategories {
    val all = listOf(
        MoodCategory("all", "For You", null),
        MoodCategory("videos", "Music Videos", "official music video trending hits 2025", preferVideo = true),
        MoodCategory("bollywood", "Bollywood", "Bollywood latest Hindi hit songs 2025", regionAware = false),
        MoodCategory("south", "Telugu & Tamil", "Telugu Tamil latest hit songs 2025 Anirudh", regionAware = false),
        MoodCategory("punjabi", "Punjabi", "Punjabi latest hit songs 2025 Diljit Dosanjh Karan Aujla", regionAware = false),
        MoodCategory("chill", "Chill", "chill lofi acoustic vibes songs"),
        MoodCategory("workout", "Workout", "workout gym hype energy songs"),
        MoodCategory("devotional", "Sufi & Soul", "Sufi soulful acoustic indie Indian songs", regionAware = false),
        MoodCategory("night", "Late Night", "late night romantic slow chill songs")
    )
}
