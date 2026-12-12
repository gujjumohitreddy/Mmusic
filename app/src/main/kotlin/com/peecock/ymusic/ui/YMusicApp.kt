package com.peecock.ymusic.ui

import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.peecock.ymusic.R
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.ui.components.AddToPlaylistDialog
import com.peecock.ymusic.ui.components.CountryPickerBottomSheet
import com.peecock.ymusic.ui.components.DownloadBottomSheet
import com.peecock.ymusic.ui.components.EqualizerBottomSheet
import com.peecock.ymusic.ui.components.MiniPlayerBar
import com.peecock.ymusic.ui.components.TrackOptionsBottomSheet
import com.peecock.ymusic.ui.screens.ExtensionsScreen
import com.peecock.ymusic.ui.screens.HomeScreen
import com.peecock.ymusic.ui.screens.LibraryScreen
import com.peecock.ymusic.ui.screens.NowPlayingOverlay
import com.peecock.ymusic.ui.screens.SearchScreen
import com.peecock.ymusic.ui.screens.SettingsScreen
import com.peecock.ymusic.ui.viewmodel.YMusicViewModel
import kotlinx.serialization.Serializable

@Serializable
data object HomeRoute

@Serializable
data object SearchRoute

@Serializable
data object LibraryRoute

@Serializable
data object ExtensionsRoute

@Serializable
data object SettingsRoute

private data class TopDestination(
    val route: Any,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val topDestinations = listOf(
    TopDestination(HomeRoute, R.string.nav_home, Icons.Rounded.Home, Icons.Outlined.Home, "nav_home"),
    TopDestination(SearchRoute, R.string.nav_search, Icons.Rounded.Search, Icons.Outlined.Search, "nav_search"),
    TopDestination(LibraryRoute, R.string.nav_library, Icons.Rounded.LibraryMusic, Icons.Outlined.LibraryMusic, "nav_library"),
    TopDestination(ExtensionsRoute, R.string.nav_extensions, Icons.Rounded.Extension, Icons.Outlined.Extension, "nav_extensions"),
    TopDestination(SettingsRoute, R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings, "nav_settings")
)

private data class TrackMenuContext(
    val track: Track,
    val playlistId: String? = null
)

@Composable
fun YMusicApp(
    viewModel: YMusicViewModel,
    initialDestination: String? = null,
    incomingSharedUrl: String? = null,
    onConsumeIncomingSharedUrl: () -> Unit = {}
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    // Keep root-level state collection minimal so Search typing, download progress ticks,
    // and Home/Extensions refreshes never recompose the entire Scaffold or NavigationBar.
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()

    var showNowPlaying by remember { mutableStateOf(false) }
    var showEqualizerSheet by remember { mutableStateOf(false) }
    var showCountrySheet by remember { mutableStateOf(false) }
    var trackMenuContext by remember { mutableStateOf<TrackMenuContext?>(null) }
    var trackForPlaylistDialog by remember { mutableStateOf<Track?>(null) }
    var trackForDownloadSheet by remember { mutableStateOf<Track?>(null) }

    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    LaunchedEffect(incomingSharedUrl) {
        if (!incomingSharedUrl.isNullOrBlank()) {
            viewModel.handleIncomingTextOrUrl(incomingSharedUrl)
            showNowPlaying = true
            onConsumeIncomingSharedUrl()
        }
    }

    LaunchedEffect(initialDestination) {
        when (initialDestination) {
            "com.peecock.ymusic.action.search" -> navController.navigate(SearchRoute) {
                launchSingleTop = true
            }
            "com.peecock.ymusic.action.library" -> navController.navigate(LibraryRoute) {
                launchSingleTop = true
            }
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    fun navigateTopLevel(route: Any) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun playAndMaybeExpand(track: Track, queue: List<Track>, forceVideo: Boolean = false) {
        val mode = if (forceVideo || track.isVideo) PlaybackMode.VIDEO else null
        viewModel.playTrack(track, queue, mode)
        if (forceVideo || track.isVideo || playbackState.defaultPlaybackMode == PlaybackMode.VIDEO) {
            showNowPlaying = true
        }
    }

    val hasMiniPlayer = playbackState.currentTrack != null
    val smoothSheetSpring = remember {
        spring<IntOffset>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        // Only mount the hidden persistent WebView host once WebView fallback playback is active,
        // keeping initial app launch 100% pure Jetpack Compose.
        if (playbackState.usingWebEngine) {
            AndroidView(
                factory = { ctx ->
                    FrameLayout(ctx).also { host ->
                        viewModel.playbackManager.webPlayerController.attachHiddenHost(host)
                    }
                },
                modifier = Modifier
                    .size(240.dp)
                    .alpha(0.01f)
            )
        }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (!useNavRail) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        AnimatedVisibility(
                            visible = hasMiniPlayer,
                            enter = slideInVertically(animationSpec = smoothSheetSpring) { it } + fadeIn(tween(200)),
                            exit = slideOutVertically(animationSpec = smoothSheetSpring) { it } + fadeOut(tween(150))
                        ) {
                            MiniPlayerBar(
                                playbackState = playbackState,
                                progressFlow = viewModel.playbackProgress,
                                onExpand = { showNowPlaying = true },
                                onPlayPause = { viewModel.playbackManager.togglePlayPause() },
                                onSkipNext = { viewModel.playbackManager.skipNext() },
                                onDismiss = {
                                    showNowPlaying = false
                                    viewModel.playbackManager.stopAndDismiss()
                                }
                            )
                        }
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 0.dp,
                            windowInsets = WindowInsets.navigationBars
                        ) {
                            topDestinations.forEach { dest ->
                                val selected = currentDestination?.hasRoute(dest.route::class) == true
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateTopLevel(dest.route) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                    },
                                    label = { Text(stringResource(dest.labelRes)) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.testTag(dest.testTag)
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        topDestinations.forEach { dest ->
                            val selected = currentDestination?.hasRoute(dest.route::class) == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTopLevel(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    val bottomPad = if (useNavRail && hasMiniPlayer) 88.dp else 12.dp
                    NavHost(
                        navController = navController,
                        startDestination = HomeRoute,
                        enterTransition = { fadeIn(animationSpec = tween(220)) },
                        exitTransition = { fadeOut(animationSpec = tween(160)) },
                        popEnterTransition = { fadeIn(animationSpec = tween(220)) },
                        popExitTransition = { fadeOut(animationSpec = tween(160)) },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable<HomeRoute> {
                            val homeState by viewModel.homeState.collectAsStateWithLifecycle()
                            val selectedCountries by viewModel.selectedCountries.collectAsStateWithLifecycle()
                            val history by viewModel.history.collectAsStateWithLifecycle()
                            val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
                            HomeScreen(
                                homeState = homeState,
                                selectedCountries = selectedCountries,
                                recentHistory = history,
                                currentTrackId = playbackState.currentTrack?.id,
                                isPlaying = playbackState.isPlaying,
                                favoriteIds = favoriteIds,
                                bottomContentPadding = bottomPad,
                                onSelectMood = viewModel::selectMood,
                                onOpenCountryPicker = { showCountrySheet = true },
                                onRefresh = viewModel::refreshHome,
                                onOpenSearch = { navigateTopLevel(SearchRoute) },
                                onOpenEqualizer = { showEqualizerSheet = true },
                                onPlayTrack = { track, queue ->
                                    playAndMaybeExpand(track, queue)
                                },
                                onToggleFavorite = viewModel::toggleFavorite,
                                onTrackOptions = { track ->
                                    trackMenuContext = TrackMenuContext(track)
                                }
                            )
                        }

                        composable<SearchRoute> {
                            val searchState by viewModel.searchState.collectAsStateWithLifecycle()
                            val searchHistory by viewModel.searchHistory.collectAsStateWithLifecycle()
                            val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
                            SearchScreen(
                                searchState = searchState,
                                searchHistory = searchHistory,
                                currentTrackId = playbackState.currentTrack?.id,
                                favoriteIds = favoriteIds,
                                bottomContentPadding = bottomPad,
                                onQueryChange = viewModel::updateSearchQuery,
                                onSelectFilter = viewModel::selectSearchFilter,
                                onSubmitSearch = viewModel::submitSearch,
                                onDeleteSearchHistoryItem = viewModel::deleteSearchQuery,
                                onClearSearchHistory = viewModel::clearSearchHistory,
                                onPlayTrack = { track, queue ->
                                    playAndMaybeExpand(track, queue)
                                },
                                onToggleFavorite = viewModel::toggleFavorite,
                                onTrackOptions = { track ->
                                    trackMenuContext = TrackMenuContext(track)
                                }
                            )
                        }

                        composable<LibraryRoute> {
                            val favorites by viewModel.favorites.collectAsStateWithLifecycle()
                            val playlists by viewModel.playlists.collectAsStateWithLifecycle()
                            val downloads by viewModel.downloads.collectAsStateWithLifecycle()
                            val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
                            val history by viewModel.history.collectAsStateWithLifecycle()
                            val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
                            val activeDownloadList = remember(activeDownloads) { activeDownloads.values.toList() }
                            LibraryScreen(
                                favorites = favorites,
                                playlists = playlists,
                                downloads = downloads,
                                activeDownloads = activeDownloadList,
                                history = history,
                                currentTrackId = playbackState.currentTrack?.id,
                                favoriteIds = favoriteIds,
                                bottomContentPadding = bottomPad,
                                observePlaylistSongs = viewModel::observePlaylistSongs,
                                onPlayTrack = { track, queue ->
                                    playAndMaybeExpand(track, queue)
                                },
                                onPlayDownload = { item ->
                                    viewModel.playDownloadedMedia(item)
                                    if (item.mediaType == DownloadMediaType.VIDEO) {
                                        showNowPlaying = true
                                    }
                                },
                                onDeleteDownload = viewModel::deleteDownload,
                                onPlayList = viewModel::playTrackList,
                                onToggleFavorite = viewModel::toggleFavorite,
                                onTrackOptions = { track, playlistId ->
                                    trackMenuContext = TrackMenuContext(track, playlistId)
                                },
                                onCreatePlaylist = { name -> viewModel.createPlaylist(name) },
                                onRenamePlaylist = viewModel::renamePlaylist,
                                onDeletePlaylist = viewModel::deletePlaylist
                            )
                        }

                        composable<ExtensionsRoute> {
                            val extensionsState by viewModel.extensionsState.collectAsStateWithLifecycle()
                            val customHifiEndpoint by viewModel.customHifiEndpoint.collectAsStateWithLifecycle()
                            val customQobuzEndpoint by viewModel.customQobuzEndpoint.collectAsStateWithLifecycle()
                            ExtensionsScreen(
                                uiState = extensionsState,
                                customHifiEndpoint = customHifiEndpoint,
                                customQobuzEndpoint = customQobuzEndpoint,
                                bottomContentPadding = bottomPad,
                                onSelectCategory = viewModel::selectExtensionCategory,
                                onToggleProvider = viewModel::toggleNativeProvider,
                                onSyncRegistries = viewModel::syncExtensionRegistries,
                                onCheckHealth = viewModel::checkProvidersHealth,
                                onAddRepository = viewModel::addExtensionRepository,
                                onRemoveRepository = viewModel::removeExtensionRepository,
                                onSaveCustomEndpoints = viewModel::saveCustomProviderEndpoints,
                                onResetDefaults = viewModel::resetExtensionsToDefaults
                            )
                        }

                        composable<SettingsRoute> {
                            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
                            val selectedCountries by viewModel.selectedCountries.collectAsStateWithLifecycle()
                            val equalizerState by viewModel.equalizerState.collectAsStateWithLifecycle()
                            val customHifiEndpoint by viewModel.customHifiEndpoint.collectAsStateWithLifecycle()
                            val customQobuzEndpoint by viewModel.customQobuzEndpoint.collectAsStateWithLifecycle()
                            SettingsScreen(
                                themeMode = themeMode,
                                selectedCountries = selectedCountries,
                                playbackState = playbackState,
                                equalizerState = equalizerState,
                                customHifiEndpoint = customHifiEndpoint,
                                customQobuzEndpoint = customQobuzEndpoint,
                                bottomContentPadding = bottomPad,
                                onSelectThemeMode = viewModel::selectThemeMode,
                                onOpenCountryPicker = { showCountrySheet = true },
                                onOpenEqualizer = { showEqualizerSheet = true },
                                onToggleAutoMix = { viewModel.playbackManager.toggleAutoMix() },
                                onSetDefaultPlaybackMode = { viewModel.playbackManager.setDefaultPlaybackMode(it) },
                                onSelectQuality = viewModel::setAudioQuality,
                                onSelectSpeed = { viewModel.playbackManager.setPlaybackSpeed(it) },
                                onSetSleepTimer = { viewModel.playbackManager.setSleepTimer(it) },
                                onSaveCustomProviderEndpoints = viewModel::saveCustomProviderEndpoints,
                                onClearHistory = viewModel::clearListeningHistory,
                                onClearSearchHistory = viewModel::clearSearchHistory
                            )
                        }
                    }

                    if (useNavRail && hasMiniPlayer) {
                        MiniPlayerBar(
                            playbackState = playbackState,
                            progressFlow = viewModel.playbackProgress,
                            onExpand = { showNowPlaying = true },
                            onPlayPause = { viewModel.playbackManager.togglePlayPause() },
                            onSkipNext = { viewModel.playbackManager.skipNext() },
                            onDismiss = {
                                showNowPlaying = false
                                viewModel.playbackManager.stopAndDismiss()
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showNowPlaying && playbackState.currentTrack != null,
            enter = slideInVertically(animationSpec = smoothSheetSpring) { it } + fadeIn(tween(200)),
            exit = slideOutVertically(animationSpec = smoothSheetSpring) { it } + fadeOut(tween(180))
        ) {
            val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
            val downloadedTrackIds by viewModel.downloadedTrackIds.collectAsStateWithLifecycle()
            val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
            val currentTrack = playbackState.currentTrack
            val isCurrentDownloading = currentTrack != null &&
                activeDownloads.values.any { it.track.id == currentTrack.id }
            NowPlayingOverlay(
                playbackState = playbackState,
                progressFlow = viewModel.playbackProgress,
                exoPlayer = viewModel.playbackManager.exoPlayer,
                webPlayerController = viewModel.playbackManager.webPlayerController,
                isFavorite = currentTrack != null && currentTrack.id in favoriteIds,
                isDownloaded = currentTrack != null && currentTrack.id in downloadedTrackIds,
                isDownloading = isCurrentDownloading,
                onCollapse = { showNowPlaying = false },
                onStopAndClose = {
                    showNowPlaying = false
                    viewModel.playbackManager.stopAndDismiss()
                },
                onPlayPause = { viewModel.playbackManager.togglePlayPause() },
                onSkipNext = { viewModel.playbackManager.skipNext() },
                onSkipPrevious = { viewModel.playbackManager.skipPrevious() },
                onSeekTo = { viewModel.playbackManager.seekTo(it) },
                onSeekBy = { viewModel.playbackManager.seekBy(it) },
                onToggleShuffle = { viewModel.playbackManager.toggleShuffle() },
                onCycleRepeat = { viewModel.playbackManager.cycleRepeatMode() },
                onSetPlaybackMode = { viewModel.playbackManager.setPlaybackMode(it) },
                onSwitchSource = { viewModel.playbackManager.switchPlaybackSource() },
                onToggleAutoMix = { viewModel.playbackManager.toggleAutoMix() },
                onOpenEqualizer = { showEqualizerSheet = true },
                onToggleFavorite = viewModel::toggleFavorite,
                onAddToPlaylist = { trackForPlaylistDialog = it },
                onDownloadClick = { trackForDownloadSheet = it },
                onRetryStream = { viewModel.playbackManager.retryCurrentTrack() },
                onPlayQueueIndex = { viewModel.playbackManager.playQueueAt(it) },
                onRemoveQueueIndex = { viewModel.playbackManager.removeFromQueue(it) }
            )
        }
    }

    if (showEqualizerSheet) {
        val equalizerState by viewModel.equalizerState.collectAsStateWithLifecycle()
        EqualizerBottomSheet(
            eqState = equalizerState,
            bandLabels = viewModel.playbackManager.equalizerEngine.bandLabels,
            autoMixEnabled = playbackState.autoMixEnabled,
            crossfadeSeconds = playbackState.crossfadeSeconds,
            onDismiss = { showEqualizerSheet = false },
            onToggleEnabled = viewModel::setEqualizerEnabled,
            onSelectPreset = viewModel::selectEqualizerPreset,
            onChangeBandLevel = viewModel::setEqualizerBand,
            onChangeBassBoost = viewModel::setBassBoost,
            onToggleNormalization = viewModel::setVolumeNormalization,
            onToggleAutoMix = { viewModel.playbackManager.toggleAutoMix() },
            onSetCrossfadeSeconds = { viewModel.playbackManager.setCrossfadeSeconds(it) }
        )
    }

    if (showCountrySheet) {
        val selectedCountries by viewModel.selectedCountries.collectAsStateWithLifecycle()
        CountryPickerBottomSheet(
            selectedCountries = selectedCountries,
            onToggleCountry = viewModel::toggleCountry,
            onResetToIndia = viewModel::resetToIndiaOnly,
            onDismiss = { showCountrySheet = false }
        )
    }

    trackMenuContext?.let { ctx ->
        val favoriteIds by viewModel.favoriteIds.collectAsStateWithLifecycle()
        TrackOptionsBottomSheet(
            track = ctx.track,
            isFavorite = ctx.track.id in favoriteIds,
            showRemoveFromPlaylist = ctx.playlistId != null,
            onDismiss = { trackMenuContext = null },
            onPlayAsVideo = {
                playAndMaybeExpand(ctx.track, listOf(ctx.track), forceVideo = true)
            },
            onDownload = {
                trackForDownloadSheet = ctx.track
            },
            onToggleFavorite = { viewModel.toggleFavorite(ctx.track) },
            onAddToQueue = { viewModel.addToQueue(ctx.track) },
            onAddToPlaylist = { trackForPlaylistDialog = ctx.track },
            onStartRadio = { viewModel.startRadio(ctx.track) },
            onRemoveFromPlaylist = ctx.playlistId?.let { pid ->
                { viewModel.removeSongFromPlaylist(pid, ctx.track.id) }
            }
        )
    }

    trackForDownloadSheet?.let { track ->
        val downloads by viewModel.downloads.collectAsStateWithLifecycle()
        val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
        val matchingDownloads = remember(downloads, track.id) {
            downloads.filter { it.trackId == track.id }
        }
        DownloadBottomSheet(
            track = track,
            existingDownloads = matchingDownloads,
            activeDownloads = activeDownloads,
            initialTabIsVideo = playbackState.playbackMode == PlaybackMode.VIDEO || track.isVideo,
            onDismiss = { trackForDownloadSheet = null },
            onSelectAudioFormat = { format -> viewModel.downloadAudio(track, format) },
            onSelectVideoQuality = { quality -> viewModel.downloadVideo(track, quality) }
        )
    }

    trackForPlaylistDialog?.let { track ->
        val playlists by viewModel.playlists.collectAsStateWithLifecycle()
        AddToPlaylistDialog(
            track = track,
            playlists = playlists,
            onDismiss = { trackForPlaylistDialog = null },
            onSelectPlaylist = { playlist ->
                viewModel.addSongToPlaylist(playlist.id, playlist.name, track)
            },
            onCreateNewPlaylist = { name ->
                viewModel.createPlaylist(name, initialTrack = track)
            }
        )
    }
}
