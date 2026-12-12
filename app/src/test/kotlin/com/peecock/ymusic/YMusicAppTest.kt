package com.peecock.ymusic

import com.peecock.ymusic.data.download.AudioLosslessTranscoder
import com.peecock.ymusic.data.download.MediaDownloadManager
import com.peecock.ymusic.data.model.AudioDownloadFormat
import com.peecock.ymusic.data.model.ContentCountries
import com.peecock.ymusic.data.model.EqualizerPresets
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.ProviderIds
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.ThemeMode
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.model.VideoDownloadQuality
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.MornyeRegistryClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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

    @Test
    fun losslessFlacAndWavEncodersProduceValidStandardHeaders() {
        val sampleCount = 512
        val channels = 2
        val pcm = ByteArray(sampleCount * channels * 2) { idx -> (idx * 17 and 0xFF).toByte() }

        val flacOut = ByteArrayOutputStream()
        AudioLosslessTranscoder.writePcm16AsFlac(pcm, sampleRate = 44100, channels = channels, out = flacOut)
        val flacBytes = flacOut.toByteArray()
        assertEquals("fLaC", String(flacBytes, 0, 4, Charsets.US_ASCII))
        assertEquals(0x80.toByte(), flacBytes[4]) // isLast=1, STREAMINFO=0
        assertEquals(34, flacBytes[7].toInt() and 0xFF) // STREAMINFO length = 34
        // First frame sync bytes at offset 4 + 4 + 34 = 42
        assertEquals(0xFF.toByte(), flacBytes[42])
        assertEquals(0xF8.toByte(), flacBytes[43])

        val wavOut = ByteArrayOutputStream()
        AudioLosslessTranscoder.writePcm16AsWav(pcm, sampleRate = 48000, channels = channels, out = wavOut)
        val wavBytes = wavOut.toByteArray()
        assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wavBytes, 8, 4, Charsets.US_ASCII))
        assertEquals(44 + pcm.size, wavBytes.size)
    }

    @Test
    fun downloadFormatsSupportFlacAnd4kHlsSelection() {
        assertTrue(AudioDownloadFormat.entries.any { it == AudioDownloadFormat.FLAC_LOSSLESS })
        assertTrue(AudioDownloadFormat.entries.any { it == AudioDownloadFormat.WAV_LOSSLESS })
        assertEquals(2160, VideoDownloadQuality.UHD_4K.maxHeight)

        val masterPlaylist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720
            video_720p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            video_1080p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160
            video_4k.m3u8
        """.trimIndent()

        val selected4k = MediaDownloadManager.selectHlsVariantPlaylist(
            masterUrl = "https://cdn.example.com/hls/master.m3u8",
            playlistText = masterPlaylist,
            maxHeight = 2160
        )
        assertEquals("https://cdn.example.com/hls/video_4k.m3u8", selected4k)

        val selected720 = MediaDownloadManager.selectHlsVariantPlaylist(
            masterUrl = "https://cdn.example.com/hls/master.m3u8",
            playlistText = masterPlaylist,
            maxHeight = 720
        )
        assertEquals("https://cdn.example.com/hls/video_720p.m3u8", selected720)
        assertEquals("2.5 MB", MediaDownloadManager.formatFileSize((2.5 * 1024 * 1024).toLong()))
        assertEquals("Kesariya - Arijit Singh", MediaDownloadManager.sanitizeFileName("Kesariya / : * - Arijit Singh"))
    }

    @Test
    fun strictTrackMatchingRejectsWrongSongsAndRemixes() {
        // Exact song + artist match passes
        val goodScore = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Kesariya (From \"Brahmastra\") | Official Video",
            cleanTargetTitle = "Kesariya",
            cleanTargetArtist = "Arijit Singh",
            candidateTitle = "Kesariya (From \"Brahmastra\")",
            candidateArtistOrMeta = "Pritam, Arijit Singh, Amitabh Bhattacharya",
            expectedDurationMs = 268_000L,
            candidateDurationSec = 268
        )
        assertNotNull(goodScore)

        // Completely different song with different artist must be rejected (null)
        val wrongSong = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Chuttamalle Full Video Song",
            cleanTargetTitle = "Chuttamalle",
            cleanTargetArtist = "Shilpa Rao",
            candidateTitle = "Devara Theme",
            candidateArtistOrMeta = "Anirudh Ravichander",
            expectedDurationMs = 222_000L,
            candidateDurationSec = 180
        )
        assertEquals(null, wrongSong)

        // Remix/Lo-Fi candidate when user asked for original song must be rejected
        val remixMismatch = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Kesariya",
            cleanTargetTitle = "Kesariya",
            cleanTargetArtist = "Arijit Singh",
            candidateTitle = "Kesariya (Lofi Remix)",
            candidateArtistOrMeta = "Arijit Singh",
            expectedDurationMs = 268_000L,
            candidateDurationSec = 260
        )
        assertEquals(null, remixMismatch)

        // Duration mismatch (>45s off, e.g. teaser vs full song) must be rejected
        val durationMismatch = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Kesariya",
            cleanTargetTitle = "Kesariya",
            cleanTargetArtist = "Arijit Singh",
            candidateTitle = "Kesariya",
            candidateArtistOrMeta = "Arijit Singh",
            expectedDurationMs = 268_000L,
            candidateDurationSec = 95
        )
        assertEquals(null, durationMismatch)
    }

    @Test
    fun searchRelevanceFiltersIrrelevantSongsAndRanksExactMatchesFirst() {
        val mixedResults = listOf(
            Track(id = "rel11111111", title = "Apna Bana Le", artist = "Arijit Singh", durationMs = 261_000L),
            Track(id = "rem22222222", title = "Kesariya (Slowed + Reverb Remix)", artist = "DJ Mix", durationMs = 280_000L),
            Track(id = "juk33333333", title = "Kesariya & Best Bollywood Jukebox", artist = "Sony Music", durationMs = 1_800_000L),
            Track(id = "ori44444444", title = "Kesariya (From \"Brahmastra\")", artist = "Pritam, Arijit Singh", durationMs = 268_000L),
            Track(id = "irr55555555", title = "Raataan Lambiyan", artist = "Jubin Nautiyal", durationMs = 230_000L),
            Track(id = "off66666666", title = "Kesariya", artist = "Arijit Singh", durationMs = 268_000L)
        )

        val ranked = YouTubeMusicClient.rankAndFilterSearchResults(
            query = "Kesariya",
            tracks = mixedResults,
            filter = SearchFilter.SONGS
        )

        // Completely irrelevant songs must be stripped out
        assertTrue(ranked.none { it.id == "rel11111111" })
        assertTrue(ranked.none { it.id == "irr55555555" })
        // Exact original matches must rank ahead of remix and jukebox
        assertTrue(ranked.first().id == "off66666666" || ranked.first().id == "ori44444444")
        val originalIdx = ranked.indexOfFirst { it.id == "off66666666" }
        val remixIdx = ranked.indexOfFirst { it.id == "rem22222222" }
        assertTrue(originalIdx in 0 until remixIdx)

        // Searching by artist name should still keep that artist's songs and remove other artists
        val artistSearch = YouTubeMusicClient.rankAndFilterSearchResults(
            query = "Arijit Singh",
            tracks = mixedResults,
            filter = SearchFilter.SONGS
        )
        assertTrue(artistSearch.any { it.id == "rel11111111" })
        assertTrue(artistSearch.any { it.id == "off66666666" })
        assertTrue(artistSearch.none { it.id == "irr55555555" })
    }

    @Test
    fun soundtrackSearchBoostsAlbumMatchesAndFiltersTrailersOrScenes() {
        val mixedMovieResults = listOf(
            Track(
                id = "trl11111111",
                title = "Silver Horizon Official Trailer | 4K",
                artist = "Cinema Studio",
                durationMs = 155_000L,
                isVideo = true
            ),
            Track(
                id = "scn22222222",
                title = "Silver Horizon Climax Fight Scene",
                artist = "Action Clips",
                durationMs = 210_000L,
                isVideo = true
            ),
            Track(
                id = "rev33333333",
                title = "Silver Horizon Movie Review & Public Talk",
                artist = "Film Critic",
                durationMs = 420_000L,
                isVideo = true
            ),
            Track(
                id = "sng44444444",
                title = "Midnight Echoes Full Video Song",
                artist = "Composer Collective",
                album = "Silver Horizon (Original Motion Picture Soundtrack)",
                durationMs = 245_000L,
                isVideo = true
            ),
            Track(
                id = "sng55555555",
                title = "Starlight Melody",
                artist = "Lead Vocalist",
                album = "Silver Horizon",
                durationMs = 232_000L,
                isVideo = false
            ),
            Track(
                id = "irr66666666",
                title = "Unrelated Dance Beat",
                artist = "Other Artist",
                album = "Other Album",
                durationMs = 205_000L,
                isVideo = true
            )
        )

        val ranked = YouTubeMusicClient.rankAndFilterSearchResults(
            query = "Silver Horizon",
            tracks = mixedMovieResults,
            filter = SearchFilter.VIDEOS
        )

        assertTrue(ranked.any { it.id == "sng44444444" })
        assertTrue(ranked.any { it.id == "sng55555555" })
        assertTrue(ranked.none { it.id == "trl11111111" })
        assertTrue(ranked.none { it.id == "scn22222222" })
        assertTrue(ranked.none { it.id == "rev33333333" })
        assertTrue(ranked.none { it.id == "irr66666666" })
    }

    @Test
    fun newPipeHlsExtractorAndMornyeHifiManifestParsersWorkCorrectly() {
        val hlsPlaylist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            variant_720p/index.m3u8
        """.trimIndent()
        val resolvedEntry = NewPipeStreamClient.extractFirstHlsEntryUrl(
            playlistUrl = "https://cdn.example.com/live/master.m3u8",
            playlistBody = hlsPlaylist
        )
        assertEquals("https://cdn.example.com/live/variant_720p/index.m3u8", resolvedEntry)

        val searchJson = """
            {
              "data": {
                "items": [
                  {
                    "id": "987654",
                    "title": "Starlight Melody",
                    "artist": { "name": "Lead Vocalist" },
                    "duration": 232
                  }
                ]
              }
            }
        """.trimIndent()
        val parsedTracks = MornyeProvidersClient.parseHifiSearchTracks(Json.parseToJsonElement(searchJson))
        assertEquals(1, parsedTracks.size)
        assertEquals("987654", parsedTracks.first().id)
        assertEquals("Lead Vocalist", parsedTracks.first().artist)

        val directTrackJson = """{ "OriginalTrackUrl": "https://audio.example.com/stream.flac" }"""
        assertEquals(
            "https://audio.example.com/stream.flac",
            MornyeProvidersClient.parseHifiTrackStreamUrl(Json.parseToJsonElement(directTrackJson))
        )

        val manifestPayload = """{"mimeType":"audio/flac","urls":["https://cdn.example.com/lossless.flac"]}"""
        val manifestB64 = Base64.getEncoder().encodeToString(manifestPayload.toByteArray(Charsets.UTF_8))
        val manifestJson = """{ "data": { "manifest": "$manifestB64" } }"""
        assertEquals(
            "https://cdn.example.com/lossless.flac",
            MornyeProvidersClient.parseHifiTrackStreamUrl(Json.parseToJsonElement(manifestJson))
        )
    }

    @Test
    fun mornyeRegistryNormalizationAndCatalogParsingWorkCorrectly() {
        val rawUrl = MornyeRegistryClient.normalizeRepositoryUrlToRawRegistry(
            "https://github.com/mornyeapp/Mornye-Extension"
        )
        assertEquals(
            "https://raw.githubusercontent.com/mornyeapp/Mornye-Extension/main/registry.json",
            rawUrl
        )

        val directJsonUrl = MornyeRegistryClient.normalizeRepositoryUrlToRawRegistry(
            "https://example.org/custom/registry-unified.json"
        )
        assertEquals("https://example.org/custom/registry-unified.json", directJsonUrl)

        val sampleRegistry = """
            {
              "extensions": [
                {
                  "id": "tidal-hifi-web",
                  "name": "Tidal HiFi Web",
                  "version": "1.2.0",
                  "description": "Lossless audio via HiFi-API",
                  "author": "Mornye",
                  "category": "streaming"
                },
                {
                  "id": "lrclib-lyrics",
                  "name": "LRCLIB Lyrics",
                  "version": "1.0.1",
                  "description": "Synced lyrics",
                  "author": "Community",
                  "category": "lyrics"
                }
              ]
            }
        """.trimIndent()

        val client = MornyeRegistryClient()
        val parsed = client.parseRegistryJson(sampleRegistry, "Mornye Official Extensions")
        assertEquals(2, parsed.size)
        assertEquals(ProviderIds.MORNYE_HIFI, parsed[0].mappedProviderId)
        assertEquals(ProviderIds.LRCLIB, parsed[1].mappedProviderId)
    }

    @Test
    fun fuzzyTypoAndCompactPhraseSearchMatchesExactSong() {
        val candidates = listOf(
            Track(id = "unr11111111", title = "Ocean Breeze", artist = "Calm Band", durationMs = 210_000L),
            Track(id = "tgt22222222", title = "Starlight Serenade (Official Video)", artist = "Aurora Ensemble", durationMs = 240_000L),
            Track(id = "tgt33333333", title = "Golden Horizon", artist = "Skyline Singers", durationMs = 225_000L)
        )

        // Single-character typo should still find the exact target song and exclude unrelated songs
        val typoRanked = YouTubeMusicClient.rankAndFilterSearchResults(
            query = "Starlite Serenad",
            tracks = candidates,
            filter = SearchFilter.SONGS
        )
        assertTrue(typoRanked.isNotEmpty())
        assertEquals("tgt22222222", typoRanked.first().id)
        assertTrue(typoRanked.none { it.id == "unr11111111" })

        // Missing spaces (compact query) should still match the exact song
        val compactRanked = YouTubeMusicClient.rankAndFilterSearchResults(
            query = "goldenhorizon",
            tracks = candidates,
            filter = SearchFilter.SONGS
        )
        assertTrue(compactRanked.isNotEmpty())
        assertEquals("tgt33333333", compactRanked.first().id)
    }
}
