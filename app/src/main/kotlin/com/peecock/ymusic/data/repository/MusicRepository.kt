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
import com.peecock.ymusic.data.remote.GitHubMediaClients
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.OpenYouTubeClients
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
    private val openYouTubeClients: OpenYouTubeClients = OpenYouTubeClients(),
    private val gitHubMediaClients: GitHubMediaClients = GitHubMediaClients(),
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
        var combined = (npTracks + ytTracks)
            .map { if (filter == SearchFilter.VIDEOS) it.copy(isVideo = true) else it }
            .distinctBy { it.id }

        // If primary engines returned sparse results (< 5), supplement via LibreTube/Piped search
        if (combined.size < 5) {
            val pipedTracks = runCatching {
                withTimeoutOrNull(3_800L) {
                    openYouTubeClients.searchViaLibreTubePiped(trimmed, filter, maxResults = 20)
                }
            }.getOrNull().orEmpty()
            if (pipedTracks.isNotEmpty()) {
                combined = (combined + pipedTracks).distinctBy { it.id }
            }
        }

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

    /**
     * Fetches related songs for a seed track (e.g., top search result) using YouTube Music Radio,
     * with a clean artist/style fallback via NewPipeExtractor if radio returns sparse results.
     */
    suspend fun fetchRelatedTracksForSearch(
        seedTrack: Track,
        excludeIds: Set<String>
    ): List<Track> {
        val radioTracks = runCatching {
            withTimeoutOrNull(3_800L) { youtubeClient.fetchRelatedTracks(seedTrack.id) }
        }.getOrNull().orEmpty()
            .filter { it.id !in excludeIds && it.id != seedTrack.id }
            .distinctBy { it.id }

        if (radioTracks.size >= 6) {
            return radioTracks.take(14)
        }

        val cleanArtist = JioSaavnClient.cleanArtistName(seedTrack.artist)
        val fallbackQuery = if (cleanArtist.isNotBlank() && !JioSaavnClient.isGenericLabel(cleanArtist)) {
            "$cleanArtist hit songs"
        } else {
            "${JioSaavnClient.cleanTrackTitle(seedTrack.title)} similar songs"
        }

        val supplemented = runCatching {
            withTimeoutOrNull(3_500L) {
                newPipeClient.searchYouTube(fallbackQuery, SearchFilter.SONGS, maxResults = 16)
            }
        }.getOrNull().orEmpty()
            .filter { it.id !in excludeIds && it.id != seedTrack.id }

        return (radioTracks + supplemented).distinctBy { it.id }.take(14)
    }

    /**
     * Strictly resolves the EXACT song for offline downloads.
     * Phase 1 ALWAYS targets exact `track.id` YouTube sources (NewPipe YouTube + InnerTube/Mirrors)
     * so the downloaded file is 100% guaranteed to be the exact song tapped by the user.
     * Only if all exact-ID engines fail does it fall back to strictly verified external matches.
     */
    suspend fun resolveExactDownloadStream(
        track: Track,
        quality: AudioQuality,
        preferFullVideo: Boolean,
        maxVideoHeight: Int? = null
    ): Result<ResolvedMediaStream> {
        // Check if we already have an exact-ID cached stream
        val cacheKey = "${track.id}_${preferFullVideo}_${quality.name}_${maxVideoHeight ?: 0}"
        val cached = resolvedStreamCache[cacheKey]
        if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
            val isExactIdSource = cached.stream.sourceClient in EXACT_ID_SOURCES
            if (isExactIdSource && (!preferFullVideo || cached.stream.hasFullVideo)) {
                return Result.success(cached.stream)
            }
        }

        // Phase 1: Exact videoId sources ONLY (100% guaranteed exact song!)
        // Wave 1A: NewPipe + LibreTube (Piped) + Cobalt + InnerTube
        val exactTasksWave1 = listOf<Pair<Int, suspend () -> ResolvedMediaStream?>>(
            1 to {
                newPipeClient.resolveYouTubeStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = preferFullVideo
                )?.takeIf { !preferFullVideo || it.hasFullVideo }
            },
            1 to {
                openYouTubeClients.resolveViaLibreTubePiped(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = preferFullVideo
                )?.takeIf { !preferFullVideo || it.hasFullVideo }
            },
            1 to {
                gitHubMediaClients.resolveViaCobalt(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = preferFullVideo
                )?.takeIf { !preferFullVideo || it.hasFullVideo }
            },
            1 to {
                youtubeClient.resolveMediaStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = preferFullVideo
                ).getOrNull()?.takeIf { !preferFullVideo || it.hasFullVideo }
            }
        )
        raceTier(exactTasksWave1, timeoutMs = 5_500L)?.let { exactStream ->
            resolvedStreamCache[cacheKey] = CachedResolvedStream(
                stream = exactStream,
                expiresAtMs = System.currentTimeMillis() + 20L * 60L * 1000L
            )
            return Result.success(exactStream)
        }

        // Wave 1B: Invidious proxy + Hyperpipe exact-ID fallback
        val exactTasksWave2 = buildList<Pair<Int, suspend () -> ResolvedMediaStream?>> {
            add(1 to {
                openYouTubeClients.resolveViaInvidiousClient(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = preferFullVideo
                )?.takeIf { !preferFullVideo || it.hasFullVideo }
            })
            if (!preferFullVideo) {
                add(1 to {
                    gitHubMediaClients.resolveViaHyperpipeAudio(
                        videoId = track.id,
                        quality = quality
                    )
                })
            }
        }
        raceTier(exactTasksWave2, timeoutMs = 4_500L)?.let { exactStream ->
            resolvedStreamCache[cacheKey] = CachedResolvedStream(
                stream = exactStream,
                expiresAtMs = System.currentTimeMillis() + 20L * 60L * 1000L
            )
            return Result.success(exactStream)
        }

        // Phase 2: Only if exact-ID extraction failed on this network, try strictly-verified external matches
        if (preferFullVideo) {
            val fallbackVideo = listOf<Pair<Int, suspend () -> ResolvedMediaStream?>>(
                1 to {
                    videoStreamClient.resolveFullLengthVideoStream(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs
                    )?.takeIf { it.hasFullVideo }
                },
                2 to {
                    alternativeSourcesClient.resolvePeerTubeStream(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs,
                        preferFullVideo = true
                    )?.takeIf { it.hasFullVideo }
                },
                2 to {
                    gitHubMediaClients.resolveViaOdyseeLbry(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs,
                        preferFullVideo = true
                    )?.takeIf { it.hasFullVideo }
                }
            )
            raceTier(fallbackVideo, timeoutMs = 5_000L)?.let { return Result.success(it) }
            return Result.failure(IllegalStateException("Could not find exact video stream for \"${track.title}\""))
        } else {
            val fallbackAudio = listOf<Pair<Int, suspend () -> ResolvedMediaStream?>>(
                1 to {
                    jioSaavnClient.resolveStream(
                        title = track.title,
                        artist = track.artist,
                        quality = quality,
                        includeVideoLookup = false,
                        expectedDurationMs = track.durationMs
                    )
                },
                1 to {
                    mornyeProvidersClient.resolveHiFiAudio(
                        title = track.title,
                        artist = track.artist,
                        quality = quality,
                        expectedDurationMs = track.durationMs
                    )
                },
                2 to {
                    newPipeClient.resolveSoundCloudAudio(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs
                    ) ?: alternativeSourcesClient.resolveSoundCloudAudio(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs
                    )
                },
                2 to {
                    alternativeSourcesClient.resolveAudiusAudio(
                        title = track.title,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs
                    )
                }
            )
            raceTier(fallbackAudio, timeoutMs = 5_000L)?.let { return Result.success(it) }
            return Result.failure(IllegalStateException("Could not find exact audio stream for \"${track.title}\""))
        }
    }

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
        // Video Wave 1: Race fast diverse open-source video engines in parallel (NewPipe, InnerTube
        // ANDROID_VR/TV_EMBEDDED, LibreTube/Piped, Cobalt at priority 1; Dailymotion HD at priority 2).
        val wave1 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.NEWPIPE_YT, arrayOf("NEWPIPE_YT"))) {
            wave1 += 1 to {
                newPipeClient.resolveYouTubeStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.YOUTUBE_INNERTUBE, arrayOf("YOUTUBE_INNERTUBE"))) {
            wave1 += 1 to {
                youtubeClient.resolveMediaStream(
                    videoId = track.id,
                    quality = quality,
                    skipClients = skipClients,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                ).getOrNull()?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.LIBRETUBE_PIPED, arrayOf("LIBRETUBE_PIPED", "PIPED"))) {
            wave1 += 1 to {
                openYouTubeClients.resolveViaLibreTubePiped(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.COBALT_YT, arrayOf("COBALT_YT"))) {
            wave1 += 1 to {
                gitHubMediaClients.resolveViaCobalt(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.DAILYMOTION, arrayOf("DAILYMOTION"))) {
            wave1 += 2 to {
                videoStreamClient.resolveFullLengthVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )?.takeIf { it.hasFullVideo }
            }
        }
        raceTier(wave1, timeoutMs = 4_600L)?.let { return it }

        // Video Wave 2: Invidious (strict media validation) + Decentralized PeerTube + Odysee/LBRY + Vimeo HD
        val wave2 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.INVIDIOUS_YT, arrayOf("INVIDIOUS_YT", "INVIDIOUS"))) {
            wave2 += 1 to {
                openYouTubeClients.resolveViaInvidiousClient(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.PEERTUBE, arrayOf("PEERTUBE"))) {
            wave2 += 2 to {
                alternativeSourcesClient.resolvePeerTubeStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.ODYSEE_LBRY, arrayOf("ODYSEE_LBRY"))) {
            wave2 += 2 to {
                gitHubMediaClients.resolveViaOdyseeLbry(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = true
                )?.takeIf { it.hasFullVideo }
            }
        }
        if (isAllowed(ProviderIds.VIMEO, arrayOf("VIMEO"))) {
            wave2 += 2 to {
                videoStreamClient.resolveVimeoVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )?.takeIf { it.hasFullVideo }
            }
        }
        raceTier(wave2, timeoutMs = 4_400L)?.let { return it }

        // Video Wave 3: Graceful native Audio fallback skipping already-failed video hosts
        // so JioSaavn / SoundCloud / Audius start in <500ms instead of re-probing blocked YT hosts.
        val alreadyTriedInVideo = setOf(
            "NEWPIPE_YT", "YOUTUBE_INNERTUBE", "LIBRETUBE_PIPED", "PIPED",
            "COBALT_YT", "INVIDIOUS_YT", "INVIDIOUS", "DAILYMOTION",
            "PEERTUBE", "ODYSEE_LBRY", "VIMEO"
        )
        val audioFallbackSkips = skipClients + alreadyTriedInVideo
        val audioAllowed: (String, Array<out String>) -> Boolean = { providerId, keys ->
            isAllowed(providerId, keys) && keys.none { it in audioFallbackSkips }
        }
        return resolveAudioTiered(track, quality, maxVideoHeight, audioFallbackSkips, audioAllowed)
    }

    private suspend fun resolveAudioTiered(
        track: Track,
        quality: AudioQuality,
        maxVideoHeight: Int?,
        skipClients: Set<String>,
        isAllowed: (String, Array<out String>) -> Boolean
    ): ResolvedMediaStream? {
        // Audio Wave 1: Exact-ID open clients (NewPipe, LibreTube/Piped, Cobalt) raced alongside
        // ultra-fast direct music catalogs (JioSaavn 320k, Mornye HiFi / Monochrome)
        val wave1 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.NEWPIPE_YT, arrayOf("NEWPIPE_YT"))) {
            wave1 += 1 to {
                newPipeClient.resolveYouTubeStream(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.LIBRETUBE_PIPED, arrayOf("LIBRETUBE_PIPED", "PIPED"))) {
            wave1 += 1 to {
                openYouTubeClients.resolveViaLibreTubePiped(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.COBALT_YT, arrayOf("COBALT_YT"))) {
            wave1 += 1 to {
                gitHubMediaClients.resolveViaCobalt(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.JIOSAAVN, arrayOf("JIOSAAVN"))) {
            wave1 += 2 to {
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
            wave1 += 2 to {
                mornyeProvidersClient.resolveHiFiAudio(
                    title = track.title,
                    artist = track.artist,
                    quality = quality,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        raceTier(wave1, timeoutMs = 3_800L)?.let { return it }

        // Audio Wave 2: Invidious Proxy + Hyperpipe + InnerTube + SoundCloud + Audius
        val wave2 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.INVIDIOUS_YT, arrayOf("INVIDIOUS_YT", "INVIDIOUS"))) {
            wave2 += 1 to {
                openYouTubeClients.resolveViaInvidiousClient(
                    videoId = track.id,
                    quality = quality,
                    maxVideoHeight = maxVideoHeight,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.HYPERPIPE, arrayOf("HYPERPIPE"))) {
            wave2 += 1 to {
                gitHubMediaClients.resolveViaHyperpipeAudio(
                    videoId = track.id,
                    quality = quality
                )
            }
        }
        if (isAllowed(ProviderIds.YOUTUBE_INNERTUBE, arrayOf("YOUTUBE_INNERTUBE"))) {
            wave2 += 1 to {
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
            wave2 += 2 to {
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
        if (isAllowed(ProviderIds.AUDIUS, arrayOf("AUDIUS"))) {
            wave2 += 2 to {
                alternativeSourcesClient.resolveAudiusAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        raceTier(wave2, timeoutMs = 3_600L)?.let { return it }

        // Audio Wave 3: Bandcamp + Dailymotion + PeerTube + Odysee/LBRY + Internet Archive
        val wave3 = mutableListOf<Pair<Int, suspend () -> ResolvedMediaStream?>>()
        if (isAllowed(ProviderIds.NEWPIPE_BC, arrayOf("NEWPIPE_BC"))) {
            wave3 += 1 to {
                newPipeClient.resolveBandcampAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        if (isAllowed(ProviderIds.DAILYMOTION, arrayOf("DAILYMOTION"))) {
            wave3 += 2 to {
                videoStreamClient.resolveFullLengthVideoStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        if (isAllowed(ProviderIds.PEERTUBE, arrayOf("PEERTUBE"))) {
            wave3 += 2 to {
                alternativeSourcesClient.resolvePeerTubeStream(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.ODYSEE_LBRY, arrayOf("ODYSEE_LBRY"))) {
            wave3 += 2 to {
                gitHubMediaClients.resolveViaOdyseeLbry(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs,
                    preferFullVideo = false
                )
            }
        }
        if (isAllowed(ProviderIds.ARCHIVE_ORG, arrayOf("ARCHIVE_ORG"))) {
            wave3 += 2 to {
                alternativeSourcesClient.resolveArchiveOrgAudio(
                    title = track.title,
                    artist = track.artist,
                    expectedDurationMs = track.durationMs
                )
            }
        }
        return raceTier(wave3, timeoutMs = 3_400L)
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
                            secondaryDeadlineMs = System.currentTimeMillis() + 400L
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

    private companion object {
        val EXACT_ID_SOURCES = setOf(
            "NEWPIPE_YT", "LIBRETUBE_PIPED", "INVIDIOUS_YT", "COBALT_YT", "HYPERPIPE",
            "IOS", "ANDROID_VR", "ANDROID_TESTSUITE",
            "TVHTML5", "IOS_MUSIC", "ANDROID_VR_LEGACY", "TV_EMBEDDED",
            "WEB_CREATOR", "MWEB", "ANDROID", "ANDROID_MUSIC",
            "INVIDIOUS", "PIPED"
        )
    }
}
