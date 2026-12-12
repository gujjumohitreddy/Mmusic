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
import com.peecock.ymusic.data.model.ProviderIds
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.remote.AlternativeSourcesClient
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import kotlinx.coroutines.async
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
    private val alternativeSourcesClient: AlternativeSourcesClient = AlternativeSourcesClient(),
    private val newPipeClient: NewPipeStreamClient = NewPipeStreamClient(),
    private val mornyeProvidersClient: MornyeProvidersClient = MornyeProvidersClient(),
    private val enabledProvidersProvider: () -> Set<String> = { ProviderIds.defaultEnabledIds }
) {
    private data class CachedResolvedStream(
        val stream: ResolvedMediaStream,
        val expiresAtMs: Long
    )

    private data class CachedHomeSections(
        val sections: List<MusicSection>,
        val expiresAtMs: Long
    )

    private val resolvedStreamCache = ConcurrentHashMap<String, CachedResolvedStream>()
    private val homeDiscoveryCache = ConcurrentHashMap<String, CachedHomeSections>()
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
        regionAwareMood: Boolean = true,
        forceRefresh: Boolean = false
    ): List<MusicSection> {
        val activeCountries = countries.ifEmpty { ContentCountries.defaultSelection() }
        val cacheKey = "${moodQuery.orEmpty()}_${preferVideo}_${regionAwareMood}_${activeCountries.joinToString(",") { it.code }}"
        if (!forceRefresh) {
            val cached = homeDiscoveryCache[cacheKey]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs && cached.sections.isNotEmpty()) {
                return cached.sections
            }
        }

        val ytSections = runCatching {
            youtubeClient.loadHomeDiscovery(
                moodQuery = moodQuery,
                preferVideo = preferVideo,
                countries = activeCountries,
                regionAwareMood = regionAwareMood
            )
        }.getOrDefault(emptyList())

        // If InnerTube returned empty or very few tracks, supplement using native NewPipeExtractor search
        val totalTracks = ytSections.sumOf { it.tracks.size }
        val finalSections = if (ytSections.isNotEmpty() && totalTracks >= 14) {
            ytSections
        } else {
            val fallbackSections = buildNewPipeHomeFallback(
                moodQuery = moodQuery,
                preferVideo = preferVideo,
                countries = activeCountries,
                regionAwareMood = regionAwareMood
            )
            if (ytSections.isEmpty()) {
                fallbackSections
            } else {
                val existingTitles = ytSections.map { it.title.lowercase() }.toSet()
                ytSections + fallbackSections.filterNot { it.title.lowercase() in existingTitles }
            }
        }

        if (finalSections.isNotEmpty()) {
            homeDiscoveryCache[cacheKey] = CachedHomeSections(
                sections = finalSections,
                expiresAtMs = System.currentTimeMillis() + 10L * 60L * 1000L
            )
        }
        return finalSections
    }

    private suspend fun buildNewPipeHomeFallback(
        moodQuery: String?,
        preferVideo: Boolean,
        countries: List<ContentCountry>,
        regionAwareMood: Boolean
    ): List<MusicSection> = coroutineScope {
        val primary = countries.first()
        if (!moodQuery.isNullOrBlank()) {
            val q = when {
                preferVideo -> primary.videoQuery
                regionAwareMood -> "${primary.name} $moodQuery"
                else -> moodQuery
            }
            val songsJob = async {
                newPipeClient.searchYouTube(
                    query = q,
                    filter = if (preferVideo) SearchFilter.VIDEOS else SearchFilter.SONGS,
                    maxResults = 20
                )
            }
            val videosJob = async {
                newPipeClient.searchYouTube(
                    query = "$q official music video",
                    filter = SearchFilter.VIDEOS,
                    maxResults = 16
                )
            }
            val songs = songsJob.await()
            val videos = videosJob.await().filterNot { v -> songs.any { it.id == v.id } }
            buildList {
                if (songs.isNotEmpty()) {
                    add(
                        MusicSection(
                            title = if (preferVideo) "${primary.name} Music Videos" else "Top Picks",
                            subtitle = primary.subtitle,
                            tracks = songs.take(18)
                        )
                    )
                }
                if (videos.isNotEmpty()) {
                    add(
                        MusicSection(
                            title = "Official Music Videos",
                            subtitle = "Full-length HD videos & audio",
                            tracks = videos.take(16)
                        )
                    )
                }
            }
        } else {
            val queries = listOf(
                Triple("Trending in ${primary.name}", primary.subtitle, primary.musicQuery to SearchFilter.SONGS),
                Triple("${primary.name} Music Videos", "Watch & listen in HD", primary.videoQuery to SearchFilter.VIDEOS),
                Triple("Top Melodies & Film Hits", "Popular vocal & soundtrack hits", "${primary.name} top romantic melodic hit songs" to SearchFilter.SONGS),
                Triple("Global Chartbusters", "International hits & viral tracks", "Global top pop trending hit songs" to SearchFilter.SONGS)
            )
            queries.map { (title, subtitle, pair) ->
                async {
                    val tracks = newPipeClient.searchYouTube(pair.first, pair.second, maxResults = 18)
                    if (tracks.isNotEmpty()) {
                        MusicSection(title = title, subtitle = subtitle, tracks = tracks)
                    } else null
                }
            }.mapNotNull { it.await() }
        }
    }

    suspend fun fetchSearchSuggestions(
        query: String,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<String> = youtubeClient.fetchSearchSuggestions(query, regionCode)

    suspend fun searchTracks(
        query: String,
        filter: SearchFilter,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<Track> = coroutineScope {
        val trimmed = query.trim().take(200)
        if (trimmed.isEmpty()) return@coroutineScope emptyList()
        dao.upsertSearchQuery(SearchHistoryEntity(query = trimmed, searchedAt = System.currentTimeMillis()))

        // Direct YouTube URL fast-path
        val directId = YouTubeMusicClient.extractYouTubeVideoId(trimmed)
        if (directId != null) {
            val meta = youtubeClient.fetchTrackMetadata(directId)
            if (meta != null) return@coroutineScope listOf(meta)
        }

        // Bounded 2-way parallel search: YouTube Music/Web InnerTube + native NewPipeExtractor YouTube Search
        val ytDeferred = async {
            runCatching {
                withTimeoutOrNull(5_500L) {
                    youtubeClient.search(
                        query = trimmed,
                        filter = filter,
                        regionCode = regionCode,
                        strictRelevance = true
                    )
                }
            }.getOrNull().orEmpty()
        }
        val npDeferred = async {
            runCatching {
                withTimeoutOrNull(5_500L) {
                    newPipeClient.searchYouTube(
                        query = trimmed,
                        filter = filter,
                        maxResults = 25
                    )
                }
            }.getOrNull().orEmpty()
        }

        val ytTracks = ytDeferred.await()
        val npTracks = npDeferred.await()
        val combined = (npTracks + ytTracks)
            .map { if (filter == SearchFilter.VIDEOS) it.copy(isVideo = true) else it }
            .distinctBy { it.id }

        if (combined.isEmpty()) {
            emptyList()
        } else {
            YouTubeMusicClient.rankAndFilterSearchResults(trimmed, combined, filter).take(30)
        }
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

    /**
     * Clean, bounded tiered stream resolver modeled after Mornye's modular provider architecture.
     * Runs at most 2–3 concurrent probes per tier so sockets never saturate, canceling losing
     * requests immediately once a verified stream wins.
     */
    suspend fun resolveMediaStream(
        track: Track,
        quality: AudioQuality,
        preferFullVideo: Boolean = false,
        skipClients: Set<String> = emptySet(),
        maxVideoHeight: Int? = null
    ): Result<ResolvedMediaStream> {
        val cacheKey = "${track.id}_${preferFullVideo}_${quality.name}_${maxVideoHeight ?: 0}"
        if (skipClients.isEmpty()) {
            val cached = resolvedStreamCache[cacheKey]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
                if (!preferFullVideo || cached.stream.hasFullVideo) {
                    return Result.success(cached.stream)
                }
            }
        }

        val enabled = enabledProvidersProvider().ifEmpty { ProviderIds.defaultEnabledIds }
        fun isAllowed(providerId: String, vararg clientKeys: String): Boolean {
            if (providerId !in enabled) return false
            return clientKeys.none { it in skipClients }
        }

        val winner: ResolvedMediaStream? = if (preferFullVideo) {
            resolveVideoTiered(track, quality, maxVideoHeight, skipClients, ::isAllowed)
        } else {
            resolveAudioTiered(track, quality, maxVideoHeight, skipClients, ::isAllowed)
        }

        return if (winner != null) {
            resolvedStreamCache[cacheKey] = CachedResolvedStream(
                stream = winner,
                expiresAtMs = System.currentTimeMillis() + 20L * 60L * 1000L
            )
            Result.success(winner)
        } else {
            Result.failure(IllegalStateException("No playable stream found across active providers"))
        }
    }

    private suspend fun resolveVideoTiered(
        track: Track,
        quality: AudioQuality,
        maxVideoHeight: Int?,
        skipClients: Set<String>,
        isAllowed: (String, Array<out String>) -> Boolean
    ): ResolvedMediaStream? {
        // Video Tier 1: Exact Track ID synchronized HD video (max 2 concurrent)
        val tier1 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.NEWPIPE_YT, arrayOf("NEWPIPE_YT"))) {
            tier1 += 1 to {
                newPipeClient.resolveYouTubeStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.YOUTUBE_INNERTUBE, arrayOf("YOUTUBE_INNERTUBE"))) {
            tier1 += 1 to {
                youtubeClient.resolveMediaStream(
                    videoId = track.id,
                    quality = quality,
                    skipClients = skipClients,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                ).getOrNull()?.takeIf { it.hasFullVideo }
            }
        }
        raceTier(tier1, timeoutMs = 5_800L)?.let { return it }

        // Video Tier 2: Full-length open HD video engines (max 3 concurrent)
        val tier2 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.DAILYMOTION, arrayOf("DAILYMOTION"))) {
            tier2 += 1 to {
                videoStreamClient.resolveFullLengthVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.PEERTUBE, arrayOf("PEERTUBE"))) {
            tier2 += 2 to {
                alternativeSourcesClient.resolvePeerTubeStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.VIMEO, arrayOf("VIMEO"))) {
            tier2 += 2 to {
                videoStreamClient.resolveVimeoVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )?.takeIf { it.hasFullVideo }
            }
        }
        return raceTier(tier2, timeoutMs = 4_800L)
    }

    private suspend fun resolveAudioTiered(
        track: Track,
        quality: AudioQuality,
        maxVideoHeight: Int?,
        skipClients: Set<String>,
        isAllowed: (String, Array<out String>) -> Boolean
    ): ResolvedMediaStream? {
        // Audio Tier 1: Fastest, highest-reliability primary sources (max 3 concurrent)
        val tier1 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.NEWPIPE_YT, arrayOf("NEWPIPE_YT"))) {
            tier1 += 1 to {
                newPipeClient.resolveYouTubeStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.JIOSAAVN, arrayOf("JIOSAAVN"))) {
            tier1 += 1 to {
                jioSaavnClient.resolveStream(
                    title = track.title,
                    artist = track.artist,
                    quality = quality,
                    includeVideoLookup = false,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        if (isAllowed(ProviderIds.MORNYE_HIFI, arrayOf("MORNYE_HIFI", "MORNYE_QOBUZ"))) {
            tier1 += 1 to {
                mornyeProvidersClient.resolveHiFiAudio(
                    title = track.title,
                    artist = track.artist,
                    quality = quality,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        raceTier(tier1, timeoutMs = 4_800L)?.let { return it }

        // Audio Tier 2: InnerTube/Mirrors + SoundCloud Native (max 2 concurrent)
        val tier2 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.YOUTUBE_INNERTUBE, arrayOf("YOUTUBE_INNERTUBE"))) {
            tier2 += 1 to {
                youtubeClient.resolveMediaStream(
                    videoId = track.id,
                    quality = quality,
                    skipClients = skipClients,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                ).getOrNull()
            }
        }
        if (isAllowed(ProviderIds.NEWPIPE_SC, arrayOf("NEWPIPE_SC", "SOUNDCLOUD"))) {
            tier2 += 2 to {
                newPipeClient.resolveSoundCloudAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                ) ?: alternativeSourcesClient.resolveSoundCloudAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        raceTier(tier2, timeoutMs = 4_500L)?.let { return it }

        // Audio Tier 3: Open decentralized fallbacks (max 3 concurrent)
        val tier3 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.AUDIUS, arrayOf("AUDIUS"))) {
            tier3 += 1 to {
                alternativeSourcesClient.resolveAudiusAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        if (isAllowed(ProviderIds.NEWPIPE_BC, arrayOf("NEWPIPE_BC"))) {
            tier3 += 1 to {
                newPipeClient.resolveBandcampAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        if (isAllowed(ProviderIds.DAILYMOTION, arrayOf("DAILYMOTION"))) {
            tier3 += 2 to {
                videoStreamClient.resolveFullLengthVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        raceTier(tier3, timeoutMs = 4_000L)?.let { return it }

        // Final archive/federation fallback
        val tier4 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.PEERTUBE, arrayOf("PEERTUBE"))) {
            tier4 += 1 to {
                alternativeSourcesClient.resolvePeerTubeStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.ARCHIVE_ORG, arrayOf("ARCHIVE_ORG"))) {
            tier4 += 1 to {
                alternativeSourcesClient.resolveArchiveOrgAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        return raceTier(tier4, timeoutMs = 3_800L)
    }

    private suspend fun raceTier(
        tasks: List<Pair<Int, suspend () -> ResolvedMediaStream?>>,
        timeoutMs: Long
    ): ResolvedMediaStream? {
        if (tasks.isEmpty()) return null
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val results = Channel<Pair<Int, ResolvedMediaStream?>>(Channel.UNLIMITED)
                tasks.forEach { (priority, block) ->
                    launch {
                        val stream = runCatching { block() }.getOrNull()
                        results.trySend(priority to stream)
                    }
                }

                var bestSecondary: Pair<Int, ResolvedMediaStream>? = null
                var secondaryDeadlineMs = 0L
                var received = 0

                while (received < tasks.size) {
                    val waitMs = if (bestSecondary != null) {
                        (secondaryDeadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                    } else {
                        timeoutMs
                    }
                    val entry = withTimeoutOrNull(waitMs) { results.receive() } ?: break
                    received++
                    val (priority, stream) = entry
                    if (stream != null) {
                        if (priority <= 1) {
                            coroutineContext.cancelChildren()
                            return@coroutineScope stream
                        }
                        if (bestSecondary == null || priority < bestSecondary.first) {
                            bestSecondary = priority to stream
                            secondaryDeadlineMs = System.currentTimeMillis() + 600L
                        }
                    }
                }
                coroutineContext.cancelChildren()
                bestSecondary?.second
            }
        }
    }

    suspend fun resolveVideoCandidatesForTrack(
        track: Track,
        preferredVlink: String? = null
    ) = videoStreamClient.resolveVideoCandidates(
        title = track.title,
        artist = track.artist,
        preferredVlink = preferredVlink,
        expectedDurationMs = track.durationMs
    )

    fun invalidateStreamCache(videoId: String) {
        youtubeClient.invalidateStream(videoId)
        resolvedStreamCache.keys.removeAll { it.startsWith("${videoId}_") }
    }

    fun clearAllStreamCaches() {
        resolvedStreamCache.clear()
    }

    suspend fun fetchLyrics(track: Track): LyricsResult {
        if (ProviderIds.LRCLIB !in enabledProvidersProvider()) {
            return LyricsResult()
        }
        return lyricsClient.fetchLyrics(track.title, track.artist, track.durationMs)
    }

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
