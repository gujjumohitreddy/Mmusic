package com.peecock.ymusic.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.exoplayer.ExoPlayer
import com.peecock.ymusic.R
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.RepeatMode
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.player.PlaybackProgress
import com.peecock.ymusic.player.PlaybackUiState
import com.peecock.ymusic.player.YouTubeWebPlayerController
import com.peecock.ymusic.ui.components.AnimatedWaveBars
import com.peecock.ymusic.ui.components.TrackArtwork
import com.peecock.ymusic.ui.components.VideoPlayerSurface
import com.peecock.ymusic.ui.components.bouncyClickable
import com.peecock.ymusic.ui.components.formatTimeMs
import com.peecock.ymusic.ui.theme.dynamicAmbientColorFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private enum class PlayerStageTab { AUDIO, VIDEO, LYRICS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingOverlay(
    playbackState: PlaybackUiState,
    progressFlow: StateFlow<PlaybackProgress>,
    exoPlayer: ExoPlayer,
    webPlayerController: YouTubeWebPlayerController,
    isFavorite: Boolean,
    isDownloaded: Boolean,
    isDownloading: Boolean,
    onCollapse: () -> Unit,
    onStopAndClose: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onSetPlaybackMode: (PlaybackMode) -> Unit,
    onSwitchSource: () -> Unit,
    onToggleAutoMix: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onDownloadClick: (Track) -> Unit,
    onRetryStream: () -> Unit,
    onPlayQueueIndex: (Int) -> Unit,
    onRemoveQueueIndex: (Int) -> Unit
) {
    val track = playbackState.currentTrack ?: return
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    var activeTabName by rememberSaveable {
        mutableStateOf(
            if (playbackState.playbackMode == PlaybackMode.VIDEO) PlayerStageTab.VIDEO.name else PlayerStageTab.AUDIO.name
        )
    }
    val activeTab = remember(activeTabName) {
        PlayerStageTab.entries.firstOrNull { it.name == activeTabName } ?: PlayerStageTab.AUDIO
    }
    fun setActiveTab(tab: PlayerStageTab) {
        activeTabName = tab.name
    }

    var isFullscreenRequested by rememberSaveable { mutableStateOf(false) }
    var dismissedLandscapeFullscreen by rememberSaveable { mutableStateOf(false) }
    var showFullscreenControls by remember { mutableStateOf(true) }
    var seekFeedbackLabel by remember { mutableStateOf<String?>(null) }
    var showQueueSheet by remember { mutableStateOf(false) }
    var isDraggingSlider by remember { mutableStateOf(false) }

    fun exitFullscreenVideo() {
        isFullscreenRequested = false
        dismissedLandscapeFullscreen = true
        activity?.let { act ->
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            val insetsController = WindowCompat.getInsetsController(act.window, act.window.decorView)
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun enterFullscreenVideo() {
        dismissedLandscapeFullscreen = false
        showFullscreenControls = true
        isFullscreenRequested = true
    }

    fun triggerSeekBy(deltaMs: Long) {
        onSeekBy(deltaMs)
        seekFeedbackLabel = if (deltaMs >= 0L) "+${deltaMs / 1000L}s" else "${deltaMs / 1000L}s"
    }

    LaunchedEffect(seekFeedbackLabel) {
        if (seekFeedbackLabel != null) {
            delay(850L)
            seekFeedbackLabel = null
        }
    }

    // Keep Audio/Video stage synced when playbackMode changes externally (e.g., tapping a music video)
    LaunchedEffect(playbackState.playbackMode) {
        if (activeTab != PlayerStageTab.LYRICS) {
            setActiveTab(
                if (playbackState.playbackMode == PlaybackMode.VIDEO) {
                    PlayerStageTab.VIDEO
                } else {
                    PlayerStageTab.AUDIO
                }
            )
        }
        if (playbackState.playbackMode != PlaybackMode.VIDEO) {
            isFullscreenRequested = false
        }
    }

    val ambientColor by animateColorAsState(
        targetValue = dynamicAmbientColorFor(track.id),
        animationSpec = tween(durationMillis = 750),
        label = "now_playing_ambient"
    )

    val artworkScale by animateFloatAsState(
        targetValue = if (playbackState.isPlaying) 1f else 0.91f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "artwork_scale"
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isLandscape = maxWidth > maxHeight
        val isFullscreenVideo = isFullscreenRequested ||
            (isLandscape && activeTab == PlayerStageTab.VIDEO && !dismissedLandscapeFullscreen)

        LaunchedEffect(isLandscape) {
            if (!isLandscape) {
                dismissedLandscapeFullscreen = false
            }
        }

        BackHandler {
            if (isFullscreenVideo) {
                exitFullscreenVideo()
            } else {
                onCollapse()
            }
        }

        // Manage landscape orientation & immersive system bars cleanly
        DisposableEffect(isFullscreenRequested, isFullscreenVideo, activity) {
            if (activity != null) {
                val insetsController = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                if (isFullscreenRequested) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                if (isFullscreenVideo) {
                    insetsController.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    insetsController.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    insetsController.show(WindowInsetsCompat.Type.systemBars())
                }
            }
            onDispose {
                if (activity != null) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    val insetsController = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    insetsController.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }

        // Auto-hide fullscreen overlay controls after 3.2 seconds while playing
        LaunchedEffect(isFullscreenVideo, showFullscreenControls, playbackState.isPlaying, isDraggingSlider) {
            if (isFullscreenVideo && showFullscreenControls && playbackState.isPlaying && !isDraggingSlider) {
                delay(3_200L)
                showFullscreenControls = false
            }
        }

        if (isFullscreenVideo) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .testTag("now_playing_fullscreen_video")
            ) {
                VideoPlayerSurface(
                    exoPlayer = exoPlayer,
                    webPlayerController = webPlayerController,
                    usingWebEngine = playbackState.usingWebEngine,
                    isPlaying = playbackState.isPlaying,
                    isBuffering = playbackState.isBuffering || playbackState.isResolvingStream,
                    resolutionLabel = playbackState.videoResolutionLabel,
                    thumbnailUrl = track.thumbnailUrl,
                    onTogglePlayPause = { showFullscreenControls = !showFullscreenControls },
                    hasFullVideoStream = playbackState.hasFullVideoStream,
                    isResolvingVideo = playbackState.isResolvingVideo,
                    isFullscreen = true,
                    onToggleFullscreen = ::exitFullscreenVideo,
                    onSeekBy = ::triggerSeekBy,
                    modifier = Modifier.fillMaxSize()
                )

                // Double-tap seek visual badge (-10s / +10s)
                AnimatedVisibility(
                    visible = seekFeedbackLabel != null,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(220)),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = Color.Black.copy(alpha = 0.72f)
                    ) {
                        Text(
                            text = seekFeedbackLabel.orEmpty(),
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = showFullscreenControls,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(180)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Black.copy(alpha = 0.68f),
                                        Color.Black.copy(alpha = 0.25f),
                                        Color.Black.copy(alpha = 0.78f)
                                    )
                                )
                            )
                            .displayCutoutPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = 24.dp, vertical = 14.dp)
                    ) {
                        // Top bar: Title + Quality badge + Exit Fullscreen
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = track.artist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.78f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            playbackState.videoResolutionLabel?.let { res ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color.White.copy(alpha = 0.16f),
                                    modifier = Modifier.padding(end = 8.dp)
                                ) {
                                    Text(
                                        text = res,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color.White.copy(alpha = 0.16f),
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(onClick = onSwitchSource)
                                    .testTag("fullscreen_switch_source")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.SwapHoriz,
                                        contentDescription = stringResource(R.string.switch_source),
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = playbackState.activeSourceLabel ?: stringResource(R.string.switch_source),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White
                                    )
                                }
                            }
                            IconButton(
                                onClick = ::exitFullscreenVideo,
                                modifier = Modifier.testTag("fullscreen_exit_top")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FullscreenExit,
                                    contentDescription = stringResource(R.string.cd_exit_fullscreen),
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }

                        // Center Transport: Prev | -10s | Play/Pause | +10s | Next
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            IconButton(onClick = onSkipPrevious) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipPrevious,
                                    contentDescription = stringResource(R.string.cd_previous),
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                            IconButton(
                                onClick = { triggerSeekBy(-10_000L) },
                                modifier = Modifier.testTag("fullscreen_rewind_10")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Replay10,
                                    contentDescription = stringResource(R.string.cd_rewind_10),
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onPlayPause)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (playbackState.isBuffering || playbackState.isResolvingStream) {
                                        CircularProgressIndicator(
                                            color = Color.White,
                                            strokeWidth = 3.dp,
                                            modifier = Modifier.size(28.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (playbackState.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                            contentDescription = stringResource(
                                                if (playbackState.isPlaying) R.string.cd_pause else R.string.cd_play
                                            ),
                                            tint = Color.White,
                                            modifier = Modifier.size(36.dp)
                                        )
                                    }
                                }
                            }
                            IconButton(
                                onClick = { triggerSeekBy(10_000L) },
                                modifier = Modifier.testTag("fullscreen_forward_10")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Forward10,
                                    contentDescription = stringResource(R.string.cd_forward_10),
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                            IconButton(onClick = onSkipNext) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipNext,
                                    contentDescription = stringResource(R.string.cd_next),
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                        }

                        // Bottom Seekbar + Timestamps + Exit Fullscreen (isolated progress scope)
                        FullscreenSeekBarSection(
                            progressFlow = progressFlow,
                            fallbackDurationMs = playbackState.durationMs,
                            durationText = track.durationText,
                            onDraggingChanged = { isDraggingSlider = it },
                            onSeekTo = onSeekTo,
                            onExitFullscreen = ::exitFullscreenVideo,
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.BottomCenter)
                        )
                    }
                }
            }
            return@BoxWithConstraints
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            ambientColor.copy(alpha = 0.88f),
                            MaterialTheme.colorScheme.background,
                            MaterialTheme.colorScheme.background
                        )
                    )
                )
                .pointerInput(Unit) {
                    var dragAccumulated = 0f
                    detectVerticalDragGestures(
                        onDragStart = { dragAccumulated = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            if (dragAmount > 0f) dragAccumulated += dragAmount
                        },
                        onDragEnd = {
                            if (dragAccumulated > 140f) onCollapse()
                        }
                    )
                }
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
                .testTag("now_playing_screen")
        ) {
            val nonFullscreenModifier = if (isLandscape) {
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .widthIn(max = 680.dp)
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp, vertical = 8.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .widthIn(max = 580.dp)
                    .align(Alignment.Center)
                    .padding(horizontal = 22.dp, vertical = 8.dp)
            }

            Column(
                modifier = nonFullscreenModifier,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
            // Subtle Mornye drag handle
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.28f))
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Top Bar: Collapse | Audio • Video • Lyrics capsule | Equalizer
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onCollapse,
                    modifier = Modifier.testTag("now_playing_collapse")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.cd_close),
                        tint = Color.White,
                        modifier = Modifier.size(30.dp)
                    )
                }

                // Mornye 3-Way Audio / Video / Lyrics Switcher
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = Color.Black.copy(alpha = 0.32f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
                ) {
                    Row(modifier = Modifier.padding(4.dp)) {
                        StagePillTab(
                            label = stringResource(R.string.mode_audio),
                            selected = activeTab == PlayerStageTab.AUDIO,
                            onClick = {
                                setActiveTab(PlayerStageTab.AUDIO)
                                onSetPlaybackMode(PlaybackMode.AUDIO)
                            },
                            testTag = "now_playing_tab_audio"
                        )
                        StagePillTab(
                            label = stringResource(R.string.mode_video),
                            selected = activeTab == PlayerStageTab.VIDEO,
                            onClick = {
                                dismissedLandscapeFullscreen = false
                                setActiveTab(PlayerStageTab.VIDEO)
                                onSetPlaybackMode(PlaybackMode.VIDEO)
                            },
                            testTag = "now_playing_tab_video"
                        )
                        StagePillTab(
                            label = stringResource(R.string.lyrics),
                            selected = activeTab == PlayerStageTab.LYRICS,
                            onClick = { setActiveTab(PlayerStageTab.LYRICS) },
                            testTag = "now_playing_tab_lyrics"
                        )
                    }
                }

                IconButton(
                    onClick = onOpenEqualizer,
                    modifier = Modifier.testTag("now_playing_equalizer_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Equalizer,
                        contentDescription = stringResource(R.string.cd_equalizer),
                        tint = Color.White,
                        modifier = Modifier.size(25.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Main Stage: Smooth AnimatedContent between Audio Hero, Video Surface, and Synced Lyrics
            val stageModifier = if (isLandscape) {
                Modifier
                    .fillMaxWidth()
                    .height(if (activeTab == PlayerStageTab.VIDEO) 250.dp else 220.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
            }
            AnimatedContent(
                targetState = activeTab,
                transitionSpec = {
                    fadeIn(tween(240)) togetherWith fadeOut(tween(180))
                },
                label = "player_stage",
                modifier = stageModifier
            ) { tab ->
                when (tab) {
                    PlayerStageTab.AUDIO -> {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            TrackArtwork(
                                url = track.thumbnailUrl,
                                contentDescription = stringResource(R.string.cd_album_art),
                                cornerRadius = 28.dp,
                                decodeSizePx = 720,
                                modifier = Modifier
                                    .then(
                                        if (isLandscape) {
                                            Modifier.size(152.dp)
                                        } else {
                                            Modifier
                                                .fillMaxWidth(0.86f)
                                                .aspectRatio(1f)
                                        }
                                    )
                                    .graphicsLayer {
                                        scaleX = artworkScale
                                        scaleY = artworkScale
                                    }
                                    .shadow(
                                        elevation = 24.dp,
                                        shape = RoundedCornerShape(28.dp),
                                        ambientColor = ambientColor,
                                        spotColor = ambientColor
                                    )
                            )

                            Spacer(modifier = Modifier.height(14.dp))

                            // Mornye Hi-Res Codec Badge + One-Tap Switch Source Pill
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable(onClick = onOpenEqualizer)
                                        .testTag("now_playing_quality_badge")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.HighQuality,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.secondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = playbackState.audioCodecLabel ?: "Hi-Fi Audio Stream",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (playbackState.isPlaying) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            AnimatedWaveBars(
                                                isPlaying = true,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }

                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable(onClick = onSwitchSource)
                                        .testTag("now_playing_switch_source")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.SwapHoriz,
                                            contentDescription = stringResource(R.string.switch_source),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = playbackState.activeSourceLabel ?: stringResource(R.string.switch_source),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    PlayerStageTab.VIDEO -> {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            VideoPlayerSurface(
                                exoPlayer = exoPlayer,
                                webPlayerController = webPlayerController,
                                usingWebEngine = playbackState.usingWebEngine,
                                isPlaying = playbackState.isPlaying,
                                isBuffering = playbackState.isBuffering || playbackState.isResolvingStream,
                                resolutionLabel = playbackState.videoResolutionLabel,
                                thumbnailUrl = track.thumbnailUrl,
                                onTogglePlayPause = onPlayPause,
                                hasFullVideoStream = playbackState.hasFullVideoStream,
                                isResolvingVideo = playbackState.isResolvingVideo,
                                isFullscreen = false,
                                onToggleFullscreen = ::enterFullscreenVideo,
                                onSeekBy = ::triggerSeekBy,
                                modifier = if (isLandscape) Modifier.widthIn(max = 336.dp) else Modifier
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = when {
                                        playbackState.isResolvingVideo -> "Loading HD video..."
                                        playbackState.hasVideoStream -> playbackState.activeSourceLabel ?: "HD Video Ready"
                                        else -> "Audio-only track"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable(onClick = onSwitchSource)
                                        .testTag("video_switch_source_button")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.SwapHoriz,
                                            contentDescription = stringResource(R.string.switch_source),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = stringResource(R.string.switch_source),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                }
                            }
                        }
                    }

                    PlayerStageTab.LYRICS -> {
                        LyricsPanel(
                            track = track,
                            playbackState = playbackState,
                            progressFlow = progressFlow,
                            onSeekTo = onSeekTo,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Track Info + Playlist + Favorite
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = { onDownloadClick(track) },
                    modifier = Modifier.testTag("now_playing_download")
                ) {
                    if (isDownloading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Icon(
                            imageVector = if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                            contentDescription = stringResource(R.string.cd_download),
                            tint = if (isDownloaded) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                IconButton(
                    onClick = { onAddToPlaylist(track) },
                    modifier = Modifier.testTag("now_playing_add_playlist")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                        contentDescription = stringResource(R.string.add_to_playlist),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                IconButton(
                    onClick = { onToggleFavorite(track) },
                    modifier = Modifier.testTag("now_playing_favorite")
                ) {
                    Icon(
                        imageVector = if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        contentDescription = stringResource(R.string.cd_favorite),
                        tint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Inline Stream Error Banner with Retry
            playbackState.errorMessage?.let { err ->
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRetryStream) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Isolated Seek Bar + Timestamps so VideoPlayerSurface never recomposes on progress ticks
            NowPlayingSeekSection(
                progressFlow = progressFlow,
                fallbackDurationMs = playbackState.durationMs,
                durationText = track.durationText,
                onSeekTo = onSeekTo,
                onSeekBy = onSeekBy
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Transport Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onToggleShuffle,
                    modifier = Modifier.testTag("now_playing_shuffle")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shuffle,
                        contentDescription = stringResource(R.string.cd_shuffle),
                        tint = if (playbackState.shuffleEnabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                IconButton(
                    onClick = onSkipPrevious,
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("now_playing_prev")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = stringResource(R.string.cd_previous),
                        modifier = Modifier.size(36.dp)
                    )
                }

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    shadowElevation = 12.dp,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .bouncyClickable(scaleDown = 0.92f, onClick = onPlayPause)
                        .testTag("now_playing_play_pause")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (playbackState.isBuffering || playbackState.isResolvingStream) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(30.dp)
                            )
                        } else {
                            Icon(
                                imageVector = if (playbackState.isPlaying) {
                                    Icons.Rounded.Pause
                                } else {
                                    Icons.Rounded.PlayArrow
                                },
                                contentDescription = stringResource(
                                    if (playbackState.isPlaying) R.string.cd_pause else R.string.cd_play
                                ),
                                tint = Color.White,
                                modifier = Modifier.size(38.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onSkipNext,
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("now_playing_next")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.cd_next),
                        modifier = Modifier.size(36.dp)
                    )
                }

                IconButton(
                    onClick = onCycleRepeat,
                    modifier = Modifier.testTag("now_playing_repeat")
                ) {
                    Icon(
                        imageVector = if (playbackState.repeatMode == RepeatMode.ONE) {
                            Icons.Rounded.RepeatOne
                        } else {
                            Icons.Rounded.Repeat
                        },
                        contentDescription = stringResource(R.string.cd_repeat),
                        tint = if (playbackState.repeatMode != RepeatMode.OFF) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Mornye Bottom Utility Row: AutoMix | EQ | Up Next Queue
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (playbackState.autoMixEnabled) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(onClick = onToggleAutoMix)
                        .testTag("now_playing_automix_toggle")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = if (playbackState.autoMixEnabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (playbackState.autoMixEnabled) "AutoMix On" else "AutoMix Off",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (playbackState.autoMixEnabled) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(onClick = onStopAndClose)
                        .testTag("now_playing_stop_close")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.cd_stop_close),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Stop",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { showQueueSheet = true }
                        .testTag("now_playing_queue_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.QueueMusic,
                            contentDescription = stringResource(R.string.cd_queue),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "${stringResource(R.string.up_next)} (${playbackState.queue.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
    }

    if (showQueueSheet) {
        ModalBottomSheet(
            onDismissRequest = { showQueueSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "${stringResource(R.string.up_next)} (${playbackState.queue.size})",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = if (playbackState.autoMixEnabled) "AutoMix smooth transitions active" else "Standard playback order",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "AutoMix",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Switch(
                            checked = playbackState.autoMixEnabled,
                            onCheckedChange = { onToggleAutoMix() }
                        )
                    }
                }
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    itemsIndexed(playbackState.queue, key = { idx, item -> "q_${idx}_${item.id}" }) { index, item ->
                        val isCurrent = index == playbackState.currentIndex
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (isCurrent) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable { onPlayQueueIndex(index) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TrackArtwork(
                                url = item.thumbnailUrl,
                                contentDescription = item.title,
                                modifier = Modifier.size(46.dp),
                                cornerRadius = 11.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.artist,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isCurrent) {
                                AnimatedWaveBars(
                                    isPlaying = playbackState.isPlaying,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(end = 10.dp)
                                )
                            } else {
                                IconButton(onClick = { onRemoveQueueIndex(index) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = stringResource(R.string.delete),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun StagePillTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val bg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(220),
        label = "pill_bg"
    )
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = bg,
        modifier = Modifier
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onClick)
            .testTag(testTag)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
        )
    }
}

@Composable
private fun FullscreenSeekBarSection(
    progressFlow: StateFlow<PlaybackProgress>,
    fallbackDurationMs: Long,
    durationText: String?,
    onDraggingChanged: (Boolean) -> Unit,
    onSeekTo: (Long) -> Unit,
    onExitFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val playbackProgress by progressFlow.collectAsStateWithLifecycle()
    var isDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }

    val effectiveDurationMs = playbackProgress.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
    val duration = effectiveDurationMs.coerceAtLeast(1L)
    val sliderValue = if (isDragging) {
        dragPos
    } else {
        (playbackProgress.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }

    Column(modifier = modifier) {
        Slider(
            value = sliderValue,
            onValueChange = {
                isDragging = true
                dragPos = it
                onDraggingChanged(true)
            },
            onValueChangeFinished = {
                isDragging = false
                onDraggingChanged(false)
                onSeekTo((dragPos * duration).toLong())
            },
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.35f)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val displayedPos = if (isDragging) {
                (dragPos * duration).toLong()
            } else {
                playbackProgress.positionMs
            }
            Text(
                text = "${formatTimeMs(displayedPos)} / ${
                    if (effectiveDurationMs > 0L) formatTimeMs(effectiveDurationMs)
                    else durationText ?: "--:--"
                }",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White
            )
            IconButton(
                onClick = onExitFullscreen,
                modifier = Modifier.testTag("fullscreen_exit_bottom")
            ) {
                Icon(
                    imageVector = Icons.Rounded.FullscreenExit,
                    contentDescription = stringResource(R.string.cd_exit_fullscreen),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun NowPlayingSeekSection(
    progressFlow: StateFlow<PlaybackProgress>,
    fallbackDurationMs: Long,
    durationText: String?,
    onSeekTo: (Long) -> Unit,
    onSeekBy: (Long) -> Unit
) {
    val playbackProgress by progressFlow.collectAsStateWithLifecycle()
    var isDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }

    val effectiveDurationMs = playbackProgress.durationMs.takeIf { it > 0L } ?: fallbackDurationMs
    val duration = effectiveDurationMs.coerceAtLeast(1L)
    val sliderValue = if (isDragging) {
        dragPos
    } else {
        (playbackProgress.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }

    Slider(
        value = sliderValue,
        onValueChange = {
            isDragging = true
            dragPos = it
        },
        onValueChangeFinished = {
            isDragging = false
            onSeekTo((dragPos * duration).toLong())
        },
        colors = SliderDefaults.colors(
            thumbColor = MaterialTheme.colorScheme.primary,
            activeTrackColor = MaterialTheme.colorScheme.primary,
            inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("now_playing_slider")
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        val displayedPos = if (isDragging) {
            (dragPos * duration).toLong()
        } else {
            playbackProgress.positionMs
        }
        Text(
            text = formatTimeMs(displayedPos),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onSeekBy(-10_000L) }
                    .testTag("now_playing_rewind_10")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Replay10,
                        contentDescription = stringResource(R.string.cd_rewind_10),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = "-10s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onSeekBy(10_000L) }
                    .testTag("now_playing_forward_10")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "+10s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Icon(
                        imageVector = Icons.Rounded.Forward10,
                        contentDescription = stringResource(R.string.cd_forward_10),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Text(
            text = if (effectiveDurationMs > 0L) {
                formatTimeMs(effectiveDurationMs)
            } else {
                durationText ?: "--:--"
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LyricsPanel(
    track: Track,
    playbackState: PlaybackUiState,
    progressFlow: StateFlow<PlaybackProgress>,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val playbackProgress by progressFlow.collectAsStateWithLifecycle()
    val positionMs = playbackProgress.positionMs
    val context = LocalContext.current
    val lyrics = playbackState.lyrics
    val listState = rememberLazyListState()

    val activeLineIndex = remember(positionMs, lyrics.syncedLines) {
        lyrics.syncedLines.indexOfLast { it.timestampMs <= positionMs + 250L }
    }

    LaunchedEffect(activeLineIndex) {
        if (activeLineIndex >= 0 && lyrics.syncedLines.isNotEmpty()) {
            listState.animateScrollToItem((activeLineIndex - 2).coerceAtLeast(0))
        }
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.58f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = modifier
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                playbackState.isLyricsLoading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.lyrics_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                lyrics.syncedLines.isNotEmpty() -> {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 56.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        itemsIndexed(lyrics.syncedLines) { index, line ->
                            val isActive = index == activeLineIndex
                            val lineScale by animateFloatAsState(
                                targetValue = if (isActive) 1.03f else 0.97f,
                                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                label = "lyric_scale"
                            )
                            Text(
                                text = line.text,
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontSize = if (isActive) 22.sp else 17.sp,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.52f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        scaleX = lineScale
                                        scaleY = lineScale
                                    }
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSeekTo(line.timestampMs) }
                                    .padding(vertical = 4.dp)
                            )
                        }
                    }
                }

                !lyrics.plainLyrics.isNullOrBlank() -> {
                    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 56.dp)) {
                        item {
                            Text(
                                text = lyrics.plainLyrics,
                                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 28.sp),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                else -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Rounded.Lyrics,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = if (lyrics.instrumental) {
                                    stringResource(R.string.lyrics_instrumental)
                                } else {
                                    stringResource(R.string.lyrics_unavailable)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // Mornye Share Lyric Quote button
            if (lyrics.syncedLines.isNotEmpty() || !lyrics.plainLyrics.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            val excerpt = if (lyrics.syncedLines.isNotEmpty()) {
                                val start = (activeLineIndex).coerceAtLeast(0)
                                lyrics.syncedLines.drop(start).take(4).joinToString("\n") { it.text }
                            } else {
                                lyrics.plainLyrics.orEmpty().lines().take(5).joinToString("\n")
                            }
                            val shareText = "\"$excerpt\"\n— ${track.title} by ${track.artist}"
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, shareText)
                            }
                            context.startActivity(Intent.createChooser(intent, "Share lyrics"))
                        }
                        .testTag("lyrics_share_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = "Share lyrics",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Share Quote",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}
