package com.peecock.ymusic

import android.app.Application
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.peecock.ymusic.data.download.MediaDownloadManager
import com.peecock.ymusic.data.local.ProviderPreferences
import com.peecock.ymusic.data.local.YMusicDatabase
import com.peecock.ymusic.data.remote.GitHubMediaClients
import com.peecock.ymusic.data.remote.JioSaavnClient
import com.peecock.ymusic.data.remote.LyricsClient
import com.peecock.ymusic.data.remote.MornyeProvidersClient
import com.peecock.ymusic.data.remote.MornyeRegistryClient
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import com.peecock.ymusic.data.remote.OpenYouTubeClients
import com.peecock.ymusic.data.remote.VideoStreamClient
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import com.peecock.ymusic.data.repository.MusicRepository
import com.peecock.ymusic.player.EqualizerEngine
import com.peecock.ymusic.player.PlaybackManager
import com.peecock.ymusic.player.YouTubeWebPlayerController
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class MainApplication : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { mediaOkHttpClient }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.22)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "artwork_cache"))
                    .maxSizeBytes(80L * 1024L * 1024L)
                    .build()
            }
            .allowHardware(!YouTubeWebPlayerController.isSoftwareEmulator())
            .respectCacheHeaders(false)
            .crossfade(false)
            .build()
    }

    val database: YMusicDatabase by lazy {
        YMusicDatabase.getInstance(this)
    }

    val providerPreferences: ProviderPreferences by lazy {
        ProviderPreferences(this)
    }

    val mediaOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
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

    val openYouTubeClients: OpenYouTubeClients by lazy {
        OpenYouTubeClients(mediaOkHttpClient)
    }

    val gitHubMediaClients: GitHubMediaClients by lazy {
        GitHubMediaClients(mediaOkHttpClient)
    }

    val mornyeProvidersClient: MornyeProvidersClient by lazy {
        MornyeProvidersClient(
            customHifiEndpointProvider = { providerPreferences.customHifiEndpoint.value },
            customQobuzEndpointProvider = { providerPreferences.customQobuzEndpoint.value }
        )
    }

    val mornyeRegistryClient: MornyeRegistryClient by lazy {
        MornyeRegistryClient(mediaOkHttpClient)
    }

    val repository: MusicRepository by lazy {
        MusicRepository(
            dao = database.libraryDao(),
            youtubeClient = YouTubeMusicClient(),
            lyricsClient = LyricsClient(),
            jioSaavnClient = JioSaavnClient(videoStreamClient),
            videoStreamClient = videoStreamClient,
            newPipeClient = newPipeStreamClient,
            openYouTubeClients = openYouTubeClients,
            gitHubMediaClients = gitHubMediaClients,
            mornyeProvidersClient = mornyeProvidersClient,
            enabledProvidersProvider = { providerPreferences.enabledProviderIds.value }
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
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 20_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_200,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setBackBuffer(10_000, true)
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
