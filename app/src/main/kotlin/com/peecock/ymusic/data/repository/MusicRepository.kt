package com.peecock.ymusic.data.repository

import com.peecock.ymusic.data.local.DownloadedMediaEntity
import com.peecock.ymusic.data.local.FavoriteSongEntity
import com.peecock.ymusic.data.local.HistorySongEntity
import com.peecock.ymusic.data.local.MusicLibraryDao
import com.peecock.ymusic.data.local.PlaylistEntity
import com.peecock.ymusic.data.local.PlaylistSongEntity
import com.peecock.ymusic.data.local.SearchHistoryEntity
import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ContentCountries
import com.peecock.ymusic.data.model.ContentCountry
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.LyricsResult
import com.peecock.ymusic.data.model.MusicSection
import com.peecock.ymusic.data.model.PlaylistSummary
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.remote.AlternativeSourcesClient
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.ResolvedVideoCandidate
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MusicRepository(
    private val dao: MusicLibraryDao,
    private val youtubeClient: YouTubeMusicClient,
    private val lyricsClient: LyricsClient,
    private val jioSaavnClient: JioSaavnClient = JioSaavnClient(),
    private val videoStreamClient: VideoStreamClient = VideoStreamClient(),
    private val alternativeSourcesClient: AlternativeSourcesClient = AlternativeSourcesClient()
) {
    private data class CachedResolvedStream(
        val stream: ResolvedMediaStream,
        val expiresAtMs: Long
    )

    private val resolvedStreamCache = ConcurrentHashMap<String, CachedResolvedStream>()
    private val inflightPrefetches = ConcurrentHashMap.newKeySet<String>()
    val favorites: Flow<List<Track>> = dao.observeFavorites().map { list -> list.map { it.toTrack() } }

    val history: Flow<List<Track>> = dao.observeHistory().map { list -> list.map { it.toTrack() } }

    val playlists: Flow<List<PlaylistSummary>> = dao.observePlaylists().map { list -> list.map { it.toSummary() } }

    val searchHistory: Flow<List<String>> = dao.observeSearchHistory()

    val downloads: Flow<List<DownloadedMedia>> = dao.observeDownloads().map { list ->
        list.map { it.toDomain() }
    }

    fun observePlaylistSongs(playlistId: String): Flow<List<Track>> =
        dao.observePlaylistSongs(playlistId).map { list -> list.map { it.toTrack() } }

    suspend fun loadHomeDiscovery(
        moodQuery: String?,
        preferVideo: Boolean = false,
        countries: List<ContentCountry> = ContentCountries.defaultSelection(),
        regionAwareMood: Boolean = true
    ): List<MusicSection> = youtubeClient.loadHomeDiscovery(
        moodQuery = moodQuery,
        preferVideo = preferVideo,
        countries = countries,
        regionAwareMood = regionAwareMood
    )

    suspend fun searchTracks(
        query: String,
        filter: SearchFilter,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<Track> {
        val trimmed = query.trim().take(200)
        if (trimmed.isNotEmpty()) {
            dao.upsertSearchQuery(SearchHistoryEntity(query = trimmed, searchedAt = System.currentTimeMillis()))
        }
        return youtubeClient.search(
            query = trimmed,
            filter = filter,
            regionCode = regionCode,
            strictRelevance = true
        )
    }

    suspend fun fetchTrackByVideoId(videoId: String): Track? =
        youtubeClient.fetchTrackMetadata(videoId)

    suspend fun fetchRelatedTracks(videoId: String): List<Track> =
        youtubeClient.fetchRelatedTracks(videoId)

    suspend fun prefetchMediaStream(
        track: Track,
        quality: AudioQuality,
        preferFullVideo: Boolean
    ) {
        val cacheKey = "${track.id}_${preferFullVideo}_${quality.name}_0"
        val existing = resolvedStreamCache[cacheKey]
        if (existing != null && System.currentTimeMillis() < existing.expiresAtMs) return
        if (!inflightPrefetches.add(cacheKey)) return
        try {
            resolveMediaStream(
                track = track,
                quality = quality,
                preferFullVideo = preferFullVideo
            )
        } finally {
            inflightPrefetches.remove(cacheKey)
        }
    }

    suspend fun resolveMediaStream(
        track: Track,
        quality: AudioQuality,
        preferFullVideo: Boolean = false,
        skipClients: Set<String> = emptySet(),
        maxVideoHeight: Int? = null
    ): Result<ResolvedMediaStream> = coroutineScope {
        val cacheKey = "${track.id}_${preferFullVideo}_${quality.name}_${maxVideoHeight ?: 0}"
        if (skipClients.isEmpty()) {
            val cached = resolvedStreamCache[cacheKey]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
                if (!preferFullVideo || cached.stream.hasFullVideo) {
                    return@coroutineScope Result.success(cached.stream)
                }
            }
        }

        // VIDEO MODE: Race ALL verified single-source synchronized full-video sources in parallel:
        //   1) Verified YouTube Direct (8 InnerTube profiles + 6 Invidious + 6 Piped) for exact track.id
        //   2) Verified Dailymotion Full-Length HD HLS/MP4
        //   3) Verified PeerTube Federation HD HLS/MP4 (SepiaSearch)
        //   4) Verified Vimeo Official HD HLS/MP4
        if (preferFullVideo) {
            val winner = withTimeoutOrNull(4_500L) {
                coroutineScope {
                    val tryDailymotion = "DAILYMOTION" !in skipClients
                    val tryPeerTube = "PEERTUBE" !in skipClients
                    val tryVimeo = "VIMEO" !in skipClients
                    val totalSources = 1 +
                        (if (tryDailymotion) 1 else 0) +
                        (if (tryPeerTube) 1 else 0) +
                        (if (tryVimeo) 1 else 0)
                    val results = Channel<Pair<Int, ResolvedMediaStream?>>(Channel.UNLIMITED)

                    launch {
                        val yt = withTimeoutOrNull(4_100L) {
                            youtubeClient.resolveMediaStream(
                                videoId = track.id,
                                quality = quality,
                                skipClients = skipClients,
                                maxVideoHeight = maxVideoHeight,
                                preferFullVideo = true
                            ).getOrNull()?.takeIf { it.hasFullVideo }
                        }
                        results.trySend(1 to yt)
                    }

                    if (tryDailymotion) {
                        launch {
                            val dm = withTimeoutOrNull(3_900L) {
                                videoStreamClient.resolveFullLengthVideoStream(
                                    title = track.title,
                                    artist = track.artist,
                                    expectedDurationMs = track.durationMs
                                )
                            }
                            results.trySend(2 to dm)
                        }
                    }

                    if (tryPeerTube) {
                        launch {
                            val pt = withTimeoutOrNull(3_900L) {
                                alternativeSourcesClient.resolvePeerTubeStream(
                                    title = track.title,
                                    artist = track.artist,
                                    expectedDurationMs = track.durationMs,
                                    preferFullVideo = true
                                )
                            }
                            results.trySend(3 to pt)
                        }
                    }

                    if (tryVimeo) {
                        launch {
                            val vimeo = withTimeoutOrNull(3_900L) {
                                videoStreamClient.resolveVimeoVideoStream(
                                    title = track.title,
                                    artist = track.artist,
                                    expectedDurationMs = track.durationMs
                                )
                            }
                            results.trySend(4 to vimeo)
                        }
                    }

                    var bestFallback: Pair<Int, ResolvedMediaStream>? = null
                    var fallbackDeadlineMs = 0L
                    var received = 0

                    while (received < totalSources) {
                        val waitMs = if (bestFallback != null) {
                            (fallbackDeadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                        } else {
                            4_200L
                        }
                        val entry = withTimeoutOrNull(waitMs) { results.receive() }
                        if (entry == null) break
                        received++
                        val (priority, stream) = entry
                        if (stream != null) {
                            if (priority == 1) {
                                coroutineContext.cancelChildren()
                                return@coroutineScope stream
                            }
                            if (bestFallback == null || priority < bestFallback.first) {
                                bestFallback = priority to stream
                                // Give YouTube exact track.id a brief 450ms head start, else start HD immediately
                                fallbackDeadlineMs = System.currentTimeMillis() + 450L
                            }
                        }
                    }

                    coroutineContext.cancelChildren()
                    bestFallback?.second
                }
            }

            return@coroutineScope if (winner != null) {
                resolvedStreamCache[cacheKey] = CachedResolvedStream(
                    stream = winner,
                    expiresAtMs = System.currentTimeMillis() + 20L * 60L * 1000L
                )
                Result.success(winner)
            } else {
                Result.failure(IllegalStateException("Direct full video stream unavailable"))
            }
        }

        // AUDIO MODE: Race ALL 7 independent HTTP-verified full-length sources in parallel:
        //   1) Verified YouTube Direct (8 InnerTube profiles + 6 Invidious + 6 Piped)
        //   2) Verified JioSaavn (320/160/96 kbps AAC)
        //   3) Verified Audius (320 kbps MP3, multi-node)
        //   4) Verified SoundCloud (Progressive MP3 / HLS)
        //   5) Verified Dailymotion Full-Length HLS
        //   6) Verified PeerTube Full-Length HLS/MP4
        //   7) Verified Internet Archive Audio (MP3 / FLAC / M4A)
        val winner = withTimeoutOrNull(4_500L) {
            coroutineScope {
                val trySaavn = "JIOSAAVN" !in skipClients
                val tryAudius = "AUDIUS" !in skipClients
                val trySoundCloud = "SOUNDCLOUD" !in skipClients
                val tryDailymotion = "DAILYMOTION" !in skipClients
                val tryPeerTube = "PEERTUBE" !in skipClients
                val tryArchive = "ARCHIVE_ORG" !in skipClients
                val totalSources = 1 +
                    (if (trySaavn) 1 else 0) +
                    (if (tryAudius) 1 else 0) +
                    (if (trySoundCloud) 1 else 0) +
                    (if (tryDailymotion) 1 else 0) +
                    (if (tryPeerTube) 1 else 0) +
                    (if (tryArchive) 1 else 0)

                val results = Channel<Pair<Int, ResolvedMediaStream?>>(Channel.UNLIMITED)

                launch {
                    val yt = withTimeoutOrNull(4_000L) {
                        youtubeClient.resolveMediaStream(
                            videoId = track.id,
                            quality = quality,
                            skipClients = skipClients,
                            maxVideoHeight = maxVideoHeight,
                            preferFullVideo = false
                        ).getOrNull()
                    }
                    results.trySend(1 to yt)
                }

                if (trySaavn) {
                    launch {
                        val saavn = withTimeoutOrNull(3_600L) {
                            jioSaavnClient.resolveStream(
                                title = track.title,
                                artist = track.artist,
                                quality = quality,
                                includeVideoLookup = false,
                                expectedDurationMs = track.durationMs
                            )
                        }
                        results.trySend(2 to saavn)
                    }
                }

                if (tryAudius) {
                    launch {
                        val audius = withTimeoutOrNull(3_400L) {
                            alternativeSourcesClient.resolveAudiusAudio(
                                title = track.title,
                                artist = track.artist,
                                expectedDurationMs = track.durationMs
                            )
                        }
                        results.trySend(3 to audius)
                    }
                }

                if (trySoundCloud) {
                    launch {
                        val sc = withTimeoutOrNull(3_800L) {
                            alternativeSourcesClient.resolveSoundCloudAudio(
                                title = track.title,
                                artist = track.artist,
                                expectedDurationMs = track.durationMs
                            )
                        }
                        results.trySend(4 to sc)
                    }
                }

                if (tryDailymotion) {
                    launch {
                        val dm = withTimeoutOrNull(3_800L) {
                            videoStreamClient.resolveFullLengthVideoStream(
                                title = track.title,
                                artist = track.artist,
                                expectedDurationMs = track.durationMs
                            )
                        }
                        results.trySend(5 to dm)
                    }
                }

                if (tryPeerTube) {
                    launch {
                        val pt = withTimeoutOrNull(3_800L) {
                            alternativeSourcesClient.resolvePeerTubeStream(
                                title = track.title,
                                artist = track.artist,
                                expectedDurationMs = track.durationMs,
                                preferFullVideo = false
                            )
                        }
                        results.trySend(6 to pt)
                    }
                }

                if (tryArchive) {
                    launch {
                        val arch = withTimeoutOrNull(3_600L) {
                            alternativeSourcesClient.resolveArchiveOrgAudio(
                                title = track.title,
                                artist = track.artist,
                                expectedDurationMs = track.durationMs
                            )
                        }
                        results.trySend(7 to arch)
                    }
                }

                var bestFallback: Pair<Int, ResolvedMediaStream>? = null
                var fallbackDeadlineMs = 0L
                var received = 0

                while (received < totalSources) {
                    val waitMs = if (bestFallback != null) {
                        (fallbackDeadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                    } else {
                        4_100L
                    }
                    val entry = withTimeoutOrNull(waitMs) { results.receive() }
                    if (entry == null) break
                    received++
                    val (priority, stream) = entry
                    if (stream != null) {
                        // Priority 1 (Verified YouTube Direct) or Priority 2 (Verified JioSaavn 320kbps):
                        // Start playing IMMEDIATELY with zero waiting!
                        if (priority <= 2) {
                            coroutineContext.cancelChildren()
                            return@coroutineScope stream
                        }
                        if (bestFallback == null || priority < bestFallback.first) {
                            bestFallback = priority to stream
                            fallbackDeadlineMs = System.currentTimeMillis() + 500L
                        }
                    }
                }

                coroutineContext.cancelChildren()
                bestFallback?.second
            }
        }

        if (winner != null) {
            resolvedStreamCache[cacheKey] = CachedResolvedStream(
                stream = winner,
                expiresAtMs = System.currentTimeMillis() + 20L * 60L * 1000L
            )
            Result.success(winner)
        } else {
            Result.failure(IllegalStateException("No direct playable stream available"))
        }
    }

    suspend fun resolveVideoCandidatesForTrack(
        track: Track,
        preferredVlink: String? = null
    ): List<ResolvedVideoCandidate> = videoStreamClient.resolveVideoCandidates(
        title = track.title,
        artist = track.artist,
        preferredVlink = preferredVlink,
        expectedDurationMs = track.durationMs
    )

    suspend fun findAlternateVideoIds(
        title: String,
        artist: String,
        excludeIds: Set<String>
    ): List<String> = youtubeClient.findAlternateVideoIds(title, artist, excludeIds)

    fun invalidateStreamCache(videoId: String) {
        youtubeClient.invalidateStream(videoId)
        resolvedStreamCache.keys.removeAll { it.startsWith("${videoId}_") }
    }

    suspend fun fetchLyrics(track: Track): LyricsResult =
        lyricsClient.fetchLyrics(track.title, track.artist, track.durationMs)

    suspend fun toggleFavorite(track: Track): Boolean {
        return if (dao.isFavorite(track.id)) {
            dao.deleteFavorite(track.id)
            false
        } else {
            dao.upsertFavorite(
                FavoriteSongEntity(
                    id = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    durationText = track.durationText,
                    durationMs = track.durationMs,
                    thumbnailUrl = track.thumbnailUrl,
                    isVideo = track.isVideo,
                    addedAt = System.currentTimeMillis()
                )
            )
            true
        }
    }

    suspend fun recordPlayback(track: Track) {
        val prevCount = dao.getPlayCount(track.id) ?: 0
        dao.upsertHistory(
            HistorySongEntity(
                id = track.id,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationText = track.durationText,
                durationMs = track.durationMs,
                thumbnailUrl = track.thumbnailUrl,
                isVideo = track.isVideo,
                playCount = prevCount + 1,
                playedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun clearHistory() {
        dao.clearHistory()
    }

    suspend fun createPlaylist(name: String, initialTrack: Track? = null): String {
        val cleanName = name.trim().take(100)
        val id = "pl_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        dao.insertPlaylist(
            PlaylistEntity(
                id = id,
                name = cleanName,
                coverUrl = initialTrack?.thumbnailUrl,
                createdAt = System.currentTimeMillis()
            )
        )
        if (initialTrack != null) {
            addSongToPlaylist(id, initialTrack)
        }
        return id
    }

    suspend fun renamePlaylist(playlistId: String, name: String) {
        val cleanName = name.trim().take(100)
        if (cleanName.isNotEmpty()) {
            dao.renamePlaylist(playlistId, cleanName)
        }
    }

    suspend fun deletePlaylist(playlistId: String) {
        dao.deletePlaylist(playlistId)
    }

    suspend fun addSongToPlaylist(playlistId: String, track: Track) {
        dao.upsertPlaylistSong(
            PlaylistSongEntity(
                playlistId = playlistId,
                songId = track.id,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationText = track.durationText,
                durationMs = track.durationMs,
                thumbnailUrl = track.thumbnailUrl,
                isVideo = track.isVideo,
                addedAt = System.currentTimeMillis()
            )
        )
        dao.updatePlaylistCover(playlistId, track.thumbnailUrl)
    }

    suspend fun removeSongFromPlaylist(playlistId: String, songId: String) {
        dao.deletePlaylistSong(playlistId, songId)
    }

    suspend fun deleteSearchQuery(query: String) {
        dao.deleteSearchQuery(query)
    }

    suspend fun clearSearchHistory() {
        dao.clearSearchHistory()
    }

    suspend fun saveDownload(item: DownloadedMedia) {
        dao.upsertDownload(
            DownloadedMediaEntity(
                id = item.id,
                trackId = item.trackId,
                title = item.title,
                artist = item.artist,
                album = item.album,
                durationText = item.durationText,
                durationMs = item.durationMs,
                thumbnailUrl = item.thumbnailUrl,
                mediaType = item.mediaType.name,
                formatLabel = item.formatLabel,
                fileExtension = item.fileExtension,
                filePath = item.filePath,
                fileSizeBytes = item.fileSizeBytes,
                downloadedAt = item.downloadedAt
            )
        )
    }

    suspend fun deleteDownload(id: String) {
        dao.deleteDownload(id)
    }

    suspend fun findLocalDownloadForTrack(trackId: String, preferVideo: Boolean): DownloadedMedia? {
        val entries = dao.getDownloadsForTrack(trackId)
            .map { it.toDomain() }
            .filter { File(it.filePath).exists() && File(it.filePath).length() > 0L }
        if (entries.isEmpty()) return null
        return if (preferVideo) {
            entries.firstOrNull { it.mediaType == DownloadMediaType.VIDEO } ?: entries.first()
        } else {
            entries.firstOrNull { it.mediaType == DownloadMediaType.AUDIO } ?: entries.first()
        }
    }
}
