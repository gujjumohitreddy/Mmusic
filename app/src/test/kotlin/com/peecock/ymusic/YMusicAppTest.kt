package com.peecock.ymusic

import com.peecock.ymusic.data.model.ContentCountries
import com.peecock.ymusic.data.model.EqualizerPresets
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.ThemeMode
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class YMusicAppTest {

    @Test
    fun youtubeVideoIdAndLrcParsingWorkCorrectly() {
        assertEquals(
            "dQw4w9WgXcQ",
            YouTubeMusicClient.extractYouTubeVideoId("https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=abc")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            YouTubeMusicClient.extractYouTubeVideoId("https://youtu.be/dQw4w9WgXcQ")
        )
        assertEquals("3:32", YouTubeMusicClient.formatDurationSeconds(212L))
        assertEquals(212_000L, YouTubeMusicClient.parseDurationMs("3:32"))

        val lrc = "[00:12.50] First line\n[01:05.00] Second line"
        val parsed = LyricsClient.parseLrc(lrc)
        assertEquals(2, parsed.size)
        assertEquals(12_500L, parsed[0].timestampMs)
        assertEquals("First line", parsed[0].text)
        assertEquals(65_000L, parsed[1].timestampMs)
    }

    @Test
    fun mornyeEqualizerPresetsAndMediaStreamModelsAreValid() {
        assertTrue(EqualizerPresets.all.size >= 5)
        EqualizerPresets.all.forEach { preset ->
            assertEquals(5, preset.bandLevelsDb.size)
        }
        assertEquals(3, ThemeMode.entries.size)
        assertEquals(2, PlaybackMode.entries.size)

        val audioOnly = ResolvedMediaStream(audioUrl = "https://example.com/audio.m4a")
        assertFalse(audioOnly.hasVideo)
        assertFalse(audioOnly.hasFullVideo)

        val ambientVideo = ResolvedMediaStream(
            audioUrl = "https://aac.saavncdn.com/song_320.mp4",
            ambientVideoUrl = "https://video-ssl.itunes.apple.com/clip.m4v"
        )
        assertTrue(ambientVideo.hasVideo)
        assertFalse(ambientVideo.hasFullVideo)

        val dualStream = ResolvedMediaStream(
            audioUrl = "https://example.com/audio.m4a",
            videoUrl = "https://example.com/video.mp4",
            videoResolutionLabel = "720p"
        )
        assertTrue(dualStream.hasVideo)
        assertTrue(dualStream.hasFullVideo)
    }

    @Test
    fun defaultIndiaAndMultiCountrySelectionAreConfigured() {
        val defaultCountries = ContentCountries.defaultSelection()
        assertEquals(1, defaultCountries.size)
        assertEquals("IN", defaultCountries.first().code)
        assertEquals("India", defaultCountries.first().name)
        assertTrue(ContentCountries.all.size >= 10)
        assertNotNull(ContentCountries.byCode("US"))
        assertNotNull(ContentCountries.byCode("KR"))
        assertNotNull(ContentCountries.byCode("JP"))
    }

    @Test
    fun jioSaavnDesDecryptionAndTitleCleaningWork() {
        assertEquals("Mehrama", JioSaavnClient.cleanTrackTitle("Mehrama (Extended)"))
        assertEquals(
            "Kesariya",
            JioSaavnClient.cleanTrackTitle("Kesariya (From \"Brahmastra\") | Official Video")
        )
        assertEquals("Pritam", JioSaavnClient.cleanArtistName("Pritam, Darshan Raval"))
        assertEquals("Arijit Singh", JioSaavnClient.cleanArtistName("Arijit Singh - Topic"))

        val sampleUrl = "https://aac.saavncdn.com/123/test_track_96.mp4"
        val keySpec = SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES")
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec)
        val encryptedBase64 = Base64.getEncoder().encodeToString(
            cipher.doFinal(sampleUrl.toByteArray(Charsets.UTF_8))
        )

        val decrypted = JioSaavnClient.decryptMediaUrl(encryptedBase64)
        assertEquals(sampleUrl, decrypted)
    }

    @Test
    fun dailymotionMetadataQualityParserExtractsHlsStream() {
        val sampleJson = """
            {
              "title": "Mehrama Official Music Video",
              "qualities": {
                "auto": [
                  {
                    "type": "application/x-mpegURL",
                    "url": "https://www.dailymotion.com/cdn/manifest/video/x8abcde.m3u8?sec=token"
                  }
                ]
              }
            }
        """.trimIndent()
        val root = Json.parseToJsonElement(sampleJson).jsonObject
        val candidate = VideoStreamClient.parseDailymotionMetadataQualities(root)
        assertNotNull(candidate)
        assertEquals("https://www.dailymotion.com/cdn/manifest/video/x8abcde.m3u8?sec=token", candidate?.url)
        assertTrue(candidate?.isHls == true)
        assertTrue(candidate?.isFullLength == true)
        assertEquals("DAILYMOTION", candidate?.source)
    }
}
