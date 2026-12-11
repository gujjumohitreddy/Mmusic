package com.peecock.ymusic.ui.components

import android.graphics.Color as AndroidColor
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hd
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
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
    onVideoCandidateFailed: () -> Unit = {}
) {
    val context = LocalContext.current
    val useAmbientVideo = !usingWebEngine && !hasFullVideoStream && !ambientVideoUrl.isNullOrBlank()

    var attachedMainTexture by remember { mutableStateOf<TextureView?>(null) }
    var attachedAmbientTexture by remember { mutableStateOf<TextureView?>(null) }
    var attachedWebContainer by remember { mutableStateOf<FrameLayout?>(null) }

    var ambientVideoFailed by remember(ambientVideoUrl) { mutableStateOf(false) }
    var ambientRenderedFirstFrame by remember(ambientVideoUrl) { mutableStateOf(false) }
    var mainRenderedFirstFrame by remember(hasFullVideoStream) { mutableStateOf(false) }
    var videoAspectRatio by remember(ambientVideoUrl, hasFullVideoStream) { mutableFloatStateOf(16f / 9f) }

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

                val itemBuilder = MediaItem.Builder().setUri(ambientVideoUrl)
                if (ambientVideoUrl.contains(".m3u8", ignoreCase = true)) {
                    itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                }

                ExoPlayer.Builder(context.applicationContext)
                    .setMediaSourceFactory(mediaSourceFactory)
                    .build()
                    .apply {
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
            ambientPlayer?.removeListener(listener)
            attachedAmbientTexture?.let { texture ->
                runCatching { ambientPlayer?.clearVideoTextureView(texture) }
            }
            attachedAmbientTexture = null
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
            attachedMainTexture?.let { texture ->
                runCatching { exoPlayer.clearVideoTextureView(texture) }
            }
            attachedMainTexture = null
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

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(22.dp))
            .background(Color.Black)
            .testTag("video_player_surface"),
        contentAlignment = Alignment.Center
    ) {
        // Fallback artwork underneath while first video frame decodes
        TrackArtwork(
            url = thumbnailUrl,
            contentDescription = "Video thumbnail",
            cornerRadius = 22.dp,
            modifier = Modifier.fillMaxSize()
        )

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
                key(ambientVideoUrl) {
                    var boundPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
                    AndroidView(
                        factory = { ctx ->
                            AspectRatioFrameLayout(ctx).apply {
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                setAspectRatio(videoAspectRatio)
                                val tv = TextureView(ctx).apply {
                                    layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                }
                                addView(tv)
                                attachedAmbientTexture = tv
                                boundPlayer = ambientPlayer
                                ambientPlayer.setVideoTextureView(tv)
                            }
                        },
                        update = { container ->
                            container.setAspectRatio(videoAspectRatio)
                            val tv = container.getChildAt(0) as? TextureView
                            if (tv != null && (attachedAmbientTexture !== tv || boundPlayer !== ambientPlayer)) {
                                attachedAmbientTexture = tv
                                boundPlayer = ambientPlayer
                                ambientPlayer.setVideoTextureView(tv)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            hasFullVideoStream -> {
                AndroidView(
                    factory = { ctx ->
                        AspectRatioFrameLayout(ctx).apply {
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            setAspectRatio(videoAspectRatio)
                            val tv = TextureView(ctx).apply {
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            }
                            addView(tv)
                            attachedMainTexture = tv
                            exoPlayer.setVideoTextureView(tv)
                        }
                    },
                    update = { container ->
                        container.setAspectRatio(videoAspectRatio)
                        val tv = container.getChildAt(0) as? TextureView
                        if (tv != null && attachedMainTexture !== tv) {
                            attachedMainTexture = tv
                            exoPlayer.setVideoTextureView(tv)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Transparent tap layer to smoothly play/pause without leaving the app
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onTogglePlayPause)
        )

        // Resolution badge
        if (!resolutionLabel.isNullOrBlank()) {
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

        if (showLoadingSpinner) {
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
                modifier = Modifier.size(38.dp)
            )
        } else if (!isPlaying) {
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
