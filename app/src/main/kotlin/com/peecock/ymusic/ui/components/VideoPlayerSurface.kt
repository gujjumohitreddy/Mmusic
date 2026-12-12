package com.peecock.ymusic.ui.components

import android.graphics.Color as AndroidColor
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import com.peecock.ymusic.R
import com.peecock.ymusic.player.YouTubeWebPlayerController

/**
 * Clean, rock-solid single-ExoPlayer video surface for MohiMusic.
 *
 * Uses a single ExoPlayer instance bound directly to a TextureView (or SurfaceView on
 * software emulators) inside an AspectRatioFrameLayout—eliminating dual-player decoder
 * contention, surface Z-order glitches, and black-screen flashes.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerSurface(
    exoPlayer: ExoPlayer,
    webPlayerController: YouTubeWebPlayerController,
    usingWebEngine: Boolean,
    isPlaying: Boolean,
    isBuffering: Boolean,
    resolutionLabel: String?,
    thumbnailUrl: String,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    hasFullVideoStream: Boolean = false,
    isResolvingVideo: Boolean = false,
    isFullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
    onSeekBy: ((Long) -> Unit)? = null
) {
    val useSurfaceViewFallback = remember { YouTubeWebPlayerController.isSoftwareEmulator() }

    var attachedMainView by remember { mutableStateOf<View?>(null) }
    var attachedWebContainer by remember { mutableStateOf<FrameLayout?>(null) }
    var mainRenderedFirstFrame by remember(thumbnailUrl, hasFullVideoStream) {
        mutableStateOf(hasFullVideoStream && exoPlayer.videoSize.width > 0)
    }
    var videoAspectRatio by remember(hasFullVideoStream, thumbnailUrl) {
        val currentSize = exoPlayer.videoSize
        val initialRatio = if (hasFullVideoStream && currentSize.width > 0 && currentSize.height > 0) {
            (currentSize.width.toFloat() * currentSize.pixelWidthHeightRatio) / currentSize.height.toFloat()
        } else {
            16f / 9f
        }
        mutableFloatStateOf(initialRatio)
    }

    DisposableEffect(exoPlayer, usingWebEngine) {
        val mainListener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                mainRenderedFirstFrame = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                        videoSize.height.toFloat()
                    if (ratio.isFinite() && ratio > 0.2f) {
                        videoAspectRatio = ratio
                    }
                    mainRenderedFirstFrame = true
                }
            }
        }
        exoPlayer.addListener(mainListener)
        onDispose {
            exoPlayer.removeListener(mainListener)
            detachVideoView(exoPlayer, attachedMainView)
            attachedMainView = null
            attachedWebContainer?.let { container ->
                webPlayerController.detachVisibleVideoContainer(container)
            }
            attachedWebContainer = null
        }
    }

    val showLoadingSpinner = isBuffering ||
        isResolvingVideo ||
        (isPlaying && !usingWebEngine && hasFullVideoStream && !mainRenderedFirstFrame)

    val showArtworkOverlay = when {
        usingWebEngine -> false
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

            hasFullVideoStream -> {
                AndroidView(
                    factory = { ctx ->
                        AspectRatioFrameLayout(ctx).apply {
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            setAspectRatio(videoAspectRatio)
                            tag = videoAspectRatio
                            val videoView = createVideoOutputView(ctx, useSurfaceViewFallback)
                            addView(videoView)
                            attachedMainView = videoView
                            attachVideoView(exoPlayer, videoView)
                        }
                    },
                    update = { container ->
                        val lastRatio = container.tag as? Float
                        if (lastRatio == null || kotlin.math.abs(lastRatio - videoAspectRatio) > 0.01f) {
                            container.setAspectRatio(videoAspectRatio)
                            container.tag = videoAspectRatio
                        }
                        val videoView = container.getChildAt(0)
                        if (videoView != null && attachedMainView !== videoView) {
                            attachedMainView = videoView
                            attachVideoView(exoPlayer, videoView)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (showArtworkOverlay) {
            TrackArtwork(
                url = thumbnailUrl,
                contentDescription = stringResource(R.string.cd_album_art),
                cornerRadius = if (isFullscreen) 0.dp else 22.dp,
                modifier = Modifier.fillMaxSize()
            )
        }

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

private fun createVideoOutputView(
    ctx: android.content.Context,
    useSurfaceView: Boolean
): View {
    val lp = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )
    return if (useSurfaceView) {
        SurfaceView(ctx).apply { layoutParams = lp }
    } else {
        TextureView(ctx).apply {
            isOpaque = true
            layoutParams = lp
        }
    }
}

private fun attachVideoView(player: ExoPlayer, view: View) {
    when (view) {
        is TextureView -> player.setVideoTextureView(view)
        is SurfaceView -> player.setVideoSurfaceView(view)
    }
}

private fun detachVideoView(player: ExoPlayer?, view: View?) {
    if (player == null || view == null) return
    runCatching {
        when (view) {
            is TextureView -> player.clearVideoTextureView(view)
            is SurfaceView -> player.clearVideoSurfaceView(view)
        }
    }
}
