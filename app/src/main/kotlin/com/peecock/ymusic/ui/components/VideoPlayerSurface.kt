package com.peecock.ymusic.ui.components

import android.graphics.Color as AndroidColor
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Hd
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.peecock.ymusic.R
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.player.YouTubeWebPlayerController
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerSurface(
    exoPlayer: ExoPlayer,
    okHttpClient: OkHttpClient,
    webPlayerController: YouTubeWebPlayerController,
    usingWebEngine: Boolean,
    isPlaying: Boolean,
    isBuffering: Boolean,
    resolutionLabel: String?,
    thumbnailUrl: String,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    ambientVideoUrl: String? = null,
    hasFullVideoStream: Boolean = false,
    ambientVideoIsFullLength: Boolean = false,
    isResolvingVideo: Boolean = false,
    positionMs: Long = 0L,
    isFullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
    onSeekBy: ((Long) -> Unit)? = null,
    onVideoCandidateFailed: () -> Unit = {}
) {
    val context = LocalContext.current
    val useAmbientVideo = !usingWebEngine && !hasFullVideoStream && !ambientVideoUrl.isNullOrBlank()

    var attachedMainSurface by remember { mutableStateOf<SurfaceView?>(null) }
    var attachedAmbientSurface by remember { mutableStateOf<SurfaceView?>(null) }
    var attachedWebContainer by remember { mutableStateOf<FrameLayout?>(null) }

    var ambientVideoFailed by remember(ambientVideoUrl) { mutableStateOf(false) }
    var ambientRenderedFirstFrame by remember(ambientVideoUrl) { mutableStateOf(false) }
    var mainRenderedFirstFrame by remember(thumbnailUrl, hasFullVideoStream) {
        mutableStateOf(hasFullVideoStream && exoPlayer.videoSize.width > 0)
    }
    var videoAspectRatio by remember(ambientVideoUrl, hasFullVideoStream, thumbnailUrl) {
        val currentSize = exoPlayer.videoSize
        val initialRatio = if (hasFullVideoStream && currentSize.width > 0 && currentSize.height > 0) {
            (currentSize.width.toFloat() * currentSize.pixelWidthHeightRatio) / currentSize.height.toFloat()
        } else {
            16f / 9f
        }
        mutableFloatStateOf(initialRatio)
    }

    val ambientPlayer = remember(ambientVideoUrl, useAmbientVideo) {
        if (useAmbientVideo && !ambientVideoUrl.isNullOrBlank()) {
            runCatching {
                val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
                    .setUserAgent(VideoStreamClient.CHROME_UA)
                    .apply {
                        if (ambientVideoUrl.contains("dailymotion", ignoreCase = true) ||
                            ambientVideoUrl.contains("dmcdn", ignoreCase = true)
                        ) {
                            setDefaultRequestProperties(
                                mapOf("Referer" to "https://www.dailymotion.com/")
                            )
                        }
                    }
                val mediaSourceFactory = DefaultMediaSourceFactory(context.applicationContext)
                    .setDataSourceFactory(dataSourceFactory)
                val renderersFactory = DefaultRenderersFactory(context.applicationContext)
                    .setEnableDecoderFallback(true)

                val itemBuilder = MediaItem.Builder().setUri(ambientVideoUrl)
                if (ambientVideoUrl.contains(".m3u8", ignoreCase = true)) {
                    itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                }

                ExoPlayer.Builder(context.applicationContext, renderersFactory)
                    .setMediaSourceFactory(mediaSourceFactory)
                    .build()
                    .apply {
                        // Completely disable audio track decoding on ambient video so it NEVER mixes with main audio
                        trackSelectionParameters = trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                            .build()
                        volume = 0f
                        repeatMode = Player.REPEAT_MODE_ONE
                        videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                        setMediaItem(itemBuilder.build())
                        prepare()
                        playWhenReady = isPlaying
                    }
            }.getOrNull()
        } else {
            null
        }
    }

    LaunchedEffect(ambientPlayer, isPlaying) {
        ambientPlayer?.playWhenReady = isPlaying
    }

    // Keep ambient video drift-synced if ever active
    LaunchedEffect(ambientPlayer, positionMs, ambientVideoIsFullLength) {
        val player = ambientPlayer ?: return@LaunchedEffect
        if (!ambientVideoIsFullLength) return@LaunchedEffect
        val dur = player.duration
        if (dur > 10_000L && player.playbackState == Player.STATE_READY) {
            val target = positionMs % dur
            if (kotlin.math.abs(player.currentPosition - target) > 850L) {
                runCatching { player.seekTo(target) }
            }
        }
    }

    DisposableEffect(ambientPlayer) {
        var didInitialSync = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                ambientRenderedFirstFrame = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                        videoSize.height.toFloat()
                    if (ratio.isFinite() && ratio > 0.2f) {
                        videoAspectRatio = ratio
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && !didInitialSync && ambientVideoIsFullLength) {
                    didInitialSync = true
                    val dur = ambientPlayer?.duration ?: 0L
                    if (dur > 10_000L && positionMs > 1_500L) {
                        runCatching { ambientPlayer?.seekTo(positionMs % dur) }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                ambientVideoFailed = true
                onVideoCandidateFailed()
            }
        }
        ambientPlayer?.addListener(listener)
        onDispose {
            runCatching {
                ambientPlayer?.playWhenReady = false
                ambientPlayer?.pause()
                ambientPlayer?.removeListener(listener)
            }
            attachedAmbientSurface?.let { surface ->
                runCatching { ambientPlayer?.clearVideoSurfaceView(surface) }
            }
            attachedAmbientSurface = null
            runCatching { ambientPlayer?.release() }
        }
    }

    DisposableEffect(exoPlayer, usingWebEngine, useAmbientVideo) {
        val mainListener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                mainRenderedFirstFrame = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (!useAmbientVideo && videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                        videoSize.height.toFloat()
                    if (ratio.isFinite() && ratio > 0.2f) {
                        videoAspectRatio = ratio
                    }
                }
            }
        }
        exoPlayer.addListener(mainListener)
        onDispose {
            exoPlayer.removeListener(mainListener)
            attachedMainSurface?.let { surface ->
                runCatching { exoPlayer.clearVideoSurfaceView(surface) }
            }
            attachedMainSurface = null
            attachedWebContainer?.let { container ->
                webPlayerController.detachVisibleVideoContainer(container)
            }
            attachedWebContainer = null
        }
    }

    val showLoadingSpinner = isBuffering ||
        isResolvingVideo ||
        (isPlaying && useAmbientVideo && ambientPlayer != null && !ambientRenderedFirstFrame && !ambientVideoFailed) ||
        (isPlaying && !usingWebEngine && hasFullVideoStream && !mainRenderedFirstFrame)

    val showArtworkOverlay = when {
        usingWebEngine -> false
        useAmbientVideo && ambientPlayer != null && !ambientVideoFailed -> !ambientRenderedFirstFrame
        hasFullVideoStream -> !mainRenderedFirstFrame
        else -> true
    }

    val containerShape = if (isFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(22.dp)
    val sizeModifier = if (isFullscreen) {
        modifier.fillMaxSize()
    } else {
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
    }

    Box(
        modifier = sizeModifier
            .clip(containerShape)
            .background(Color.Black)
            .testTag(if (isFullscreen) "video_player_fullscreen_surface" else "video_player_surface"),
        contentAlignment = Alignment.Center
    ) {
        when {
            usingWebEngine -> {
                AndroidView(
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            setBackgroundColor(AndroidColor.BLACK)
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            attachedWebContainer = this
                            webPlayerController.attachVisibleVideoContainer(this)
                        }
                    },
                    update = { container ->
                        if (attachedWebContainer !== container) {
                            attachedWebContainer = container
                            webPlayerController.attachVisibleVideoContainer(container)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            useAmbientVideo && ambientPlayer != null && !ambientVideoFailed -> {
                key(ambientVideoUrl, isFullscreen) {
                    var boundPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
                    AndroidView(
                        factory = { ctx ->
                            AspectRatioFrameLayout(ctx).apply {
                                resizeMode = if (isFullscreen) {
                                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                                } else {
                                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                }
                                setAspectRatio(videoAspectRatio)
                                // SurfaceView bypasses OpenGL TextureView EGL_PROTECTED_CONTENT queries
                                // and renders smoothly via direct BufferQueue overlays.
                                val sv = SurfaceView(ctx).apply {
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                }
                                addView(sv)
                                attachedAmbientSurface = sv
                                boundPlayer = ambientPlayer
                                ambientPlayer.setVideoSurfaceView(sv)
                            }
                        },
                        update = { container ->
                            container.resizeMode = if (isFullscreen) {
                                AspectRatioFrameLayout.RESIZE_MODE_FIT
                            } else {
                                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            }
                            container.setAspectRatio(videoAspectRatio)
                            val sv = container.getChildAt(0) as? SurfaceView
                            if (sv != null && (attachedAmbientSurface !== sv || boundPlayer !== ambientPlayer)) {
                                attachedAmbientSurface = sv
                                boundPlayer = ambientPlayer
                                ambientPlayer.setVideoSurfaceView(sv)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            hasFullVideoStream -> {
                key(isFullscreen) {
                    AndroidView(
                        factory = { ctx ->
                            AspectRatioFrameLayout(ctx).apply {
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                setAspectRatio(videoAspectRatio)
                                // SurfaceView avoids TextureView EGL_emulation attribute errors and
                                // gives hardware-overlay 60fps video playback on real Android devices.
                                val sv = SurfaceView(ctx).apply {
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                }
                                addView(sv)
                                attachedMainSurface = sv
                                exoPlayer.setVideoSurfaceView(sv)
                            }
                        },
                        update = { container ->
                            container.setAspectRatio(videoAspectRatio)
                            val sv = container.getChildAt(0) as? SurfaceView
                            if (sv != null && attachedMainSurface !== sv) {
                                attachedMainSurface = sv
                                exoPlayer.setVideoSurfaceView(sv)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        // Cover SurfaceView with crisp artwork only until the first decoded video frame renders
        if (showArtworkOverlay) {
            TrackArtwork(
                url = thumbnailUrl,
                contentDescription = "Video thumbnail",
                cornerRadius = if (isFullscreen) 0.dp else 22.dp,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Transparent gesture layer: single tap toggles play/pause (or overlay in fullscreen);
        // double-tap left/right rewinds or forwards 10 seconds
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(onTogglePlayPause, onSeekBy) {
                    detectTapGestures(
                        onTap = { onTogglePlayPause() },
                        onDoubleTap = { offset ->
                            if (onSeekBy != null) {
                                if (offset.x < size.width / 2f) {
                                    onSeekBy(-10_000L)
                                } else {
                                    onSeekBy(10_000L)
                                }
                            }
                        }
                    )
                }
        )

        // Resolution badge (hidden in fullscreen when parent renders its own HUD)
        if (!isFullscreen && !resolutionLabel.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color.Black.copy(alpha = 0.65f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Hd,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = resolutionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White
                    )
                }
            }
        }

        // Fullscreen toggle button (48dp touch target) in inline video view
        if (!isFullscreen && onToggleFullscreen != null) {
            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.62f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
            ) {
                IconButton(
                    onClick = onToggleFullscreen,
                    modifier = Modifier.testTag("video_fullscreen_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = stringResource(R.string.cd_fullscreen),
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }

        if (showLoadingSpinner) {
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
                modifier = Modifier.size(38.dp)
            )
        } else if (!isPlaying && !isFullscreen) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = Color.Black.copy(alpha = 0.6f),
                modifier = Modifier.size(56.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
        }
    }
}
