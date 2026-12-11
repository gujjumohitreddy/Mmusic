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

    private var currentVideoId: String? = null
    private var pendingVideoId: String? = null
    private var pendingSeekSeconds: Double = 0.0
    private var pendingPlaybackRate: Float = 1.0f
    private var pendingVolumePercent: Int = 100
    private var lastReportedPlaying = false
    private var hasStartedPlayingCurrentLoad = false

    private val playbackWatchdog = Runnable {
        val vid = currentVideoId ?: return@Runnable
        if (!hasStartedPlayingCurrentLoad && !isDirectWatchMode) {
            listener?.onEmbedBlocked(vid, WATCHDOG_TIMEOUT_ERROR)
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
                if (!hasStartedPlayingCurrentLoad && isPlayerReady) {
                    play()
                }
            }
        }
    }

    fun attachVisibleVideoContainer(container: FrameLayout) {
        if (visibleHostRef?.get() === container && webView?.parent === container) return
        activityContextRef = WeakReference(container.context)
        visibleHostRef = WeakReference(container)
        mainHandler.post {
            val wv = webView ?: if (currentVideoId != null) ensureWebView() else null
            if (wv != null && wv.parent !== container) {
                reparentWebView(wv, container)
            }
        }
    }

    fun detachVisibleVideoContainer(container: FrameLayout) {
        if (visibleHostRef?.get() === container) {
            visibleHostRef = null
        }
        val wv = webView ?: return
        mainHandler.post {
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
        mainHandler.post {
            val wv = ensureWebView() ?: return@post
            currentVideoId = videoId
            pendingVideoId = videoId
            pendingSeekSeconds = (startPositionMs.coerceAtLeast(0L)) / 1000.0
            pendingPlaybackRate = playbackSpeed.coerceIn(0.5f, 2.0f)
            pendingVolumePercent = volumePercent.coerceIn(0, 100)
            isDirectWatchMode = false
            hasStartedPlayingCurrentLoad = false

            scheduleWatchdog()

            if (!isIframePageLoaded) {
                isPlayerReady = false
                isIframePageLoaded = true
                wv.loadDataWithBaseURL(
                    "https://www.youtube.com",
                    buildIframePlayerHtml(videoId, pendingSeekSeconds, pendingPlaybackRate, pendingVolumePercent),
                    "text/html",
                    "utf-8",
                    null
                )
            } else if (isPlayerReady) {
                evalJs(
                    "window.mmusicLoadVideo(${jsString(videoId)}, $pendingSeekSeconds, $pendingPlaybackRate, $pendingVolumePercent);"
                )
            } else {
                isPlayerReady = false
                wv.loadDataWithBaseURL(
                    "https://www.youtube.com",
                    buildIframePlayerHtml(videoId, pendingSeekSeconds, pendingPlaybackRate, pendingVolumePercent),
                    "text/html",
                    "utf-8",
                    null
                )
            }
        }
    }

    fun loadDirectMobileWatch(videoId: String, startPositionMs: Long = 0L) {
        mainHandler.post {
            cancelWatchdog()
            val wv = ensureWebView() ?: return@post
            currentVideoId = videoId
            pendingVideoId = videoId
            pendingSeekSeconds = (startPositionMs.coerceAtLeast(0L)) / 1000.0
            isDirectWatchMode = true
            isIframePageLoaded = false
            isPlayerReady = false
            hasStartedPlayingCurrentLoad = false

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
            if (webView == null) return@post
            if (isDirectWatchMode) {
                evalJs("var v=document.querySelector('video'); if(v){v.muted=false; v.play().catch(function(){});}")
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
            if (webView == null) return@post
            if (isDirectWatchMode) {
                evalJs("var v=document.querySelector('video'); if(v){v.pause();}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicPause();")
            }
        }
    }

    fun stopAndMute() {
        mainHandler.post {
            cancelWatchdog()
            if (webView == null) return@post
            lastReportedPlaying = false
            hasStartedPlayingCurrentLoad = false
            if (isDirectWatchMode) {
                evalJs("var v=document.querySelector('video'); if(v){v.pause();}")
            } else if (isPlayerReady) {
                evalJs("window.mmusicStop();")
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

    private fun isSoftwareEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val hw = Build.HARDWARE.lowercase()
        val model = Build.MODEL.lowercase()
        val product = Build.PRODUCT.lowercase()
        return fp.contains("generic") ||
            fp.contains("emulator") ||
            hw.contains("ranchu") ||
            hw.contains("goldfish") ||
            hw.contains("cutf") ||
            model.contains("emulator") ||
            model.contains("sdk_gphone") ||
            product.contains("sdk_gphone") ||
            product.contains("emulator")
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

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (isDirectWatchMode && url?.contains("youtube.com/watch") == true) {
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
        currentParent?.removeView(wv)
        target.removeAllViews()
        target.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private fun evalJs(script: String) {
        webView?.evaluateJavascript(script, null)
    }

    private fun injectDirectWatchBridge() {
        val rate = pendingPlaybackRate
        val vol = (pendingVolumePercent / 100f).coerceIn(0f, 1f)
        val js = """
            (function() {
              if (window.__mmusicDirectInstalled) return;
              window.__mmusicDirectInstalled = true;
              try {
                Object.defineProperty(document, 'hidden', { configurable: true, get: function() { return false; } });
                Object.defineProperty(document, 'visibilityState', { configurable: true, get: function() { return 'visible'; } });
              } catch (e) {}
              var style = document.createElement('style');
              style.textContent = 'ytm-mobile-topbar-renderer, ytm-pivot-bar-renderer, .related-chips-slot-wrapper, ytm-item-section-renderer, .slim-video-metadata-header, ytm-mealbar-promo-renderer { display:none !important; } body, html { background:#000 !important; margin:0 !important; overflow:hidden !important; } .player-container, #player-container-id { position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; z-index:9999 !important; }';
              document.head.appendChild(style);
              var attachedVideo = null;
              var userPaused = false;
              function hookVideo() {
                var unmuteBtn = document.querySelector('.ytp-unmute, button[aria-label*="Unmute"], .ytm-mute-button');
                if (unmuteBtn) { try { unmuteBtn.click(); } catch(e) {} }
                var v = document.querySelector('video');
                if (!v) return;
                if (attachedVideo !== v) {
                  attachedVideo = v;
                  v.playbackRate = $rate;
                  v.volume = $vol;
                  v.muted = false;
                  v.addEventListener('playing', function() { userPaused = false; $BRIDGE_NAME.onStateChange(1); });
                  v.addEventListener('pause', function() { $BRIDGE_NAME.onStateChange(2); });
                  v.addEventListener('waiting', function() { $BRIDGE_NAME.onStateChange(3); });
                  v.addEventListener('ended', function() { $BRIDGE_NAME.onStateChange(0); });
                  $BRIDGE_NAME.onPlayerReady();
                }
                if (v.paused && !userPaused && v.readyState >= 2) {
                  v.muted = false;
                  v.play().catch(function(){});
                }
                var cur = isFinite(v.currentTime) ? Math.floor(v.currentTime * 1000) : 0;
                var dur = isFinite(v.duration) ? Math.floor(v.duration * 1000) : 0;
                if (dur > 0 || cur > 0) {
                  $BRIDGE_NAME.onTimeUpdate(cur, dur);
                }
              }
              setInterval(hookVideo, 1000);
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
                isPlayerReady = true
                listener?.onReady()
            }
        }

        @JavascriptInterface
        fun onStateChange(stateCode: Int) {
            mainHandler.post {
                when (stateCode) {
                    1 -> { // PLAYING
                        hasStartedPlayingCurrentLoad = true
                        cancelWatchdog()
                        lastReportedPlaying = true
                        listener?.onStateChanged(isPlaying = true, isBuffering = false)
                    }
                    2 -> { // PAUSED
                        lastReportedPlaying = false
                        listener?.onStateChanged(isPlaying = false, isBuffering = false)
                    }
                    3 -> { // BUFFERING
                        listener?.onStateChanged(isPlaying = lastReportedPlaying, isBuffering = true)
                    }
                    0 -> { // ENDED
                        cancelWatchdog()
                        lastReportedPlaying = false
                        listener?.onStateChanged(isPlaying = false, isBuffering = false)
                        listener?.onEnded()
                    }
                }
            }
        }

        @JavascriptInterface
        fun onTimeUpdate(positionMs: Long, durationMs: Long) {
            mainHandler.post {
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
                cancelWatchdog()
                listener?.onEmbedBlocked(videoId, errorCode)
            }
        }
    }

    companion object {
        private const val BRIDGE_NAME = "MmusicBridge"
        private const val WATCHDOG_DELAY_MS = 6_000L
        private const val WATCHDOG_TIMEOUT_ERROR = -2
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
    }
}
