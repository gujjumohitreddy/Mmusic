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
import com.peecock.ymusic.data.remote.GitHubMediaClients
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MediaUrlValidator
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.MornyeRegistryClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.OpenYouTubeClients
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

    @Test
    fun strictDownloadMatchingRejectsMovieTitleAndLanguageMismatches() {
        // A different song whose title only contains the movie/album name must be rejected
        val differentSongSameAlbum = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Crimson Dawn - Silver Horizon",
            cleanTargetTitle = "Crimson Dawn - Silver Horizon",
            cleanTargetArtist = "Aurora Ensemble",
            candidateTitle = "Silver Horizon",
            candidateArtistOrMeta = "Aurora Ensemble",
            expectedDurationMs = 240_000L,
            candidateDurationSec = 238
        )
        assertEquals(null, differentSongSameAlbum)

        // Language mismatch (e.g., Telugu requested vs Tamil candidate) must be rejected
        val wrongLanguage = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Starlight Serenade (Telugu)",
            cleanTargetTitle = "Starlight Serenade",
            cleanTargetArtist = "Aurora Ensemble",
            candidateTitle = "Starlight Serenade (Tamil)",
            candidateArtistOrMeta = "Aurora Ensemble - Tamil",
            expectedDurationMs = 240_000L,
            candidateDurationSec = 240
        )
        assertEquals(null, wrongLanguage)

        // Exact same song and matching language passes cleanly
        val exactSameLanguage = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Starlight Serenade (Telugu)",
            cleanTargetTitle = "Starlight Serenade",
            cleanTargetArtist = "Aurora Ensemble",
            candidateTitle = "Starlight Serenade (Telugu)",
            candidateArtistOrMeta = "Aurora Ensemble - Telugu",
            expectedDurationMs = 240_000L,
            candidateDurationSec = 241
        )
        assertNotNull(exactSameLanguage)
    }

    @Test
    fun libreTubePipedAndInvidiousClientParsersWorkCorrectly() {
        val pipedInstancesJson = """
            [
              {"name": "Private Coffee", "api_url": "https://api.piped.private.coffee", "up_to_date": true},
              {"name": "Stale Node", "api_url": "https://stale.example.com", "up_to_date": false}
            ]
        """.trimIndent()
        val parsedPipedInstances = OpenYouTubeClients.parsePipedInstancesJson(pipedInstancesJson)
        assertEquals(listOf("https://api.piped.private.coffee"), parsedPipedInstances)

        val pipedStreamJson = """
            {
              "hls": "https://pipedproxy.example.com/manifest/hls/master.m3u8",
              "audioStreams": [
                {"url": "https://pipedproxy.example.com/audio_128.m4a", "bitrate": 128000, "mimeType": "audio/mp4"}
              ],
              "videoStreams": [
                {"url": "https://pipedproxy.example.com/muxed_720.mp4", "height": 720, "bitrate": 1500000, "videoOnly": false, "mimeType": "video/mp4", "codec": "avc1"},
                {"url": "https://pipedproxy.example.com/video_1080.mp4", "height": 1080, "bitrate": 3200000, "videoOnly": true, "mimeType": "video/mp4", "codec": "avc1"}
              ]
            }
        """.trimIndent()
        val pipedStream = OpenYouTubeClients.parsePipedStreamJson(pipedStreamJson)
        assertNotNull(pipedStream)
        assertEquals("LIBRETUBE_PIPED", pipedStream?.sourceClient)
        assertEquals("https://pipedproxy.example.com/manifest/hls/master.m3u8", pipedStream?.hlsManifestUrl)
        assertEquals("https://pipedproxy.example.com/muxed_720.mp4", pipedStream?.muxedVideoUrl)
        assertTrue(pipedStream?.hasFullVideo == true)

        val invidiousInstancesJson = """
            [
              ["inv.nadeko.net", {"type": "https", "uri": "https://inv.nadeko.net", "api": true}],
              ["noapi.example.com", {"type": "https", "uri": "https://noapi.example.com", "api": false}]
            ]
        """.trimIndent()
        val parsedInvInstances = OpenYouTubeClients.parseInvidiousInstancesJson(invidiousInstancesJson)
        assertEquals(listOf("https://inv.nadeko.net"), parsedInvInstances)

        val invidiousVideoJson = """
            {
              "formatStreams": [
                {"url": "/latest_version?id=abc12345678&itag=22&local=true", "resolution": "720p", "type": "video/mp4", "bitrate": "1400000"}
              ],
              "adaptiveFormats": [
                {"url": "/latest_version?id=abc12345678&itag=140&local=true", "type": "audio/mp4", "bitrate": "129000"}
              ]
            }
        """.trimIndent()
        val invStream = OpenYouTubeClients.parseInvidiousVideoJson(invidiousVideoJson, "https://inv.nadeko.net")
        assertNotNull(invStream)
        assertEquals("INVIDIOUS_YT", invStream?.sourceClient)
        assertEquals(
            "https://inv.nadeko.net/latest_version?id=abc12345678&itag=22&local=true",
            invStream?.muxedVideoUrl
        )
        assertEquals(
            "https://inv.nadeko.net/latest_version?id=abc12345678&itag=140&local=true",
            invStream?.audioUrl
        )
        assertTrue(invStream?.hasFullVideo == true)
    }

    @Test
    fun cobaltHyperpipeOdyseeParsersAndNewPipeUaAlignmentWorkCorrectly() {
        val cobaltVideoJson = """{"status":"tunnel","url":"https://cobalt.example.com/tunnel/video_720.mp4"}"""
        val cobaltVideo = GitHubMediaClients.parseCobaltResponseJson(cobaltVideoJson, preferFullVideo = true, qualityLabel = "720p")
        assertNotNull(cobaltVideo)
        assertEquals("COBALT_YT", cobaltVideo?.sourceClient)
        assertEquals("https://cobalt.example.com/tunnel/video_720.mp4", cobaltVideo?.muxedVideoUrl)
        assertTrue(cobaltVideo?.hasFullVideo == true)

        val cobaltErr = GitHubMediaClients.parseCobaltResponseJson("""{"status":"error"}""", preferFullVideo = false)
        assertEquals(null, cobaltErr)

        val hyperpipeJson = """
            {
              "audioStreams": [
                {"url": "https://hp.example.com/stream_160.m4a", "bitrate": 160000, "mimeType": "audio/mp4"}
              ]
            }
        """.trimIndent()
        val hpStream = GitHubMediaClients.parseHyperpipeStreamJson(hyperpipeJson)
        assertNotNull(hpStream)
        assertEquals("HYPERPIPE", hpStream?.sourceClient)
        assertEquals("https://hp.example.com/stream_160.m4a", hpStream?.audioUrl)

        val odyseeSearchJson = """
            [
              {"name": "starlight-melody", "claimId": "abcdef123456", "title": "Starlight Melody (Official Video)", "channel": "Aurora Ensemble", "duration": 235}
            ]
        """.trimIndent()
        val claims = GitHubMediaClients.parseOdyseeSearchClaims(
            rawJson = odyseeSearchJson,
            rawTargetTitle = "Starlight Melody Full Video Song",
            cleanTargetTitle = JioSaavnClient.cleanTrackTitle("Starlight Melody Full Video Song"),
            cleanTargetArtist = "Aurora Ensemble",
            expectedDurationMs = 235_000L
        )
        assertEquals(listOf("lbry://starlight-melody#abcdef123456"), claims)
        assertEquals(
            "https://cdn.odysee.example/v6/streams/starlight.mp4",
            GitHubMediaClients.parseOdyseeRpcStreamUrl("""{"result":{"streaming_url":"https://cdn.odysee.example/v6/streams/starlight.mp4"}}""")
        )

        // Verify NewPipe UA aligns with stream URL client parameter
        assertEquals(
            NewPipeStreamClient.ANDROID_CLIENT_UA,
            NewPipeStreamClient.resolveUserAgentForStreamUrl("https://rr1.googlevideo.com/videoplayback?c=ANDROID&itag=140")
        )
        assertEquals(
            NewPipeStreamClient.IOS_CLIENT_UA,
            NewPipeStreamClient.resolveUserAgentForStreamUrl("https://rr1.googlevideo.com/videoplayback?c=IOS&itag=22")
        )
        assertEquals(
            "Starlight Melody",
            JioSaavnClient.cleanTrackTitle("Starlight Melody Full Video Song | 4K")
        )
    }

    @Test
    fun mediaValidatorRejectsHtmlErrorsAndUploaderChannelTitlesMatchCleanly() {
        // HTML / JSON / plain-text 200 OK proxy error pages MUST be rejected
        assertFalse(MediaUrlValidator.isPlayableMediaContentType("text/html; charset=utf-8"))
        assertFalse(MediaUrlValidator.isPlayableMediaContentType("application/json"))
        assertFalse(MediaUrlValidator.isPlayableMediaContentType("text/plain"))
        assertFalse(MediaUrlValidator.isPlayableHlsManifest("text/html", "<html><body>Blocked</body></html>"))

        // Real audio, video, binary octet-stream, and #EXTM3U HLS MUST pass
        assertTrue(MediaUrlValidator.isPlayableMediaContentType("video/mp4"))
        assertTrue(MediaUrlValidator.isPlayableMediaContentType("audio/mp4"))
        assertTrue(MediaUrlValidator.isPlayableMediaContentType("application/octet-stream"))
        assertTrue(MediaUrlValidator.isPlayableHlsManifest("application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-VERSION:3"))

        // YouTube uploader channels (Pictures / Videos / Media / TV) must be treated as generic labels
        assertTrue(JioSaavnClient.isGenericLabel("SilverLine Pictures"))
        assertTrue(JioSaavnClient.isGenericLabel("Galaxy Videos"))
        assertFalse(JioSaavnClient.isGenericLabel("Aurora Ensemble"))

        // Mid-title YouTube upload suffixes must be stripped so catalog audio/video engines match
        val cleaned = JioSaavnClient.cleanTrackTitle("MIDNIGHT ECHOES VIDEO SONG - SILVER HORIZON - 4K")
        assertEquals("MIDNIGHT ECHOES", cleaned)
        val matched = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "MIDNIGHT ECHOES VIDEO SONG - SILVER HORIZON - 4K",
            cleanTargetTitle = cleaned,
            cleanTargetArtist = "SilverLine Pictures",
            candidateTitle = "Midnight Echoes",
            candidateArtistOrMeta = "Lead Vocalist",
            expectedDurationMs = 248_000L,
            candidateDurationSec = 245
        )
        assertNotNull(matched)
    }

    @Test
    fun transliterationAndOdyseeResolveMatchingWorksReliably() {
        // Transliterated Indian spelling variants must match while unrelated words stay rejected
        assertTrue(JioSaavnClient.tokensMatch("andamaina", "andamanani"))
        assertTrue(JioSaavnClient.tokensMatch("maramanishi", "maramanasi"))
        assertFalse(JioSaavnClient.tokensMatch("premarani", "premakatha"))
        assertFalse(JioSaavnClient.tokensMatch("andamaina", "andagadu"))

        // Full-title match with transliteration variant passes cleanly
        val translitScore = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Andamaina Premarani Full Video Song",
            cleanTargetTitle = "Andamaina Premarani",
            cleanTargetArtist = "Aditya Music",
            candidateTitle = "Andamanani Premarani",
            candidateArtistOrMeta = "S.P. Balasubrahmanyam, Udit Narayan",
            expectedDurationMs = 306_000L,
            candidateDurationSec = 288
        )
        assertNotNull(translitScore)

        // Exact title match tolerates theatrical video edit vs full album track duration difference
        val videoVsAlbumScore = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "O MARAMANISHI VIDEO SONG - ROBO",
            cleanTargetTitle = "O MARAMANISHI",
            cleanTargetArtist = "ShivGanga Pictures",
            candidateTitle = "O Maramanishi",
            candidateArtistOrMeta = "S.P. Balasubrahmanyam, Srinivas",
            expectedDurationMs = 248_000L,
            candidateDurationSec = 370
        )
        assertNotNull(videoVsAlbumScore)

        // Official video titles embedding the artist name must not fail candidate precision
        val artistEmbeddedVideo = JioSaavnClient.scoreTrackMatch(
            rawTargetTitle = "Shape of You (Official Music Video)",
            cleanTargetTitle = "Shape of You",
            cleanTargetArtist = "Ed Sheeran",
            candidateTitle = "Ed Sheeran - Shape of You [Official Video]",
            candidateArtistOrMeta = "Ed Sheeran - Shape of You [Official Video]",
            expectedDurationMs = 263_000L,
            candidateDurationSec = 263
        )
        assertNotNull(artistEmbeddedVideo)

        // Odysee batch LBRY resolve RPC parsing extracts real title/channel/duration cleanly
        val odyseeResolveJson = """
            {
              "result": {
                "lbry://Shape-Of-You#abc123": {
                  "canonical_url": "lbry://@music#1/Shape-Of-You#a",
                  "value": {
                    "title": "Ed Sheeran - Shape of You (Official Video)",
                    "video": {"duration": 263}
                  },
                  "signing_channel": {
                    "value": {"title": "Ed Sheeran"}
                  }
                }
              }
            }
        """.trimIndent()
        val resolvedClaims = GitHubMediaClients.parseOdyseeResolvedClaims(
            rawJson = odyseeResolveJson,
            rawTargetTitle = "Shape of You",
            cleanTargetTitle = "Shape of You",
            cleanTargetArtist = "Ed Sheeran",
            expectedDurationMs = 263_000L
        )
        assertEquals(listOf("lbry://@music#1/Shape-Of-You#a"), resolvedClaims)
    }
}
