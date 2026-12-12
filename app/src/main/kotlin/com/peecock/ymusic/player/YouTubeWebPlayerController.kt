package com.peecock.ymusic.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.peecock.ymusic.data.remote.NewPipeStreamClient
import java.lang.ref.WeakReference

/**
 * Persistent built-in YouTube WebView Engine providing reliable Audio + HD Video playback
 * whenever direct InnerTube / Piped / Invidious stream URLs are cipher-locked or IP-restricted.
 *
 * Designed strictly to avoid Main-Thread stalls / ANRs:
 *  - Lazily instantiated only when playback actually needs the WebView engine.
 *  - Uses software layer on headless/software-emulated GPUs so Chromium never hangs opening
 *    missing DRM rendernodes.
 *  - Deduplicates host/container attachments so Compose recompositions never spam the Looper.
 *  - Polls playback progress at a lightweight 1s cadence.
 */
class YouTubeWebPlayerController(
    private val context: Context
) {
    interface Listener {
        fun onReady()
        fun onStateChanged(isPlaying: Boolean, isBuffering: Boolean)
        fun onProgress(positionMs: Long, durationMs: Long)
        fun onEnded()
        fun onEmbedBlocked(videoId: String, errorCode: Int)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: Listener? = null

    private var webView: WebView? = null
    private var activityContextRef: WeakReference<Context>? = null
    private var hiddenHostRef: WeakReference<FrameLayout>? = null
    private var visibleHostRef: WeakReference<FrameLayout>? = null

    private var isIframePageLoaded = false
    private var isPlayerReady = false
    private var isDirectWatchMode = false
    private var isStopped = true
    private var isUserPaused = false

    private var currentVideoId: String? = null
    private var pendingVideoId: String? = null
    private var pendingSeekSeconds: Double = 0.0
    private var pendingPlaybackRate: Float = 1.0f
    private var pendingVolumePercent: Int = 100
    private var lastReportedPlaying = false
    private var lastReportedBuffering = false
    private var hasStartedPlayingCurrentLoad = false

    private val playbackWatchdog = Runnable {
        if (isStopped) return@Runnable
        val vid = currentVideoId ?: return@Runnable
        if (!hasStartedPlayingCurrentLoad) {
            if (!isDirectWatchMode) {
                listener?.onEmbedBlocked(vid, WATCHDOG_TIMEOUT_ERROR)
            } else {
                // Single gentle nudge if initial playback hasn't started yet; never loop.
                injectDirectWatchBridge()
                if (!isUserPaused) {
                    evalJs("if(window.__mmusicForcePlay){window.__mmusicForcePlay();}")
                }
                listener?.onStateChanged(isPlaying = lastReportedPlaying, isBuffering = false)
            }
        }
    }

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun attachHiddenHost(host: FrameLayout) {
        if (hiddenHostRef?.get() === host) return
        activityContextRef = WeakReference(host.context)
        hiddenHostRef = WeakReference(host)
        val wv = webView ?: return
        mainHandler.post {
            val visibleHost = visibleHostRef?.get()
            if (visibleHost == null || !visibleHost.isAttachedToWindow) {
                reparentWebView(wv, host)
            }
        }
    }

    fun attachVisibleVideoContainer(container: FrameLayout) {
        if (visibleHostRef?.get() === container && webView?.parent === container) return
        activityContextRef = WeakReference(container.context)
        visibleHostRef = WeakReference(container)
        mainHandler.post {
            if (visibleHostRef?.get() !== container) return@post
            val wv = webView ?: if (currentVideoId != null) ensureWebView() else null
            if (wv != null && wv.parent !== container) {
                reparentWebView(wv, container)
                wv.requestLayout()
            }
        }
    }

    fun detachVisibleVideoContainer(container: FrameLayout) {
        // If another container (e.g., fullscreen video surface) has already taken ownership,
        // NEVER rip the WebView away from it.
        if (visibleHostRef?.get() !== container) return
        visibleHostRef = null
        val wv = webView ?: return
        mainHandler.post {
            val activeVisible = visibleHostRef?.get()
            if (activeVisible != null && activeVisible !== container && activeVisible.isAttachedToWindow) {
                return@post
            }
            val hiddenHost = hiddenHostRef?.get()
            if (hiddenHost != null) {
                reparentWebView(wv, hiddenHost)
            } else if (wv.parent === container) {
                container.removeView(wv)
            }
        }
    }

    fun loadVideo(
        videoId: String,
        startPositionMs: Long = 0L,
        playbackSpeed: Float = 1.0f,
        volumePercent: Int = 100
    ) {
        // Load YouTube mobile watch directly so label-restricted Indian & global songs
        // never hit iframe Error 150/153 embed blocks or stall on an extra round-trip.
        pendingPlaybackRate = playbackSpeed.coerceIn(0.5f, 2.0f)
        pendingVolumePercent = volumePercent.coerceIn(0, 100)
        loadDirectMobileWatch(videoId = videoId, startPositionMs = startPositionMs)
    }

    fun loadDirectMobileWatch(videoId: String, startPositionMs: Long = 0L) {
        mainHandler.post {
            cancelWatchdog()
            val wv = ensureWebView() ?: return@post
            wv.onResume()
            isStopped = false
            isUserPaused = false
            currentVideoId = videoId
            pendingVideoId = videoId
            pendingSeekSeconds = (startPositionMs.coerceAtLeast(0L)) / 1000.0
            isDirectWatchMode = true
            isIframePageLoaded = false
            isPlayerReady = false
            lastReportedPlaying = false
            lastReportedBuffering = true
            hasStartedPlayingCurrentLoad = false

            scheduleWatchdog()

            val startSec = (startPositionMs / 1000L).coerceAtLeast(0L)
            val url = if (startSec > 0L) {
                "https://m.youtube.com/watch?v=$videoId&t=${startSec}s"
            } else {
                "https://m.youtube.com/watch?v=$videoId"
            }
            wv.loadUrl(url)
        }
    }

    fun play() {
        mainHandler.post {
            isUserPaused = false
            val wv = webView ?: return@post
            wv.onResume()
            if (isDirectWatchMode) {
                evalJs(
                    "window.__mmusicStopped=false; window.__mmusicUserPaused=false; " +
                        "if(window.__mmusicForcePlay){window.__mmusicForcePlay();} " +
                        "else { var v=document.querySelector('video'); if(v){v.muted=false; v.play().catch(function(){});} }"
                )
            } else if (isPlayerReady) {
                evalJs("window.mmusicPlay();")
            } else {
                pendingVideoId?.let {
                    loadVideo(it, (pendingSeekSeconds * 1000).toLong(), pendingPlaybackRate, pendingVolumePercent)
                }
            }
        }
    }

    fun pause() {
        mainHandler.post {
            cancelWatchdog()
            isUserPaused = true
            if (webView == null) return@post
            if (isDirectWatchMode) {
                evalJs("window.__mmusicUserPaused=true; var v=document.querySelector('video'); if(v){v.pause();}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicPause();")
            }
        }
    }

    fun stopAndMute() {
        mainHandler.post {
            cancelWatchdog()
            isStopped = true
            isUserPaused = true
            currentVideoId = null
            pendingVideoId = null
            lastReportedPlaying = false
            lastReportedBuffering = false
            hasStartedPlayingCurrentLoad = false
            val wv = webView ?: return@post
            if (isDirectWatchMode) {
                evalJs("window.__mmusicStopped=true; window.__mmusicUserPaused=true; if(window.__mmusicTimer){clearInterval(window.__mmusicTimer); window.__mmusicTimer=null;} var v=document.querySelector('video'); if(v){v.muted=true; v.pause(); v.src='';}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicStop();")
            }
            // Fully unload page so no delayed YouTube ready/autoplay callback can leak audio
            isIframePageLoaded = false
            isPlayerReady = false
            isDirectWatchMode = false
            runCatching {
                wv.stopLoading()
                wv.loadUrl("about:blank")
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mainHandler.post {
            val sec = (positionMs.coerceAtLeast(0L)) / 1000.0
            pendingSeekSeconds = sec
            if (webView == null) return@post
            if (isDirectWatchMode) {
                evalJs("var v=document.querySelector('video'); if(v){v.currentTime=$sec;}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicSeek($sec);")
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        mainHandler.post {
            val clamped = speed.coerceIn(0.5f, 2.0f)
            pendingPlaybackRate = clamped
            if (webView == null) return@post
            if (isDirectWatchMode) {
                evalJs("var v=document.querySelector('video'); if(v){v.playbackRate=$clamped;}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicSetRate($clamped);")
            }
        }
    }

    fun setVolume(volumeFraction: Float) {
        mainHandler.post {
            val pct = (volumeFraction.coerceIn(0f, 1f) * 100f).toInt()
            pendingVolumePercent = pct
            if (webView == null) return@post
            if (isDirectWatchMode) {
                val vol = volumeFraction.coerceIn(0f, 1f)
                evalJs("var v=document.querySelector('video'); if(v){v.volume=$vol; v.muted=false;}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicSetVolume($pct);")
            }
        }
    }

    fun release() {
        mainHandler.post {
            cancelWatchdog()
            destroyWebViewInternal()
        }
    }

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(playbackWatchdog)
        mainHandler.postDelayed(playbackWatchdog, WATCHDOG_DELAY_MS)
    }

    private fun cancelWatchdog() {
        mainHandler.removeCallbacks(playbackWatchdog)
    }

    private fun destroyWebViewInternal() {
        val wv = webView ?: return
        webView = null
        isIframePageLoaded = false
        isPlayerReady = false
        isDirectWatchMode = false
        hasStartedPlayingCurrentLoad = false
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.removeJavascriptInterface(BRIDGE_NAME)
            wv.destroy()
        }
    }


    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView? {
        webView?.let { return it }
        return runCatching {
            val hostCtx = activityContextRef?.get() ?: context.applicationContext
            val wv = WebView(hostCtx).apply {
                setBackgroundColor(Color.BLACK)
                overScrollMode = View.OVER_SCROLL_NEVER
                isFocusable = false
                isFocusableInTouchMode = false
                if (isSoftwareEmulator()) {
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    loadsImagesAutomatically = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    userAgentString = MOBILE_CHROME_UA
                }
                val webViewInstance = this
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(webViewInstance, true)
                    // Pre-seed YouTube consent cookies so mobile web never stalls on an invisible GDPR gate
                    NewPipeStreamClient.YOUTUBE_CONSENT_COOKIE.split(";").forEach { cookie ->
                        val trimmed = cookie.trim()
                        if (trimmed.isNotEmpty()) {
                            setCookie("https://m.youtube.com", "$trimmed; Domain=.youtube.com; Path=/")
                            setCookie("https://www.youtube.com", "$trimmed; Domain=.youtube.com; Path=/")
                        }
                    }
                    flush()
                }
                addJavascriptInterface(AndroidJsBridge(), BRIDGE_NAME)
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val scheme = request?.url?.scheme?.lowercase()
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        super.onPageCommitVisible(view, url)
                        if (!isStopped && isDirectWatchMode && url?.contains("youtube.com/watch") == true) {
                            injectDirectWatchBridge()
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (!isStopped && isDirectWatchMode && url?.contains("youtube.com/watch") == true) {
                            injectDirectWatchBridge()
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        val resumeId = currentVideoId
                        val resumeMs = (pendingSeekSeconds * 1000.0).toLong()
                        destroyWebViewInternal()
                        if (resumeId != null) {
                            mainHandler.postDelayed({
                                loadDirectMobileWatch(resumeId, resumeMs)
                            }, 500L)
                        }
                        return true
                    }
                }
            }
            webView = wv
            val targetHost = visibleHostRef?.get()?.takeIf { it.isAttachedToWindow }
                ?: hiddenHostRef?.get()
            if (targetHost != null) {
                reparentWebView(wv, targetHost)
            }
            wv
        }.getOrNull()
    }

    private fun reparentWebView(wv: WebView, target: FrameLayout) {
        val currentParent = wv.parent as? ViewGroup
        if (currentParent === target) return
        val wasActivelyPlaying = !isStopped && !isUserPaused && lastReportedPlaying && currentVideoId != null
        currentParent?.removeView(wv)
        target.removeAllViews()
        target.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        // Only resume once if the video was genuinely playing before container transition
        if (wasActivelyPlaying) {
            wv.onResume()
            mainHandler.postDelayed({
                if (!isStopped && !isUserPaused && webView === wv) {
                    evalJs("if(window.__mmusicForcePlay){window.__mmusicForcePlay();}")
                }
            }, 220L)
        }
    }

    private fun evalJs(script: String) {
        webView?.evaluateJavascript(script, null)
    }

    private fun injectDirectWatchBridge() {
        val rate = pendingPlaybackRate
        val vol = (pendingVolumePercent / 100f).coerceIn(0f, 1f)
        val initialSeekSec = pendingSeekSeconds
        val js = """
            (function() {
              if (window.__mmusicDirectInstalled) return;
              window.__mmusicDirectInstalled = true;
              window.__mmusicStopped = false;
              window.__mmusicUserPaused = false;
              var didInitialSeek = false;
              var autoPlayAttempts = 0;
              var hasEverPlayed = false;
              var lastSentState = -1;
              var lastSentTimeMs = -1;
              var pauseDebounceTimer = null;
              try {
                Object.defineProperty(document, 'hidden', { configurable: true, get: function() { return false; } });
                Object.defineProperty(document, 'visibilityState', { configurable: true, get: function() { return 'visible'; } });
                document.addEventListener('visibilitychange', function(e) { e.stopImmediatePropagation(); }, true);
              } catch (e) {}
              try {
                var style = document.createElement('style');
                style.textContent = 'ytm-mobile-topbar-renderer, ytm-pivot-bar-renderer, .related-chips-slot-wrapper, ytm-item-section-renderer, .slim-video-metadata-header, ytm-mealbar-promo-renderer, ytm-consent-bump-v2-renderer, tp-yt-iron-overlay-backdrop, .ytp-pause-overlay, .player-controls-content { display:none !important; } body, html { background:#000 !important; margin:0 !important; overflow:hidden !important; } .player-container, #player-container-id { position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; z-index:9999 !important; background:#000 !important; } video { width:100vw !important; height:100vh !important; object-fit:contain !important; }';
                (document.head || document.documentElement).appendChild(style);
              } catch (e) {}

              function emitState(code) {
                if (window.__mmusicStopped || lastSentState === code) return;
                lastSentState = code;
                try { $BRIDGE_NAME.onStateChange(code); } catch (e) {}
              }

              function safePlayVideo(v) {
                if (!v || window.__mmusicStopped || window.__mmusicUserPaused) return;
                try {
                  v.playbackRate = $rate;
                  v.volume = $vol;
                  v.muted = false;
                  var p = v.play();
                  if (p && typeof p.catch === 'function') {
                    p.catch(function() {
                      // Do NOT loop mute/unmute retries; wait for explicit user tap if policy blocks autoplay
                    });
                  }
                } catch (e) {}
              }

              window.__mmusicForcePlay = function() {
                window.__mmusicStopped = false;
                window.__mmusicUserPaused = false;
                var v = document.querySelector('video');
                if (v && v.paused) {
                  safePlayVideo(v);
                }
              };

              var attachedVideo = null;
              function hookVideo() {
                if (window.__mmusicStopped) {
                  var sv = document.querySelector('video');
                  if (sv) { sv.muted = true; sv.pause(); }
                  return;
                }
                // Dismiss skippable ad button only; never click playback or mute toggle buttons
                var skipAd = document.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern');
                if (skipAd && skipAd.offsetParent !== null) { try { skipAd.click(); } catch(e) {} }

                var v = document.querySelector('video');
                if (!v) return;

                if (attachedVideo !== v) {
                  attachedVideo = v;
                  v.setAttribute('playsinline', '');
                  v.setAttribute('webkit-playsinline', '');
                  v.playbackRate = $rate;
                  v.volume = $vol;
                  v.addEventListener('playing', function() {
                    if (pauseDebounceTimer) { clearTimeout(pauseDebounceTimer); pauseDebounceTimer = null; }
                    hasEverPlayed = true;
                    emitState(1);
                  });
                  v.addEventListener('pause', function() {
                    if (window.__mmusicStopped) return;
                    if (pauseDebounceTimer) clearTimeout(pauseDebounceTimer);
                    pauseDebounceTimer = setTimeout(function() {
                      if (!window.__mmusicStopped && v.paused) {
                        emitState(2);
                      }
                    }, 350);
                  });
                  v.addEventListener('waiting', function() {
                    if (!window.__mmusicStopped) emitState(3);
                  });
                  v.addEventListener('ended', function() {
                    if (!window.__mmusicStopped) emitState(0);
                  });
                  $BRIDGE_NAME.onPlayerReady();
                  if (!window.__mmusicUserPaused && autoPlayAttempts < 1) {
                    autoPlayAttempts++;
                    safePlayVideo(v);
                  }
                }

                if (!didInitialSeek && $initialSeekSec > 1.0 && v.readyState >= 1) {
                  didInitialSeek = true;
                  try { v.currentTime = $initialSeekSec; } catch(e) {}
                }

                // Cap automatic start retries to 2 attempts BEFORE first playback only — prevents infinite pause/play loop
                if (!hasEverPlayed && v.paused && !v.ended && !window.__mmusicUserPaused && v.readyState >= 2 && autoPlayAttempts < 2) {
                  autoPlayAttempts++;
                  safePlayVideo(v);
                }

                var cur = isFinite(v.currentTime) ? Math.floor(v.currentTime * 1000) : 0;
                var dur = isFinite(v.duration) ? Math.floor(v.duration * 1000) : 0;
                if ((dur > 0 || cur > 0) && Math.abs(cur - lastSentTimeMs) >= 400) {
                  lastSentTimeMs = cur;
                  $BRIDGE_NAME.onTimeUpdate(cur, dur);
                }
              }
              if (window.__mmusicTimer) clearInterval(window.__mmusicTimer);
              window.__mmusicTimer = setInterval(hookVideo, 1000);
              hookVideo();
            })();
        """.trimIndent()
        evalJs(js)
    }

    private fun buildIframePlayerHtml(
        videoId: String,
        startSeconds: Double,
        playbackRate: Float,
        volumePercent: Int
    ): String {
        val escapedId = jsString(videoId)
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <meta name="referrer" content="strict-origin-when-cross-origin" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
              <style>
                html, body {
                  margin: 0;
                  padding: 0;
                  width: 100%;
                  height: 100%;
                  background: #000000;
                  overflow: hidden;
                }
                #player {
                  position: fixed;
                  top: 0;
                  left: 0;
                  width: 100%;
                  height: 100%;
                  border: 0;
                }
              </style>
            </head>
            <body>
              <div id="player"></div>
              <script>
                var player = null;
                var currentVid = $escapedId;
                var desiredRate = $playbackRate;
                var desiredVol = $volumePercent;
                var tickHandle = null;

                function startTicker() {
                  if (tickHandle) clearInterval(tickHandle);
                  tickHandle = setInterval(function() {
                    if (!player || typeof player.getCurrentTime !== 'function') return;
                    try {
                      var pos = Math.max(0, Math.floor((player.getCurrentTime() || 0) * 1000));
                      var dur = Math.max(0, Math.floor((player.getDuration() || 0) * 1000));
                      $BRIDGE_NAME.onTimeUpdate(pos, dur);
                    } catch (e) {}
                  }, 1000);
                }

                window.onYouTubeIframeAPIReady = function() {
                  player = new YT.Player('player', {
                    width: '100%',
                    height: '100%',
                    videoId: currentVid,
                    host: 'https://www.youtube.com',
                    playerVars: {
                      autoplay: 1,
                      controls: 0,
                      disablekb: 1,
                      enablejsapi: 1,
                      fs: 0,
                      iv_load_policy: 3,
                      modestbranding: 1,
                      playsinline: 1,
                      rel: 0,
                      start: Math.floor($startSeconds),
                      origin: 'https://www.youtube.com'
                    },
                    events: {
                      onReady: function(event) {
                        try {
                          event.target.unMute();
                          event.target.setVolume(desiredVol);
                          event.target.setPlaybackRate(desiredRate);
                          if ($startSeconds > 0.5) {
                            event.target.seekTo($startSeconds, true);
                          }
                          event.target.playVideo();
                        } catch (e) {}
                        startTicker();
                        $BRIDGE_NAME.onPlayerReady();
                      },
                      onStateChange: function(event) {
                        $BRIDGE_NAME.onStateChange(event.data);
                      },
                      onError: function(event) {
                        $BRIDGE_NAME.onPlayerError(currentVid, event.data);
                      }
                    }
                  });
                };

                window.mmusicLoadVideo = function(vid, startSec, rate, vol) {
                  currentVid = vid;
                  desiredRate = rate;
                  desiredVol = vol;
                  if (!player) return;
                  try {
                    player.loadVideoById({ videoId: vid, startSeconds: startSec || 0 });
                    player.unMute();
                    player.setVolume(vol);
                    player.setPlaybackRate(rate);
                    player.playVideo();
                  } catch (e) {}
                };

                window.mmusicPlay = function() {
                  if (!player) return;
                  try {
                    player.unMute();
                    player.setVolume(desiredVol);
                    player.playVideo();
                  } catch (e) {}
                };

                window.mmusicPause = function() {
                  if (!player) return;
                  try { player.pauseVideo(); } catch (e) {}
                };

                window.mmusicStop = function() {
                  if (!player) return;
                  try { player.stopVideo(); } catch (e) {}
                };

                window.mmusicSeek = function(sec) {
                  if (!player) return;
                  try { player.seekTo(sec, true); } catch (e) {}
                };

                window.mmusicSetRate = function(rate) {
                  desiredRate = rate;
                  if (!player) return;
                  try { player.setPlaybackRate(rate); } catch (e) {}
                };

                window.mmusicSetVolume = function(vol) {
                  desiredVol = vol;
                  if (!player) return;
                  try {
                    player.unMute();
                    player.setVolume(vol);
                  } catch (e) {}
                };
              </script>
              <script src="https://www.youtube.com/iframe_api" onerror="$BRIDGE_NAME.onPlayerError($escapedId, -1)"></script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun jsString(value: String): String {
        val safe = value.replace("\\", "\\\\").replace("'", "\\'")
        return "'$safe'"
    }

    private inner class AndroidJsBridge {
        @JavascriptInterface
        fun onPlayerReady() {
            mainHandler.post {
                if (isStopped) {
                    stopAndMute()
                    return@post
                }
                isPlayerReady = true
                listener?.onReady()
            }
        }

        @JavascriptInterface
        fun onStateChange(stateCode: Int) {
            mainHandler.post {
                if (isStopped) return@post
                when (stateCode) {
                    1 -> { // PLAYING
                        hasStartedPlayingCurrentLoad = true
                        cancelWatchdog()
                        if (!lastReportedPlaying || lastReportedBuffering) {
                            lastReportedPlaying = true
                            lastReportedBuffering = false
                            listener?.onStateChanged(isPlaying = true, isBuffering = false)
                        }
                    }
                    2 -> { // PAUSED
                        if (lastReportedPlaying || lastReportedBuffering) {
                            lastReportedPlaying = false
                            lastReportedBuffering = false
                            listener?.onStateChanged(isPlaying = false, isBuffering = false)
                        }
                    }
                    3 -> { // BUFFERING
                        if (!lastReportedBuffering) {
                            lastReportedBuffering = true
                            listener?.onStateChanged(isPlaying = lastReportedPlaying, isBuffering = true)
                        }
                    }
                    0 -> { // ENDED
                        cancelWatchdog()
                        lastReportedPlaying = false
                        lastReportedBuffering = false
                        listener?.onStateChanged(isPlaying = false, isBuffering = false)
                        listener?.onEnded()
                    }
                }
            }
        }

        @JavascriptInterface
        fun onTimeUpdate(positionMs: Long, durationMs: Long) {
            mainHandler.post {
                if (isStopped) return@post
                if (positionMs > 0L) {
                    hasStartedPlayingCurrentLoad = true
                    cancelWatchdog()
                }
                listener?.onProgress(
                    positionMs = positionMs.coerceAtLeast(0L),
                    durationMs = durationMs.coerceAtLeast(0L)
                )
            }
        }

        @JavascriptInterface
        fun onPlayerError(videoId: String, errorCode: Int) {
            mainHandler.post {
                if (isStopped) return@post
                cancelWatchdog()
                listener?.onEmbedBlocked(videoId, errorCode)
            }
        }
    }

    companion object {
        private const val BRIDGE_NAME = "MmusicBridge"
        private const val WATCHDOG_DELAY_MS = 5_000L
        private const val WATCHDOG_TIMEOUT_ERROR = -2
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        fun isSoftwareEmulator(): Boolean {
            val fp = Build.FINGERPRINT.lowercase()
            val hw = Build.HARDWARE.lowercase()
            val model = Build.MODEL.lowercase()
            val product = Build.PRODUCT.lowercase()
            val brand = Build.BRAND.lowercase()
            val device = Build.DEVICE.lowercase()
            val board = Build.BOARD.lowercase()
            return fp.contains("generic") ||
                fp.contains("emulator") ||
                fp.contains("vsoc") ||
                hw.contains("ranchu") ||
                hw.contains("goldfish") ||
                hw.contains("cutf") ||
                hw.contains("qemu") ||
                hw.contains("virtio") ||
                model.contains("emulator") ||
                model.contains("sdk_gphone") ||
                model.contains("cuttlefish") ||
                model.contains("aosp") ||
                product.contains("sdk_gphone") ||
                product.contains("emulator") ||
                product.contains("vsoc") ||
                product.contains("cf_") ||
                product.contains("aosp_") ||
                device.contains("vsoc") ||
                device.contains("generic") ||
                device.contains("emu") ||
                device.contains("cuttlefish") ||
                board.contains("goldfish") ||
                board.contains("cutf") ||
                board.contains("virtio") ||
                (brand.contains("generic") && device.contains("generic"))
        }
    }
}
