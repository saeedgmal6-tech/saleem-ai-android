package com.saeed.saleem

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import kotlin.math.min

class FloatingBubbleService : Service() {
    private var windowManager: WindowManager? = null
    private var avatarView: WebView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var mood = "idle"
    private lateinit var audioManager: AudioManager
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WakeWordService.ACTION_AVATAR_STATE) return
            mood = intent.getStringExtra(WakeWordService.EXTRA_STATE) ?: "idle"
            avatarView?.evaluateJavascript("window.setMood && window.setMood(" + org.json.JSONObject.quote(mood) + ")", null)
        }
    }
    private val musicCheck = object : Runnable {
        override fun run() {
            if (mood == "idle" && audioManager.isMusicActive) {
                mood = "dance"
                avatarView?.evaluateJavascript("window.setMood && window.setMood(\"dance\")", null)
            } else if (mood == "dance" && !audioManager.isMusicActive) {
                mood = "idle"
                avatarView?.evaluateJavascript("window.setMood && window.setMood(\"idle\")", null)
            }
            handler.postDelayed(this, 900)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val filter = IntentFilter(WakeWordService.ACTION_AVATAR_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else { @Suppress("DEPRECATION") registerReceiver(stateReceiver, filter) }
        handler.post(musicCheck)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val view = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface fun open() {
                    handler.post {
                        try {
                            startActivity(Intent(this@FloatingBubbleService, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                        } catch (_: Exception) {}
                    }
                }
            }, "AndroidOverlay")
            loadUrl("file:///android_asset/floating_avatar.html")
        }
        val overlayType = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val density = resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            (138 * density).toInt(), (194 * density).toInt(), overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 12
            y = 190
        }

        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragged = false
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    downX = event.rawX
                    downY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) dragged = true
                    lp.x = (startX + dx).coerceAtLeast(0)
                    lp.y = (startY + dy).coerceAtLeast(0)
                    try { windowManager?.updateViewLayout(view, lp) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) view.evaluateJavascript("window.SaleemOverlay && window.SaleemOverlay.tap()", null)
                    true
                }
                else -> true
            }
        }
        try {
            windowManager?.addView(view, lp)
            avatarView = view
        } catch (_: Exception) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        try { avatarView?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        try { avatarView?.destroy() } catch (_: Exception) {}
        avatarView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
