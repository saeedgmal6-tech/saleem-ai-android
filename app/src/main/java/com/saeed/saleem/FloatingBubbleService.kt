package com.saeed.saleem

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader

class FloatingBubbleService : Service() {
    private var windowManager: WindowManager? = null
    private var avatarView: WebView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())
    private var mood = "idle"
    private var movingAcrossScreen = false
    private var moveDirection = 1

    private val walkRunnable = object : Runnable {
        override fun run() {
            if (!movingAcrossScreen) return
            val view = avatarView ?: return
            val params = overlayParams ?: return
            val manager = windowManager ?: return
            val maxX = (resources.displayMetrics.widthPixels - params.width).coerceAtLeast(0)
            val speed = if (mood == "run") 13 else 4
            val step = (speed * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            if (params.x >= maxX) moveDirection = -1
            if (params.x <= 0) moveDirection = 1
            params.x = (params.x + moveDirection * step).coerceIn(0, maxX)
            view.evaluateJavascript("window.setDirection && window.setDirection(" + moveDirection + ")", null)
            try {
                manager.updateViewLayout(view, params)
            } catch (_: Exception) {
                movingAcrossScreen = false
                return
            }
            handler.postDelayed(this, 32)
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WakeWordService.ACTION_AVATAR_STATE) return
            mood = intent.getStringExtra(WakeWordService.EXTRA_STATE) ?: "idle"
            avatarView?.evaluateJavascript(
                "window.setMood && window.setMood(" + org.json.JSONObject.quote(mood) + ")",
                null
            )
            movingAcrossScreen = mood == "walk" || mood == "run"
            handler.removeCallbacks(walkRunnable)
            if (movingAcrossScreen) handler.post(walkRunnable)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val filter = IntentFilter(WakeWordService.ACTION_AVATAR_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        val view = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val safeMood = org.json.JSONObject.quote(mood)
                    view?.evaluateJavascript("window.setMood && window.setMood($safeMood)", null)
                    view?.evaluateJavascript("window.setDirection && window.setDirection($moveDirection)", null)
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun open() {
                    handler.post {
                        try {
                            startActivity(
                                Intent(this@FloatingBubbleService, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            )
                        } catch (_: Exception) {}
                    }
                }
            }, "AndroidOverlay")
            loadUrl("https://appassets.androidplatform.net/assets/floating_avatar.html")
        }

        val overlayType = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val density = resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            (174 * density).toInt(),
            (238 * density).toInt(),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * density).toInt()
            y = (210 * density).toInt()
        }
        overlayParams = params

        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragged = false
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    movingAcrossScreen = false
                    handler.removeCallbacks(walkRunnable)
                    startX = params.x
                    startY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) dragged = true
                    val maxX = (resources.displayMetrics.widthPixels - params.width).coerceAtLeast(0)
                    val maxY = (resources.displayMetrics.heightPixels - params.height).coerceAtLeast(0)
                    params.x = (startX + dx).coerceIn(0, maxX)
                    params.y = (startY + dy).coerceIn(0, maxY)
                    try {
                        windowManager?.updateViewLayout(view, params)
                    } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        view.evaluateJavascript("window.SaleemOverlay && window.SaleemOverlay.tap()", null)
                    }
                    if (mood == "walk" || mood == "run") {
                        movingAcrossScreen = true
                        handler.removeCallbacks(walkRunnable)
                        handler.post(walkRunnable)
                    }
                    true
                }
                else -> true
            }
        }

        try {
            windowManager?.addView(view, params)
            avatarView = view
            if (mood == "walk" || mood == "run") {
                movingAcrossScreen = true
                handler.post(walkRunnable)
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        movingAcrossScreen = false
        handler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {}
        try {
            avatarView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        try {
            avatarView?.destroy()
        } catch (_: Exception) {}
        avatarView = null
        overlayParams = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
