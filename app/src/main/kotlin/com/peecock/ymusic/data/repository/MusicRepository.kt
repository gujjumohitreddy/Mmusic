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
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.ResolvedVideoCandidate
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

class MusicRepository(
    private val dao: MusicLibraryDao,
    private val youtubeClient: YouTubeMusicClient,
    private val lyricsClient: LyricsClient,
    private val jioSaavnClient: JioSaavnClient = JioSaavnClient(),
    private val videoStreamClient: VideoStreamClient = VideoStreamClient()
) {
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
        return youtubeClient.search(trimmed, filter, regionCode)
    }

    suspend fun fetchTrackByVideoId(videoId: String): Track? =
        youtubeClient.fetchTrackMetadata(videoId)

    suspend fun fetchRelatedTracks(videoId: String): List<Track> =
        youtubeClient.fetchRelatedTracks(videoId)

    suspend fun resolveMediaStream(
        track: Track,
        quality: AudioQuality,
        preferFullVideo: Boolean = false,
        skipClients: Set<String> = emptySet(),
        maxVideoHeight: Int? = null
    ): Result<ResolvedMediaStream> = coroutineScope {
        val trySaavn = "JIOSAAVN" !in skipClients
        val ytDeferred = async {
            withTimeoutOrNull(4_500L) {
                youtubeClient.resolveMediaStream(track.id, quality, skipClients, maxVideoHeight).getOrNull()
            }
        }
        val saavnDeferred = if (trySaavn) {
            async {
                withTimeoutOrNull(5_000L) {
                    jioSaavnClient.resolveStream(
                        title = track.title,
                        artist = track.artist,
                        quality = quality,
                        includeVideoLookup = preferFullVideo
                    )
                }
            }
        } else {
            null
        }

        if (preferFullVideo) {
            // Give YouTube direct a short head start for exact 1:1 native video
            val fastYt = withTimeoutOrNull(2_200L) { ytDeferred.await() }
            if (fastYt != null && fastYt.hasFullVideo) {
                saavnDeferred?.cancel()
                return@coroutineScope Result.success(fastYt)
            }
            val saavnStream = saavnDeferred?.await()
            if (saavnStream != null) {
                val ytAlreadyDone = if (ytDeferred.isCompleted) ytDeferred.await() else fastYt
                if (ytAlreadyDone != null && ytAlreadyDone.hasFullVideo) {
                    return@coroutineScope Result.success(ytAlreadyDone)
                }
                ytDeferred.cancel()
                return@coroutineScope Result.success(saavnStream)
            }
            val finalYt = fastYt ?: ytDeferred.await()
            if (finalYt != null) {
                return@coroutineScope Result.success(finalYt)
            }
            // Full-length Dailymotion HLS video carries both HD video & full audio
            val dmFallback = videoStreamClient.resolveVideoCandidates(track.title, track.artist)
                .firstOrNull { it.isFullLength }
            return@coroutineScope if (dmFallback != null) {
                Result.success(
                    ResolvedMediaStream(
                        audioUrl = dmFallback.url,
                        hlsManifestUrl = if (dmFallback.isHls) dmFallback.url else null,
                        muxedVideoUrl = if (!dmFallback.isHls) dmFallback.url else null,
                        audioCodecLabel = "HD Video • Audio",
                        videoResolutionLabel = dmFallback.resolutionLabel,
                        userAgent = VideoStreamClient.CHROME_UA,
                        sourceClient = dmFallback.source
                    )
                )
            } else {
                Result.failure(IllegalStateException("No direct playable stream available"))
            }
        } else {
            // Audio-first: resolve instant full-length 320kbps AAC immediately (~400ms)
            val saavnStream = saavnDeferred?.await()
            if (saavnStream != null) {
                val ytAlreadyDone = if (ytDeferred.isCompleted) ytDeferred.await() else null
                if (ytAlreadyDone != null && ytAlreadyDone.hasFullVideo) {
                    return@coroutineScope Result.success(ytAlreadyDone)
                }
                ytDeferred.cancel()
                return@coroutineScope Result.success(saavnStream)
            }
            val ytStream = ytDeferred.await()
            if (ytStream != null) {
                return@coroutineScope Result.success(ytStream)
            }
            val dmFallback = videoStreamClient.resolveVideoCandidates(track.title, track.artist)
                .firstOrNull { it.isFullLength }
            return@coroutineScope if (dmFallback != null) {
                Result.success(
                    ResolvedMediaStream(
                        audioUrl = dmFallback.url,
                        hlsManifestUrl = if (dmFallback.isHls) dmFallback.url else null,
                        muxedVideoUrl = if (!dmFallback.isHls) dmFallback.url else null,
                        audioCodecLabel = "HD Video • Audio",
                        videoResolutionLabel = dmFallback.resolutionLabel,
                        userAgent = VideoStreamClient.CHROME_UA,
                        sourceClient = dmFallback.source
                    )
                )
            } else {
                Result.failure(IllegalStateException("No direct playable stream available"))
            }
        }
    }

    suspend fun resolveVideoCandidatesForTrack(
        track: Track,
        preferredVlink: String? = null
    ): List<ResolvedVideoCandidate> = videoStreamClient.resolveVideoCandidates(
        title = track.title,
        artist = track.artist,
        preferredVlink = preferredVlink
    )

    suspend fun findAlternateVideoIds(
        title: String,
        artist: String,
        excludeIds: Set<String>
    ): List<String> = youtubeClient.findAlternateVideoIds(title, artist, excludeIds)

    fun invalidateStreamCache(videoId: String) {
        youtubeClient.invalidateStream(videoId)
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
