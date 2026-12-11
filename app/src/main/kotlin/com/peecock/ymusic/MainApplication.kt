package com.peecock.ymusic

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import android.content.Context
import com.peecock.ymusic.data.download.MediaDownloadManager
import com.peecock.ymusic.data.local.YMusicDatabase
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import com.peecock.ymusic.data.repository.MusicRepository
import com.peecock.ymusic.player.EqualizerEngine
import com.peecock.ymusic.player.PlaybackManager
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class MainApplication : Application() {

    val database: YMusicDatabase by lazy {
        YMusicDatabase.getInstance(this)
    }

    val mediaOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val exoPlayer: ExoPlayer by lazy {
        buildExoPlayer()
    }

    val videoStreamClient: VideoStreamClient by lazy {
        VideoStreamClient()
    }

    val newPipeStreamClient: NewPipeStreamClient by lazy {
        NewPipeStreamClient(mediaOkHttpClient)
    }

    val mornyeProvidersClient: MornyeProvidersClient by lazy {
        val prefs = getSharedPreferences("mornye_ymusic_prefs", Context.MODE_PRIVATE)
        MornyeProvidersClient(
            customHifiEndpointProvider = { prefs.getString("custom_hifi_endpoint", null) },
            customQobuzEndpointProvider = { prefs.getString("custom_qobuz_endpoint", null) }
        )
    }

    val repository: MusicRepository by lazy {
        MusicRepository(
            dao = database.libraryDao(),
            youtubeClient = YouTubeMusicClient(),
            lyricsClient = LyricsClient(),
            jioSaavnClient = JioSaavnClient(videoStreamClient),
            videoStreamClient = videoStreamClient,
            newPipeClient = newPipeStreamClient,
            mornyeProvidersClient = mornyeProvidersClient
        )
    }

    val downloadManager: MediaDownloadManager by lazy {
        MediaDownloadManager(
            context = this,
            okHttpClient = mediaOkHttpClient,
            repository = repository
        )
    }

    val equalizerEngine: EqualizerEngine by lazy {
        EqualizerEngine()
    }

    val playbackManager: PlaybackManager by lazy {
        PlaybackManager(
            context = this,
            exoPlayer = exoPlayer,
            okHttpClient = mediaOkHttpClient,
            repository = repository,
            equalizerEngine = equalizerEngine
        )
    }

    @OptIn(UnstableApi::class)
    private fun buildExoPlayer(): ExoPlayer {
        val dataSourceFactory = OkHttpDataSource.Factory(mediaOkHttpClient)
            .setUserAgent(YouTubeMusicClient.ANDROID_VR_USER_AGENT)
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 12_000,
                /* maxBufferMs = */ 45_000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        return ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            .build()
    }
}
