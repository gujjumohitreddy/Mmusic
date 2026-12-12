package com.peecock.ymusic.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.peecock.ymusic.data.download.MediaDownloadManager
import com.peecock.ymusic.data.local.ProviderPreferences
import com.peecock.ymusic.data.model.ActiveDownloadTask
import com.peecock.ymusic.data.model.AudioDownloadFormat
import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ContentCountries
import com.peecock.ymusic.data.model.ContentCountry
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.EqualizerPreset
import com.peecock.ymusic.data.model.ExtensionCategory
import com.peecock.ymusic.data.model.ExtensionsUiState
import com.peecock.ymusic.data.model.MoodCategories
import com.peecock.ymusic.data.model.MoodCategory
import com.peecock.ymusic.data.model.MusicSection
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.PlaylistSummary
import com.peecock.ymusic.data.model.ProviderHealthStatus
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.ThemeMode
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.model.VideoDownloadQuality
import com.peecock.ymusic.data.remote.MornyeRegistryClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import com.peecock.ymusic.data.repository.MusicRepository
import com.peecock.ymusic.player.EqualizerUiState
import com.peecock.ymusic.player.PlaybackManager
import com.peecock.ymusic.player.PlaybackProgress
import com.peecock.ymusic.player.PlaybackUiState
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
sealed interface DiscoveryContentState {
    data object Loading : DiscoveryContentState
    @Immutable
    data class Success(val sections: List<MusicSection>) : DiscoveryContentState
    @Immutable
    data class Error(val message: String) : DiscoveryContentState
}

@Immutable
data class HomeUiState(
    val selectedMood: MoodCategory = MoodCategories.all.first(),
    val content: DiscoveryContentState = DiscoveryContentState.Loading
)

@Immutable
data class SearchUiState(
    val query: String = "",
    val filter: SearchFilter = SearchFilter.SONGS,
    val isLoading: Boolean = false,
    val hasSearched: Boolean = false,
    val results: List<Track> = emptyList(),
    val relatedResults: List<Track> = emptyList(),
    val relatedSeedTitle: String? = null,
    val isLoadingRelated: Boolean = false,
    val suggestions: List<String> = emptyList(),
    val errorMessage: String? = null
)

class YMusicViewModel(
    private val appContext: Context,
    private val repository: MusicRepository,
    val playbackManager: PlaybackManager,
    private val downloadManager: MediaDownloadManager,
    private val providerPreferences: ProviderPreferences = ProviderPreferences(appContext),
    private val registryClient: MornyeRegistryClient = MornyeRegistryClient()
) : ViewModel() {

    private val prefs by lazy {
        appContext.getSharedPreferences("mornye_ymusic_prefs", Context.MODE_PRIVATE)
    }

    private val _themeMode = MutableStateFlow(loadSavedThemeMode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _selectedCountries = MutableStateFlow(loadSavedCountries())
    val selectedCountries: StateFlow<List<ContentCountry>> = _selectedCountries.asStateFlow()

    val customHifiEndpoint: StateFlow<String> = providerPreferences.customHifiEndpoint
    val customQobuzEndpoint: StateFlow<String> = providerPreferences.customQobuzEndpoint

    private var latestProviderHealth: Map<String, MornyeRegistryClient.HealthCheckResult> = emptyMap()

    private val _extensionsState = MutableStateFlow(
        ExtensionsUiState(
            repositories = providerPreferences.repositories.value,
            providers = MornyeRegistryClient.buildNativeProvidersList(
                enabledIds = providerPreferences.enabledProviderIds.value
            ),
            catalogItems = MornyeRegistryClient.builtInCatalogItems
        )
    )
    val extensionsState: StateFlow<ExtensionsUiState> = _extensionsState.asStateFlow()

    private val _homeState = MutableStateFlow(HomeUiState())
    val homeState: StateFlow<HomeUiState> = _homeState.asStateFlow()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    val playbackState: StateFlow<PlaybackUiState> = playbackManager.state
    val playbackProgress: StateFlow<PlaybackProgress> = playbackManager.progress
    val equalizerState: StateFlow<EqualizerUiState> = playbackManager.equalizerState

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    val favorites: StateFlow<List<Track>> = repository.favorites
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val favoriteIds: StateFlow<Set<String>> = favorites
        .map { list -> list.mapTo(HashSet()) { it.id } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptySet()
        )

    val history: StateFlow<List<Track>> = repository.history
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val playlists: StateFlow<List<PlaylistSummary>> = repository.playlists
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val searchHistory: StateFlow<List<String>> = repository.searchHistory
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val downloads: StateFlow<List<DownloadedMedia>> = repository.downloads
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val downloadedTrackIds: StateFlow<Set<String>> = downloads
        .map { list -> list.mapTo(HashSet()) { it.trackId } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptySet()
        )

    val activeDownloads: StateFlow<Map<String, ActiveDownloadTask>> = downloadManager.activeDownloads

    private var homeJob: Job? = null
    private var searchJob: Job? = null
    private var relatedSearchJob: Job? = null
    private var suggestionsJob: Job? = null

    private val safeHandler = CoroutineExceptionHandler { _, _ -> }

    init {
        loadHome(MoodCategories.all.first())
    }

    private fun loadSavedThemeMode(): ThemeMode {
        val saved = runCatching { prefs.getString("theme_mode", null) }.getOrNull()
        return ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.MORNYE_DARK
    }

    private fun loadSavedCountries(): List<ContentCountry> {
        val raw = runCatching { prefs.getString("selected_country_codes", null) }.getOrNull()
        if (raw.isNullOrBlank()) return ContentCountries.defaultSelection()
        val parsed = raw.split(",")
            .mapNotNull { ContentCountries.byCode(it.trim()) }
            .distinctBy { it.code }
        return parsed.ifEmpty { ContentCountries.defaultSelection() }
    }

    private fun persistCountries(countries: List<ContentCountry>) {
        val encoded = countries.joinToString(",") { it.code }
        runCatching { prefs.edit().putString("selected_country_codes", encoded).apply() }
    }

    fun toggleCountry(country: ContentCountry) {
        val current = _selectedCountries.value
        val updated = if (current.any { it.code == country.code }) {
            if (current.size <= 1) {
                showMessage("Keep at least one country selected")
                return
            }
            current.filterNot { it.code == country.code }
        } else {
            current + country
        }
        _selectedCountries.value = updated
        persistCountries(updated)
        loadHome(_homeState.value.selectedMood)
    }

    fun resetToIndiaOnly() {
        val indiaOnly = ContentCountries.defaultSelection()
        _selectedCountries.value = indiaOnly
        persistCountries(indiaOnly)
        loadHome(_homeState.value.selectedMood)
        showMessage("Content region set to India")
    }

    fun selectThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        runCatching { prefs.edit().putString("theme_mode", mode.name).apply() }
    }

    fun saveCustomProviderEndpoints(hifiUrl: String, qobuzUrl: String) {
        providerPreferences.saveCustomEndpoints(hifiUrl, qobuzUrl)
        repository.clearAllStreamCaches()
        showMessage("Media provider endpoints saved")
    }

    fun selectExtensionCategory(category: ExtensionCategory) {
        _extensionsState.update { it.copy(selectedCategory = category) }
    }

    fun toggleNativeProvider(providerId: String, enabled: Boolean) {
        providerPreferences.setProviderEnabled(providerId, enabled)
        repository.clearAllStreamCaches()
        refreshExtensionsProvidersSnapshot()
    }

    fun syncExtensionRegistries() {
        viewModelScope.launch {
            _extensionsState.update { it.copy(isSyncingRegistry = true) }
            val result = runCatching {
                registryClient.syncRepositories(providerPreferences.repositories.value)
            }.getOrNull()
            if (result != null) {
                _extensionsState.update {
                    it.copy(
                        catalogItems = result.items,
                        isSyncingRegistry = false,
                        lastSyncedAtMs = System.currentTimeMillis(),
                        syncStatusMessage = result.statusMessage
                    )
                }
            } else {
                _extensionsState.update {
                    it.copy(
                        isSyncingRegistry = false,
                        syncStatusMessage = "Using built-in Mornye extension catalog"
                    )
                }
            }
        }
    }

    fun checkProvidersHealth() {
        viewModelScope.launch {
            _extensionsState.update { state ->
                state.copy(
                    isCheckingHealth = true,
                    providers = state.providers.map {
                        it.copy(healthStatus = ProviderHealthStatus.CHECKING, latencyMs = null)
                    }
                )
            }
            val results = runCatching {
                registryClient.checkAllProvidersHealth(providerPreferences.customHifiEndpoint.value)
            }.getOrDefault(emptyMap())
            latestProviderHealth = results
            val onlineCount = results.values.count { it.status == ProviderHealthStatus.ONLINE }
            _extensionsState.update {
                it.copy(
                    isCheckingHealth = false,
                    providers = MornyeRegistryClient.buildNativeProvidersList(
                        enabledIds = providerPreferences.enabledProviderIds.value,
                        healthMap = latestProviderHealth
                    ),
                    syncStatusMessage = "$onlineCount/${results.size} native engines reachable"
                )
            }
        }
    }

    fun addExtensionRepository(url: String, name: String) {
        val added = providerPreferences.addRepository(url, name.ifBlank { null })
        if (added == null) {
            showMessage("Enter a valid https:// GitHub or registry.json URL")
            return
        }
        _extensionsState.update { it.copy(repositories = providerPreferences.repositories.value) }
        showMessage("Added repository \"${added.name}\"")
        syncExtensionRegistries()
    }

    fun removeExtensionRepository(repoId: String) {
        providerPreferences.removeRepository(repoId)
        _extensionsState.update { it.copy(repositories = providerPreferences.repositories.value) }
        showMessage("Repository removed")
    }

    fun resetExtensionsToDefaults() {
        providerPreferences.resetToDefaults()
        latestProviderHealth = emptyMap()
        repository.clearAllStreamCaches()
        _extensionsState.update {
            ExtensionsUiState(
                repositories = providerPreferences.repositories.value,
                providers = MornyeRegistryClient.buildNativeProvidersList(
                    enabledIds = providerPreferences.enabledProviderIds.value
                ),
                catalogItems = MornyeRegistryClient.builtInCatalogItems,
                syncStatusMessage = "Reset to default Mornye configuration"
            )
        }
        showMessage("Extensions reset to defaults")
    }

    private fun refreshExtensionsProvidersSnapshot() {
        _extensionsState.update {
            it.copy(
                repositories = providerPreferences.repositories.value,
                providers = MornyeRegistryClient.buildNativeProvidersList(
                    enabledIds = providerPreferences.enabledProviderIds.value,
                    healthMap = latestProviderHealth
                )
            )
        }
    }

    fun selectMood(mood: MoodCategory) {
        if (_homeState.value.selectedMood.id == mood.id &&
            _homeState.value.content is DiscoveryContentState.Success
        ) {
            return
        }
        loadHome(mood)
    }

    fun refreshHome() {
        loadHome(_homeState.value.selectedMood, forceRefresh = true)
    }

    private fun loadHome(mood: MoodCategory, forceRefresh: Boolean = false) {
        homeJob?.cancel()
        _homeState.value = HomeUiState(
            selectedMood = mood,
            content = DiscoveryContentState.Loading
        )
        val activeCountries = _selectedCountries.value
        homeJob = viewModelScope.launch(safeHandler) {
            runCatching {
                repository.loadHomeDiscovery(
                    moodQuery = mood.query,
                    preferVideo = mood.preferVideo,
                    countries = activeCountries,
                    regionAwareMood = mood.regionAware,
                    forceRefresh = forceRefresh
                )
            }.onSuccess { sections ->
                if (sections.isEmpty()) {
                    _homeState.update {
                        it.copy(
                            content = DiscoveryContentState.Error(
                                "Could not load tracks right now. Check your connection and retry."
                            )
                        )
                    }
                } else {
                    _homeState.update {
                        it.copy(content = DiscoveryContentState.Success(sections))
                    }
                }
            }.onFailure { err ->
                _homeState.update {
                    it.copy(
                        content = DiscoveryContentState.Error(
                            err.localizedMessage ?: "Network unavailable. Tap retry."
                        )
                    )
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchState.update {
            it.copy(
                query = query,
                hasSearched = if (query.isBlank()) false else false,
                errorMessage = null
            )
        }
        suggestionsJob?.cancel()
        if (query.isBlank()) {
            searchJob?.cancel()
            relatedSearchJob?.cancel()
            _searchState.update {
                it.copy(
                    isLoading = false,
                    hasSearched = false,
                    results = emptyList(),
                    relatedResults = emptyList(),
                    relatedSeedTitle = null,
                    isLoadingRelated = false,
                    suggestions = emptyList(),
                    errorMessage = null
                )
            }
            return
        }
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            _searchState.update { it.copy(suggestions = emptyList()) }
            return
        }
        val primaryRegion = _selectedCountries.value.firstOrNull()?.code ?: ContentCountries.DEFAULT_CODE
        suggestionsJob = viewModelScope.launch(safeHandler) {
            delay(220L)
            val fetched = runCatching {
                repository.fetchSearchSuggestions(trimmed, primaryRegion)
            }.getOrDefault(emptyList())
            if (_searchState.value.query.trim() == trimmed && !_searchState.value.hasSearched) {
                _searchState.update { it.copy(suggestions = fetched) }
            }
        }
    }

    fun selectSearchFilter(filter: SearchFilter) {
        _searchState.update { it.copy(filter = filter) }
        if (_searchState.value.query.isNotBlank()) {
            submitSearch(_searchState.value.query)
        }
    }

    fun submitSearch(explicitQuery: String? = null) {
        val query = (explicitQuery ?: _searchState.value.query).trim()
        if (query.isEmpty()) return
        searchJob?.cancel()
        relatedSearchJob?.cancel()
        suggestionsJob?.cancel()
        _searchState.update {
            it.copy(
                query = query,
                isLoading = true,
                hasSearched = true,
                relatedResults = emptyList(),
                relatedSeedTitle = null,
                isLoadingRelated = false,
                suggestions = emptyList(),
                errorMessage = null
            )
        }
        val primaryRegion = _selectedCountries.value.firstOrNull()?.code ?: ContentCountries.DEFAULT_CODE
        searchJob = viewModelScope.launch(safeHandler) {
            runCatching {
                repository.searchTracks(query, _searchState.value.filter, primaryRegion)
            }.onSuccess { tracks ->
                val topTrack = tracks.firstOrNull()
                _searchState.update {
                    it.copy(
                        isLoading = false,
                        results = tracks,
                        relatedSeedTitle = topTrack?.title,
                        isLoadingRelated = topTrack != null,
                        errorMessage = null
                    )
                }
                if (topTrack != null) {
                    val excludeIds = tracks.mapTo(HashSet()) { it.id }
                    relatedSearchJob = viewModelScope.launch(safeHandler) {
                        val related = runCatching {
                            repository.fetchRelatedTracksForSearch(topTrack, excludeIds)
                        }.getOrDefault(emptyList())
                        if (_searchState.value.query.trim() == query) {
                            _searchState.update {
                                it.copy(
                                    relatedResults = related,
                                    isLoadingRelated = false
                                )
                            }
                        }
                    }
                }
            }.onFailure { err ->
                _searchState.update {
                    it.copy(
                        isLoading = false,
                        results = emptyList(),
                        relatedResults = emptyList(),
                        isLoadingRelated = false,
                        errorMessage = err.localizedMessage ?: "Search failed. Please try again."
                    )
                }
            }
        }
    }

    fun deleteSearchQuery(query: String) {
        viewModelScope.launch {
            repository.deleteSearchQuery(query)
        }
    }

    fun clearSearchHistory() {
        viewModelScope.launch {
            repository.clearSearchHistory()
            showMessage("Search history cleared")
        }
    }

    fun clearListeningHistory() {
        viewModelScope.launch {
            repository.clearHistory()
            showMessage("Listening history cleared")
        }
    }

    fun playTrack(
        track: Track,
        queue: List<Track> = listOf(track),
        preferredMode: PlaybackMode? = null
    ) {
        playbackManager.playTrack(track, queue, preferredMode)
    }

    fun playTrackList(tracks: List<Track>, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        val ordered = if (shuffle) tracks.shuffled() else tracks
        playbackManager.playTrack(ordered.first(), ordered)
    }

    fun addToQueue(track: Track) {
        playbackManager.addToQueue(track)
        showMessage("Added \"${track.title}\" to queue")
    }

    fun startRadio(track: Track) {
        playbackManager.startRadio(track)
        showMessage("Starting radio for ${track.title}")
    }

    fun toggleFavorite(track: Track) {
        viewModelScope.launch {
            val isNowFav = repository.toggleFavorite(track)
            showMessage(if (isNowFav) "Added to Favorites" else "Removed from Favorites")
        }
    }

    fun createPlaylist(name: String, initialTrack: Track? = null) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            repository.createPlaylist(clean, initialTrack)
            if (initialTrack != null) {
                showMessage("Created \"$clean\" and added track")
            } else {
                showMessage("Playlist \"$clean\" created")
            }
        }
    }

    fun renamePlaylist(playlistId: String, newName: String) {
        viewModelScope.launch {
            repository.renamePlaylist(playlistId, newName)
            showMessage("Playlist renamed")
        }
    }

    fun deletePlaylist(playlistId: String) {
        viewModelScope.launch {
            repository.deletePlaylist(playlistId)
            showMessage("Playlist deleted")
        }
    }

    fun observePlaylistSongs(playlistId: String): Flow<List<Track>> =
        repository.observePlaylistSongs(playlistId)

    fun addSongToPlaylist(playlistId: String, playlistName: String, track: Track) {
        viewModelScope.launch {
            repository.addSongToPlaylist(playlistId, track)
            showMessage("Added to \"$playlistName\"")
        }
    }

    fun removeSongFromPlaylist(playlistId: String, songId: String) {
        viewModelScope.launch {
            repository.removeSongFromPlaylist(playlistId, songId)
            showMessage("Removed from playlist")
        }
    }

    fun setAudioQuality(quality: AudioQuality) {
        playbackManager.setAudioQuality(quality)
        showMessage("Quality set to ${quality.label}")
    }

    fun downloadAudio(track: Track, format: AudioDownloadFormat) {
        showMessage("Downloading \"${track.title}\" (${format.badge})…")
        downloadManager.downloadAudio(track, format) { result ->
            result.onSuccess { saved ->
                showMessage("Saved \"${saved.title}\" (${format.badge})")
            }.onFailure { err ->
                showMessage("Download failed: ${err.localizedMessage ?: "Try again"}")
            }
        }
    }

    fun downloadVideo(track: Track, quality: VideoDownloadQuality) {
        showMessage("Downloading \"${track.title}\" (${quality.badge})…")
        downloadManager.downloadVideo(track, quality) { result ->
            result.onSuccess { saved ->
                showMessage("Saved \"${saved.title}\" (${saved.formatLabel})")
            }.onFailure { err ->
                showMessage("Video download failed: ${err.localizedMessage ?: "Try again"}")
            }
        }
    }

    fun playDownloadedMedia(item: DownloadedMedia) {
        playbackManager.playDownloadedMedia(item)
    }

    fun deleteDownload(item: DownloadedMedia) {
        viewModelScope.launch {
            downloadManager.deleteDownload(item)
            showMessage("Removed \"${item.title}\" from downloads")
        }
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        playbackManager.equalizerEngine.setEnabled(enabled)
    }

    fun selectEqualizerPreset(preset: EqualizerPreset) {
        playbackManager.equalizerEngine.selectPreset(preset)
    }

    fun setEqualizerBand(index: Int, levelDb: Float) {
        playbackManager.equalizerEngine.setBandLevel(index, levelDb)
    }

    fun setBassBoost(percent: Int) {
        playbackManager.equalizerEngine.setBassBoost(percent)
    }

    fun setVolumeNormalization(enabled: Boolean) {
        playbackManager.equalizerEngine.setVolumeNormalization(enabled)
    }

    fun handleIncomingTextOrUrl(rawText: String?) {
        if (rawText.isNullOrBlank()) return
        val videoId = YouTubeMusicClient.extractYouTubeVideoId(rawText) ?: return
        viewModelScope.launch {
            val track = repository.fetchTrackByVideoId(videoId)
            if (track != null) {
                playbackManager.playTrack(track)
            }
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    private fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
