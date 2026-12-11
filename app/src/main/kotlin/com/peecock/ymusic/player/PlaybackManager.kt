package com.peecock.ymusic.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.DownloadMediaType
import com.peecock.ymusic.data.model.DownloadedMedia
import com.peecock.ymusic.data.model.LyricsResult
import com.peecock.ymusic.data.model.PlaybackMode
import com.peecock.ymusic.data.model.RepeatMode
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.Track
import com.peecock.ymusic.data.remote.YouTubeMusicClient
import com.peecock.ymusic.data.repository.MusicRepository
import java.io.File
import com.peecock.ymusic.service.PlayerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

data class PlaybackProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isResolvingStream: Boolean = false,
    val usingWebEngine: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val shuffleEnabled: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val audioQuality: AudioQuality = AudioQuality.AUTO,
    val playbackMode: PlaybackMode = PlaybackMode.AUDIO,
    val defaultPlaybackMode: PlaybackMode = PlaybackMode.AUDIO,
    val autoMixEnabled: Boolean = true,
    val crossfadeSeconds: Int = 4,
    val audioCodecLabel: String? = null,
    val videoResolutionLabel: String? = null,
    val hasVideoStream: Boolean = false,
    val hasFullVideoStream: Boolean = false,
    val ambientVideoUrl: String? = null,
    val fallbackVideoUrls: List<String> = emptyList(),
    val ambientVideoIsFullLength: Boolean = false,
    val isResolvingVideo: Boolean = false,
    val sleepTimerRemainingMs: Long? = null,
    val lyrics: LyricsResult = LyricsResult(),
    val isLyricsLoading: Boolean = false,
    val errorMessage: String? = null
)

@OptIn(UnstableApi::class)
class PlaybackManager(
    private val context: Context,
    val exoPlayer: ExoPlayer,
    val okHttpClient: OkHttpClient,
    private val repository: MusicRepository,
    val equalizerEngine: EqualizerEngine = EqualizerEngine(),
    val webPlayerController: YouTubeWebPlayerController = YouTubeWebPlayerController(context)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(PlaybackProgress())
    val progress: StateFlow<PlaybackProgress> = _progress.asStateFlow()

    val equalizerState: StateFlow<EqualizerUiState> = equalizerEngine.state

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var resolveJob: Job? = null
    private var videoLookupJob: Job? = null
    private var lyricsJob: Job? = null
    private var progressJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var fadeInJob: Job? = null
    private var embedRecoveryJob: Job? = null
    private var bufferingWatchdogJob: Job? = null
    private var prefetchJob: Job? = null

    private var activeStream: ResolvedMediaStream? = null
    private var failedClientsForTrack = mutableSetOf<String>()
    private var blockedWebVideoIds = mutableSetOf<String>()
    private var usedDirectWatchForTrack = false
    private var autoMixTriggeredForTrackId: String? = null
    private var prefetchedForTrackId: String? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (_state.value.usingWebEngine) return
            _state.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                equalizerEngine.attachToAudioSession(exoPlayer.audioSessionId)
                startProgressTicker()
            } else {
                stopProgressTicker()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (_state.value.usingWebEngine) return
            val duration = exoPlayer.duration.takeIf { it > 0L }
                ?: _state.value.currentTrack?.durationMs
                ?: 0L
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    _state.update { it.copy(isBuffering = true, durationMs = duration) }
                    _progress.update { it.copy(durationMs = duration) }
                    scheduleExoBufferingWatchdog()
                }
                Player.STATE_READY -> {
                    cancelExoBufferingWatchdog()
                    equalizerEngine.attachToAudioSession(exoPlayer.audioSessionId)
                    _state.update {
                        it.copy(
                            isBuffering = false,
                            isResolvingStream = false,
                            durationMs = duration,
                            errorMessage = null
                        )
                    }
                    _progress.update { it.copy(durationMs = duration) }
                    scheduleNextTrackPrefetch()
                }
                Player.STATE_ENDED -> {
                    cancelExoBufferingWatchdog()
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                    handleTrackEnded()
                }
                Player.STATE_IDLE -> {
                    cancelExoBufferingWatchdog()
                    _state.update { it.copy(isBuffering = false) }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (_state.value.usingWebEngine) return
            cancelExoBufferingWatchdog()
            failoverCurrentExoSource()
        }
    }

    private fun failoverCurrentExoSource() {
        val track = _state.value.currentTrack ?: return
        val currentSource = activeStream?.sourceClient
        if (currentSource != null) {
            failedClientsForTrack.add(currentSource)
            repository.invalidateStreamCache(track.id)
        }
        val resumePos = _progress.value.positionMs.coerceAtLeast(0L)
        // Retry up to 5 alternate verified native sources (NewPipeExtractor / Mornye HiFi / YouTube / Invidious / Piped / JioSaavn / Dailymotion / PeerTube / Vimeo / SoundCloud / Bandcamp / Audius / Archive)
        if (failedClientsForTrack.size <= 5) {
            startPlaybackForTrack(
                track = track,
                resumePositionMs = resumePos,
                resetFailures = false,
                fadeIn = false
            )
            return
        }
        // Final seamless fallback to built-in direct YouTube Audio & HD Video WebView engine
        startWebEnginePlayback(
            track = track,
            resumePositionMs = resumePos,
            fadeIn = false
        )
    }

    private fun scheduleExoBufferingWatchdog() {
        bufferingWatchdogJob?.cancel()
        val trackId = _state.value.currentTrack?.id ?: return
        val startPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        bufferingWatchdogJob = scope.launch {
            delay(5_000L)
            val ui = _state.value
            if (!ui.usingWebEngine &&
                ui.currentTrack?.id == trackId &&
                exoPlayer.playWhenReady &&
                exoPlayer.playbackState == Player.STATE_BUFFERING &&
                exoPlayer.currentPosition <= startPos + 250L
            ) {
                failoverCurrentExoSource()
            }
        }
    }

    private fun cancelExoBufferingWatchdog() {
        bufferingWatchdogJob?.cancel()
        bufferingWatchdogJob = null
    }

    private fun scheduleNextTrackPrefetch() {
        val ui = _state.value
        val currentTrackId = ui.currentTrack?.id ?: return
        if (prefetchedForTrackId == currentTrackId) return
        val nextTrack = ui.queue.getOrNull(ui.currentIndex + 1) ?: return
        prefetchedForTrackId = currentTrackId
        val quality = ui.audioQuality
        val preferVideo = ui.playbackMode == PlaybackMode.VIDEO
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            delay(1_200L)
            runCatching {
                repository.prefetchMediaStream(
                    track = nextTrack,
                    quality = quality,
                    preferFullVideo = preferVideo
                )
            }
        }
    }

    private val webListener = object : YouTubeWebPlayerController.Listener {
        override fun onReady() {
            if (!_state.value.usingWebEngine) return
            _state.update {
                it.copy(
                    isResolvingStream = false,
                    errorMessage = null
                )
            }
        }

        override fun onStateChanged(isPlaying: Boolean, isBuffering: Boolean) {
            if (!_state.value.usingWebEngine) return
            _state.update {
                it.copy(
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    isResolvingStream = false,
                    errorMessage = null
                )
            }
            if (isPlaying) {
                scheduleNextTrackPrefetch()
            }
        }

        override fun onProgress(positionMs: Long, durationMs: Long) {
            if (!_state.value.usingWebEngine) return
            val effectiveDur = durationMs.takeIf { it > 0L }
                ?: _state.value.currentTrack?.durationMs
                ?: _progress.value.durationMs
            _progress.value = PlaybackProgress(positionMs = positionMs, durationMs = effectiveDur)
            evaluateAutoMix(positionMs, effectiveDur, isWebEngine = true)
        }

        override fun onEnded() {
            if (!_state.value.usingWebEngine) return
            _state.update { it.copy(isPlaying = false, isBuffering = false) }
            handleTrackEnded()
        }

        override fun onEmbedBlocked(videoId: String, errorCode: Int) {
            if (!_state.value.usingWebEngine) return
            val track = _state.value.currentTrack ?: return
            blockedWebVideoIds.add(videoId)

            embedRecoveryJob?.cancel()
            embedRecoveryJob = scope.launch {
                // Immediately switch to direct mobile YouTube watch for the EXACT track.id
                // (never search for random alternate uploads that mismatch the video or delay startup)
                if (!usedDirectWatchForTrack && _state.value.currentTrack?.id == track.id) {
                    usedDirectWatchForTrack = true
                    webPlayerController.loadDirectMobileWatch(
                        videoId = track.id,
                        startPositionMs = _progress.value.positionMs
                    )
                    return@launch
                }

                if (_state.value.currentTrack?.id == track.id) {
                    _state.update {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            isResolvingStream = false,
                            errorMessage = "Playback restricted for this upload. Tap Retry or try another track."
                        )
                    }
                }
            }
        }
    }

    init {
        exoPlayer.addListener(playerListener)
        webPlayerController.setListener(webListener)
    }

    fun ensureServiceSessionBound() {
        if (controllerFuture != null) return
        runCatching {
            val token = SessionToken(context, ComponentName(context, PlayerService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            controllerFuture = future
            future.addListener(
                { runCatching { future.get() } },
                ContextCompat.getMainExecutor(context)
            )
        }
    }

    fun playTrack(
        track: Track,
        queue: List<Track> = listOf(track),
        preferredMode: PlaybackMode? = null
    ) {
        val effectiveQueue = if (queue.any { it.id == track.id }) queue else listOf(track) + queue
        val index = effectiveQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        val targetMode = preferredMode ?: if (track.isVideo) PlaybackMode.VIDEO else _state.value.defaultPlaybackMode

        autoMixTriggeredForTrackId = null
        _progress.value = PlaybackProgress(positionMs = 0L, durationMs = track.durationMs)
        _state.update {
            it.copy(
                currentTrack = track,
                queue = effectiveQueue,
                currentIndex = index,
                positionMs = 0L,
                durationMs = track.durationMs,
                playbackMode = targetMode,
                isResolvingStream = true,
                isBuffering = true,
                audioCodecLabel = null,
                videoResolutionLabel = null,
                hasVideoStream = false,
                hasFullVideoStream = false,
                ambientVideoUrl = null,
                fallbackVideoUrls = emptyList(),
                ambientVideoIsFullLength = false,
                isResolvingVideo = targetMode == PlaybackMode.VIDEO,
                errorMessage = null
            )
        }
        startPlaybackForTrack(track, resumePositionMs = 0L, resetFailures = true)

        if (effectiveQueue.size == 1) {
            scope.launch {
                val related = repository.fetchRelatedTracks(track.id)
                if (related.isNotEmpty()) {
                    _state.update { current ->
                        if (current.currentTrack?.id == track.id && current.queue.size == 1) {
                            current.copy(queue = current.queue + related)
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    fun playDownloadedMedia(item: DownloadedMedia) {
        val localFile = File(item.filePath)
        val track = item.toTrack()
        if (!localFile.exists() || localFile.length() == 0L) {
            playTrack(
                track = track,
                queue = listOf(track),
                preferredMode = if (item.mediaType == DownloadMediaType.VIDEO) PlaybackMode.VIDEO else PlaybackMode.AUDIO
            )
            return
        }

        ensureServiceSessionBound()
        resolveJob?.cancel()
        videoLookupJob?.cancel()
        embedRecoveryJob?.cancel()
        failedClientsForTrack.clear()
        blockedWebVideoIds.clear()
        usedDirectWatchForTrack = false
        autoMixTriggeredForTrackId = null
        webPlayerController.stopAndMute()

        val isVideoFile = item.mediaType == DownloadMediaType.VIDEO
        val targetMode = if (isVideoFile) PlaybackMode.VIDEO else PlaybackMode.AUDIO
        val fileUri = Uri.fromFile(localFile).toString()
        val localStream = ResolvedMediaStream(
            audioUrl = fileUri,
            muxedVideoUrl = if (isVideoFile) fileUri else null,
            audioCodecLabel = "Offline • ${item.formatLabel}",
            videoResolutionLabel = if (isVideoFile) item.formatLabel else null,
            sourceClient = "LOCAL_DOWNLOAD"
        )
        activeStream = localStream
        _progress.value = PlaybackProgress(positionMs = 0L, durationMs = track.durationMs)
        _state.update {
            it.copy(
                currentTrack = track,
                queue = listOf(track),
                currentIndex = 0,
                positionMs = 0L,
                durationMs = track.durationMs,
                playbackMode = targetMode,
                usingWebEngine = false,
                isResolvingStream = false,
                isBuffering = true,
                audioCodecLabel = localStream.audioCodecLabel,
                videoResolutionLabel = localStream.videoResolutionLabel,
                hasVideoStream = isVideoFile,
                hasFullVideoStream = isVideoFile,
                ambientVideoUrl = null,
                fallbackVideoUrls = emptyList(),
                ambientVideoIsFullLength = false,
                isResolvingVideo = false,
                errorMessage = null
            )
        }
        loadLyricsForTrack(track)
        scope.launch { runCatching { repository.recordPlayback(track) } }
        prepareMediaSource(
            track = track,
            stream = localStream,
            mode = targetMode,
            seekPositionMs = 0L,
            playImmediately = true,
            fadeIn = false
        )
    }

    fun playQueueAt(index: Int, fadeIn: Boolean = false) {
        val currentQueue = _state.value.queue
        if (index !in currentQueue.indices) return
        val track = currentQueue[index]
        autoMixTriggeredForTrackId = null
        _progress.value = PlaybackProgress(positionMs = 0L, durationMs = track.durationMs)
        _state.update {
            it.copy(
                currentTrack = track,
                currentIndex = index,
                positionMs = 0L,
                durationMs = track.durationMs,
                isResolvingStream = true,
                isBuffering = true,
                audioCodecLabel = null,
                videoResolutionLabel = null,
                hasVideoStream = false,
                hasFullVideoStream = false,
                ambientVideoUrl = null,
                fallbackVideoUrls = emptyList(),
                ambientVideoIsFullLength = false,
                isResolvingVideo = _state.value.playbackMode == PlaybackMode.VIDEO,
                errorMessage = null
            )
        }
        startPlaybackForTrack(track, resumePositionMs = 0L, resetFailures = true, fadeIn = fadeIn)
    }

    fun setPlaybackMode(mode: PlaybackMode) {
        if (_state.value.playbackMode == mode) return
        val ui = _state.value
        _state.update { it.copy(playbackMode = mode) }

        // Web engine already streams both exact audio & HD video continuously with zero reload
        if (ui.usingWebEngine) return

        val track = ui.currentTrack ?: return
        val stream = activeStream
        val savedPosition = exoPlayer.currentPosition.coerceAtLeast(0L)
        val wasPlaying = exoPlayer.isPlaying || exoPlayer.playWhenReady

        // Switching Audio -> Video when current stream is audio-only (e.g. JioSaavn):
        // Resolve the EXACT synchronized video+audio stream for track.id at savedPosition
        // instead of attaching a separate unsynced video clip.
        if (mode == PlaybackMode.VIDEO && (stream == null || !stream.hasFullVideo)) {
            _state.update {
                it.copy(
                    isResolvingVideo = true,
                    isBuffering = true,
                    ambientVideoUrl = null,
                    fallbackVideoUrls = emptyList(),
                    ambientVideoIsFullLength = false
                )
            }
            startPlaybackForTrack(
                track = track,
                resumePositionMs = savedPosition,
                resetFailures = false,
                fadeIn = false
            )
            return
        }

        if (stream != null) {
            prepareMediaSource(
                track = track,
                stream = stream,
                mode = mode,
                seekPositionMs = savedPosition,
                playImmediately = wasPlaying
            )
        }
    }

    fun advanceToNextVideoCandidate() {
        val current = _state.value
        val nextUrl = current.fallbackVideoUrls.firstOrNull()
        val remaining = current.fallbackVideoUrls.drop(1)
        if (nextUrl != null) {
            activeStream = activeStream?.copy(
                ambientVideoUrl = nextUrl,
                fallbackVideoUrls = remaining,
                ambientVideoIsFullLength = false
            )
            _state.update {
                it.copy(
                    ambientVideoUrl = nextUrl,
                    fallbackVideoUrls = remaining,
                    ambientVideoIsFullLength = false,
                    hasVideoStream = true,
                    videoResolutionLabel = "HD Video"
                )
            }
        } else {
            _state.update {
                it.copy(
                    ambientVideoUrl = null,
                    fallbackVideoUrls = emptyList(),
                    hasVideoStream = it.hasFullVideoStream
                )
            }
        }
    }

    fun setDefaultPlaybackMode(mode: PlaybackMode) {
        _state.update { it.copy(defaultPlaybackMode = mode) }
    }

    fun toggleAutoMix() {
        _state.update { it.copy(autoMixEnabled = !it.autoMixEnabled) }
    }

    fun setCrossfadeSeconds(seconds: Int) {
        _state.update {
            it.copy(
                crossfadeSeconds = seconds.coerceIn(0, 10),
                autoMixEnabled = seconds > 0
            )
        }
    }

    fun addToQueue(track: Track) {
        val current = _state.value
        if (current.currentTrack == null) {
            playTrack(track)
            return
        }
        if (current.queue.none { it.id == track.id }) {
            _state.update { it.copy(queue = it.queue + track) }
        }
    }

    fun removeFromQueue(index: Int) {
        val current = _state.value
        if (index !in current.queue.indices || index == current.currentIndex) return
        val updated = current.queue.toMutableList().apply { removeAt(index) }
        val newIndex = if (index < current.currentIndex) current.currentIndex - 1 else current.currentIndex
        _state.update { it.copy(queue = updated, currentIndex = newIndex) }
    }

    fun startRadio(seedTrack: Track) {
        playTrack(seedTrack, listOf(seedTrack))
    }

    fun togglePlayPause() {
        val ui = _state.value
        val currentTrack = ui.currentTrack ?: return
        ensureServiceSessionBound()

        if (ui.usingWebEngine) {
            if (ui.isPlaying) {
                webPlayerController.pause()
                _state.update { it.copy(isPlaying = false) }
            } else {
                webPlayerController.setVolume(1f)
                webPlayerController.play()
                _state.update { it.copy(isPlaying = true) }
            }
            return
        }

        if (exoPlayer.playbackState == Player.STATE_IDLE || exoPlayer.mediaItemCount == 0) {
            startPlaybackForTrack(currentTrack, resumePositionMs = _progress.value.positionMs, resetFailures = true)
        } else if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else {
            exoPlayer.volume = 1f
            exoPlayer.play()
        }
    }

    fun skipNext(fadeIn: Boolean = false) {
        val current = _state.value
        if (current.queue.isEmpty()) return
        val nextIndex = if (current.shuffleEnabled && current.queue.size > 1) {
            val candidates = current.queue.indices.filter { it != current.currentIndex }
            candidates.random()
        } else {
            val candidate = current.currentIndex + 1
            if (candidate < current.queue.size) {
                candidate
            } else if (current.repeatMode == RepeatMode.ALL) {
                0
            } else {
                return
            }
        }
        playQueueAt(nextIndex, fadeIn = fadeIn)
    }

    fun skipPrevious() {
        val current = _state.value
        val activePos = if (current.usingWebEngine) _progress.value.positionMs else exoPlayer.currentPosition
        if (activePos > 3_500L) {
            seekTo(0L)
            return
        }
        val prevIndex = current.currentIndex - 1
        if (prevIndex >= 0) {
            playQueueAt(prevIndex)
        } else if (current.repeatMode == RepeatMode.ALL && current.queue.isNotEmpty()) {
            playQueueAt(current.queue.lastIndex)
        } else {
            seekTo(0L)
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        if (_state.value.usingWebEngine) {
            webPlayerController.seekTo(clamped)
        } else {
            exoPlayer.seekTo(clamped)
        }
        _progress.update { it.copy(positionMs = clamped) }
    }

    fun seekBy(deltaMs: Long) {
        val current = _state.value
        val activePos = if (current.usingWebEngine) _progress.value.positionMs else exoPlayer.currentPosition.coerceAtLeast(0L)
        val maxDur = _progress.value.durationMs.takeIf { it > 0L }
            ?: current.durationMs.takeIf { it > 0L }
            ?: exoPlayer.duration.takeIf { it > 0L }
            ?: Long.MAX_VALUE
        val target = (activePos + deltaMs).coerceIn(0L, maxDur)
        seekTo(target)
    }

    fun stopAndDismiss() {
        stopProgressTicker()
        cancelExoBufferingWatchdog()
        sleepTimerJob?.cancel()
        resolveJob?.cancel()
        videoLookupJob?.cancel()
        lyricsJob?.cancel()
        fadeInJob?.cancel()
        embedRecoveryJob?.cancel()
        prefetchJob?.cancel()
        activeStream = null
        autoMixTriggeredForTrackId = null
        prefetchedForTrackId = null
        failedClientsForTrack.clear()
        blockedWebVideoIds.clear()
        usedDirectWatchForTrack = false
        webPlayerController.stopAndMute()
        runCatching {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        _progress.value = PlaybackProgress()
        _state.update { prev ->
            PlaybackUiState(
                audioQuality = prev.audioQuality,
                defaultPlaybackMode = prev.defaultPlaybackMode,
                autoMixEnabled = prev.autoMixEnabled,
                crossfadeSeconds = prev.crossfadeSeconds,
                playbackSpeed = prev.playbackSpeed
            )
        }
    }

    fun toggleShuffle() {
        _state.update { it.copy(shuffleEnabled = !it.shuffleEnabled) }
    }

    fun cycleRepeatMode() {
        _state.update {
            val next = when (it.repeatMode) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            }
            it.copy(repeatMode = next)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        exoPlayer.playbackParameters = PlaybackParameters(clamped)
        webPlayerController.setPlaybackSpeed(clamped)
        _state.update { it.copy(playbackSpeed = clamped) }
    }

    fun setAudioQuality(quality: AudioQuality) {
        _state.update { it.copy(audioQuality = quality) }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null || minutes <= 0) {
            _state.update { it.copy(sleepTimerRemainingMs = null) }
            return
        }
        val endTime = System.currentTimeMillis() + minutes * 60_000L
        _state.update { it.copy(sleepTimerRemainingMs = minutes * 60_000L) }
        sleepTimerJob = scope.launch {
            while (isActive) {
                val remaining = (endTime - System.currentTimeMillis()).coerceAtLeast(0L)
                _state.update { it.copy(sleepTimerRemainingMs = remaining) }
                if (remaining <= 0L) {
                    if (_state.value.usingWebEngine) {
                        webPlayerController.pause()
                    } else {
                        exoPlayer.pause()
                    }
                    _state.update { it.copy(isPlaying = false, sleepTimerRemainingMs = null) }
                    break
                }
                delay(1_000L)
            }
        }
    }

    fun retryCurrentTrack() {
        val track = _state.value.currentTrack ?: return
        repository.invalidateStreamCache(track.id)
        _state.update { it.copy(errorMessage = null, isResolvingStream = true, isBuffering = true) }
        startPlaybackForTrack(track, resumePositionMs = _progress.value.positionMs, resetFailures = true)
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private fun handleTrackEnded() {
        val current = _state.value
        when {
            current.repeatMode == RepeatMode.ONE -> {
                if (current.usingWebEngine) {
                    webPlayerController.seekTo(0L)
                    webPlayerController.setVolume(1f)
                    webPlayerController.play()
                } else {
                    exoPlayer.seekTo(0L)
                    exoPlayer.volume = 1f
                    exoPlayer.play()
                }
            }
            current.shuffleEnabled && current.queue.size > 1 -> skipNext()
            current.currentIndex + 1 < current.queue.size -> playQueueAt(current.currentIndex + 1)
            current.repeatMode == RepeatMode.ALL && current.queue.isNotEmpty() -> playQueueAt(0)
        }
    }

    private fun startPlaybackForTrack(
        track: Track,
        resumePositionMs: Long,
        resetFailures: Boolean,
        fadeIn: Boolean = false
    ) {
        ensureServiceSessionBound()
        cancelExoBufferingWatchdog()
        resolveJob?.cancel()
        videoLookupJob?.cancel()
        embedRecoveryJob?.cancel()
        fadeInJob?.cancel()
        // Immediately silence both playback engines so two songs can NEVER mix or overlap
        webPlayerController.stopAndMute()
        runCatching {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
        }
        if (resetFailures) {
            failedClientsForTrack.clear()
            blockedWebVideoIds.clear()
            usedDirectWatchForTrack = false
            loadLyricsForTrack(track)
            scope.launch {
                runCatching { repository.recordPlayback(track) }
            }
        }

        resolveJob = scope.launch {
            val quality = _state.value.audioQuality
            val preferFullVideo = _state.value.playbackMode == PlaybackMode.VIDEO

            // Prefer saved offline file when available for instant zero-buffering playback
            if ("LOCAL_DOWNLOAD" !in failedClientsForTrack) {
                val localDownload = runCatching {
                    repository.findLocalDownloadForTrack(track.id, preferVideo = preferFullVideo)
                }.getOrNull()
                if (localDownload != null) {
                    val file = File(localDownload.filePath)
                    if (file.exists() && file.length() > 0L) {
                        val isVideoFile = localDownload.mediaType == DownloadMediaType.VIDEO
                        val fileUri = Uri.fromFile(file).toString()
                        val localStream = ResolvedMediaStream(
                            audioUrl = fileUri,
                            muxedVideoUrl = if (isVideoFile) fileUri else null,
                            audioCodecLabel = "Offline • ${localDownload.formatLabel}",
                            videoResolutionLabel = if (isVideoFile) localDownload.formatLabel else null,
                            sourceClient = "LOCAL_DOWNLOAD"
                        )
                        webPlayerController.stopAndMute()
                        activeStream = localStream
                        _state.update {
                            it.copy(
                                usingWebEngine = false,
                                audioCodecLabel = localStream.audioCodecLabel,
                                videoResolutionLabel = localStream.videoResolutionLabel,
                                hasVideoStream = isVideoFile,
                                hasFullVideoStream = isVideoFile,
                                ambientVideoUrl = null,
                                fallbackVideoUrls = emptyList(),
                                ambientVideoIsFullLength = false,
                                isResolvingVideo = false,
                                errorMessage = null
                            )
                        }
                        prepareMediaSource(
                            track = track,
                            stream = localStream,
                            mode = if (isVideoFile && preferFullVideo) PlaybackMode.VIDEO else PlaybackMode.AUDIO,
                            seekPositionMs = resumePositionMs,
                            playImmediately = true,
                            fadeIn = fadeIn
                        )
                        return@launch
                    }
                }
            }

            val streamResult = repository.resolveMediaStream(
                track = track,
                quality = quality,
                preferFullVideo = preferFullVideo,
                skipClients = failedClientsForTrack.toSet()
            )
            streamResult.onSuccess { stream ->
                // Stop web engine before handing off to native ExoPlayer
                webPlayerController.stopAndMute()
                activeStream = stream
                _state.update {
                    it.copy(
                        usingWebEngine = false,
                        audioCodecLabel = stream.audioCodecLabel,
                        videoResolutionLabel = stream.videoResolutionLabel,
                        hasVideoStream = stream.hasVideo,
                        hasFullVideoStream = stream.hasFullVideo,
                        ambientVideoUrl = stream.ambientVideoUrl,
                        fallbackVideoUrls = stream.fallbackVideoUrls,
                        ambientVideoIsFullLength = stream.ambientVideoIsFullLength,
                        isResolvingVideo = false,
                        errorMessage = null
                    )
                }
                prepareMediaSource(
                    track = track,
                    stream = stream,
                    mode = _state.value.playbackMode,
                    seekPositionMs = resumePositionMs,
                    playImmediately = true,
                    fadeIn = fadeIn
                )
            }.onFailure {
                // Direct JioSaavn & YouTube streams unavailable:
                // seamlessly start the built-in YouTube Audio & HD Video WebView Engine
                startWebEnginePlayback(
                    track = track,
                    resumePositionMs = resumePositionMs,
                    fadeIn = fadeIn
                )
            }
        }
    }

    private fun resolveVideoForCurrentTrack(track: Track, preferredVlink: String?) {
        videoLookupJob?.cancel()
        _state.update { it.copy(isResolvingVideo = true) }
        videoLookupJob = scope.launch {
            val candidates = runCatching {
                repository.resolveVideoCandidatesForTrack(track, preferredVlink)
            }.getOrDefault(emptyList())

            if (_state.value.currentTrack?.id != track.id) return@launch

            val primary = candidates.firstOrNull()
            val fallbacks = candidates.drop(1).map { it.url }
            if (primary != null) {
                activeStream = activeStream?.copy(
                    ambientVideoUrl = primary.url,
                    fallbackVideoUrls = fallbacks,
                    ambientVideoIsFullLength = primary.isFullLength,
                    videoResolutionLabel = primary.resolutionLabel
                )
                _state.update {
                    it.copy(
                        ambientVideoUrl = primary.url,
                        fallbackVideoUrls = fallbacks,
                        ambientVideoIsFullLength = primary.isFullLength,
                        hasVideoStream = true,
                        videoResolutionLabel = primary.resolutionLabel,
                        isResolvingVideo = false
                    )
                }
            } else {
                _state.update { it.copy(isResolvingVideo = false) }
            }
        }
    }

    private fun startWebEnginePlayback(
        track: Track,
        resumePositionMs: Long,
        fadeIn: Boolean
    ) {
        stopProgressTicker()
        runCatching {
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
        }
        activeStream = null
        val initialVol = if (fadeIn && _state.value.autoMixEnabled) 18 else 100

        _state.update {
            it.copy(
                usingWebEngine = true,
                isResolvingStream = false,
                isResolvingVideo = false,
                isBuffering = true,
                hasVideoStream = true,
                hasFullVideoStream = true,
                ambientVideoUrl = null,
                fallbackVideoUrls = emptyList(),
                ambientVideoIsFullLength = false,
                audioCodecLabel = "YouTube Hi-Fi Stream",
                videoResolutionLabel = "HD",
                errorMessage = null
            )
        }

        webPlayerController.loadVideo(
            videoId = track.id,
            startPositionMs = resumePositionMs,
            playbackSpeed = _state.value.playbackSpeed,
            volumePercent = initialVol
        )

        if (fadeIn && _state.value.autoMixEnabled) {
            startVolumeFadeIn(isWebEngine = true)
        } else {
            fadeInJob?.cancel()
            webPlayerController.setVolume(1f)
        }
    }

    private fun prepareMediaSource(
        track: Track,
        stream: ResolvedMediaStream,
        mode: PlaybackMode,
        seekPositionMs: Long,
        playImmediately: Boolean,
        fadeIn: Boolean = false
    ) {
        val ua = stream.userAgent ?: YouTubeMusicClient.ANDROID_VR_USER_AGENT
        val httpDataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(ua)
            .apply {
                when (stream.sourceClient) {
                    "DAILYMOTION" -> setDefaultRequestProperties(mapOf("Referer" to "https://www.dailymotion.com/"))
                    "VIMEO" -> setDefaultRequestProperties(mapOf("Referer" to "https://vimeo.com/"))
                }
            }
        val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(dataSourceFactory)

        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setArtworkUri(Uri.parse(track.thumbnailUrl))
            .build()

        fun buildItem(id: String, uri: String): MediaItem {
            val builder = MediaItem.Builder()
                .setMediaId(id)
                .setUri(uri)
                .setMediaMetadata(metadata)
            if (uri.contains(".m3u8", ignoreCase = true)) {
                builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            }
            return builder.build()
        }

        val quality = _state.value.audioQuality
        val mediaSource = when (mode) {
            PlaybackMode.VIDEO -> {
                when {
                    // Single adaptive HLS manifest scales seamlessly up to HD/4K with single-socket frame-accurate A/V sync
                    !stream.hlsManifestUrl.isNullOrBlank() -> {
                        mediaSourceFactory.createMediaSource(buildItem(track.id, stream.hlsManifestUrl))
                    }
                    // Single muxed progressive MP4 in Auto/Data-Saver starts in <1s with locked A/V sync
                    quality != AudioQuality.HIGH && !stream.muxedVideoUrl.isNullOrBlank() -> {
                        mediaSourceFactory.createMediaSource(buildItem(track.id, stream.muxedVideoUrl))
                    }
                    !stream.videoUrl.isNullOrBlank() && stream.audioUrl != stream.videoUrl -> {
                        val videoItem = buildItem("${track.id}_v", stream.videoUrl)
                        val audioItem = buildItem("${track.id}_a", stream.audioUrl)
                        MergingMediaSource(
                            /* adjustPeriodTimeOffsets = */ true,
                            /* clipDurations = */ true,
                            mediaSourceFactory.createMediaSource(videoItem),
                            mediaSourceFactory.createMediaSource(audioItem)
                        )
                    }
                    !stream.muxedVideoUrl.isNullOrBlank() -> {
                        mediaSourceFactory.createMediaSource(buildItem(track.id, stream.muxedVideoUrl))
                    }
                    else -> {
                        mediaSourceFactory.createMediaSource(buildItem(track.id, stream.audioUrl))
                    }
                }
            }
            PlaybackMode.AUDIO -> {
                mediaSourceFactory.createMediaSource(buildItem(track.id, stream.audioUrl))
            }
        }

        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.playbackParameters = PlaybackParameters(_state.value.playbackSpeed)
        if (seekPositionMs > 0L) {
            exoPlayer.seekTo(seekPositionMs)
        }
        exoPlayer.prepare()
        if (fadeIn && _state.value.autoMixEnabled) {
            startVolumeFadeIn(isWebEngine = false)
        } else {
            fadeInJob?.cancel()
            exoPlayer.volume = 1f
        }
        exoPlayer.playWhenReady = playImmediately
    }

    private fun startVolumeFadeIn(isWebEngine: Boolean) {
        fadeInJob?.cancel()
        if (isWebEngine) {
            webPlayerController.setVolume(0.18f)
        } else {
            exoPlayer.volume = 0.15f
        }
        fadeInJob = scope.launch {
            val steps = 16
            for (i in 1..steps) {
                val vol = (0.15f + (0.85f * i / steps)).coerceIn(0f, 1f)
                if (isWebEngine) {
                    webPlayerController.setVolume(vol)
                } else {
                    exoPlayer.volume = vol
                }
                delay(120L)
            }
            if (isWebEngine) {
                webPlayerController.setVolume(1f)
            } else {
                exoPlayer.volume = 1f
            }
        }
    }

    private fun loadLyricsForTrack(track: Track) {
        lyricsJob?.cancel()
        _state.update { it.copy(lyrics = LyricsResult(), isLyricsLoading = true) }
        lyricsJob = scope.launch {
            val result = runCatching { repository.fetchLyrics(track) }.getOrDefault(LyricsResult())
            if (_state.value.currentTrack?.id == track.id) {
                _state.update { it.copy(lyrics = result, isLyricsLoading = false) }
            }
        }
    }

    private fun evaluateAutoMix(pos: Long, dur: Long, isWebEngine: Boolean) {
        val ui = _state.value
        // Never crossfade/mix during video playback so video tracks stay clean and isolated
        if (ui.playbackMode == PlaybackMode.VIDEO) return
        val crossfadeMs = ui.crossfadeSeconds * 1000L
        val hasNextTrack = ui.queue.size > 1 &&
            (ui.currentIndex + 1 < ui.queue.size || ui.repeatMode == RepeatMode.ALL || ui.shuffleEnabled)
        if (ui.autoMixEnabled && crossfadeMs > 0 && hasNextTrack && dur > crossfadeMs + 5_000L && ui.repeatMode != RepeatMode.ONE) {
            val remaining = dur - pos
            if (remaining in 1L..crossfadeMs) {
                val factor = (remaining.toFloat() / crossfadeMs.toFloat()).coerceIn(0.12f, 1f)
                if (isWebEngine) {
                    webPlayerController.setVolume(factor)
                } else {
                    exoPlayer.volume = factor
                }
                if (remaining <= 700L && autoMixTriggeredForTrackId != ui.currentTrack?.id) {
                    autoMixTriggeredForTrackId = ui.currentTrack?.id
                    skipNext(fadeIn = true)
                }
            } else if (fadeInJob?.isActive != true) {
                if (!isWebEngine && exoPlayer.volume < 0.99f) {
                    exoPlayer.volume = 1f
                }
            }
        }
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                if (_state.value.usingWebEngine) break
                val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                val dur = exoPlayer.duration.takeIf { it > 0L }
                    ?: _progress.value.durationMs.takeIf { it > 0L }
                    ?: _state.value.durationMs
                _progress.value = PlaybackProgress(positionMs = pos, durationMs = dur)
                evaluateAutoMix(pos, dur, isWebEngine = false)
                delay(350L)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }

    fun release() {
        stopProgressTicker()
        cancelExoBufferingWatchdog()
        sleepTimerJob?.cancel()
        resolveJob?.cancel()
        videoLookupJob?.cancel()
        lyricsJob?.cancel()
        fadeInJob?.cancel()
        embedRecoveryJob?.cancel()
        prefetchJob?.cancel()
        exoPlayer.removeListener(playerListener)
        webPlayerController.setListener(null)
        webPlayerController.release()
        equalizerEngine.release()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }
}
