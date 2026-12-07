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
import kotlin.math.min

class FloatingBubbleService : Service() {
    private var windowManager: WindowManager? = null
    private var avatarView: MiniAvatarView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var mood = "idle"
    private lateinit var audioManager: AudioManager
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WakeWordService.ACTION_AVATAR_STATE) return
            mood = intent.getStringExtra(WakeWordService.EXTRA_STATE) ?: "idle"
            avatarView?.invalidate()
        }
    }
    private val musicCheck = object : Runnable {
        override fun run() {
            if (mood == "idle" && audioManager.isMusicActive) {
                mood = "dance"
                avatarView?.invalidate()
            } else if (mood == "dance" && !audioManager.isMusicActive) {
                mood = "idle"
                avatarView?.invalidate()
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
        val view = MiniAvatarView()
        val overlayType = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
        val density = resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            (112 * density).toInt(), (154 * density).toInt(), overlayType,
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
                    if (!dragged) {
                        val open = Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        startActivity(open)
                    }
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

    private inner class MiniAvatarView : View(this@FloatingBubbleService) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val skin = Color.rgb(190, 129, 98)
        private val jacket = Color.rgb(39, 34, 47)
        private val shirt = Color.rgb(242, 232, 219)
        private val hair = Color.rgb(34, 23, 19)
        private val pants = Color.rgb(28, 25, 35)
        private val accent = Color.rgb(244, 174, 91)
        private var phase = 0f

        private fun fill(color: Int) { paint.color = color; paint.style = Paint.Style.FILL; paint.shader = null }
        private fun oval(canvas: Canvas, x: Float, y: Float, rx: Float, ry: Float, color: Int) {
            fill(color)
            canvas.drawOval(x-rx, y-ry, x+rx, y+ry, paint)
        }
        private fun round(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, radius: Float, color: Int) {
            fill(color)
            canvas.drawRoundRect(RectF(left, top, right, bottom), radius, radius, paint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val sx = width / 112f
            val sy = height / 154f
            val scale = min(sx, sy)
            canvas.save()
            canvas.scale(scale, scale)
            val dancing = mood == "dance"
            val bob = kotlin.math.sin(phase.toDouble()).toFloat() * if (dancing) 5.5f else 1.2f
            // Rain cloud appears when Saleem is in a sad state.
            if (mood == "sad") {
                fill(Color.rgb(116, 119, 137))
                canvas.drawCircle(35f, 12f, 10f, paint)
                canvas.drawCircle(47f, 9f, 12f, paint)
                canvas.drawCircle(59f, 13f, 9f, paint)
                round(canvas, 27f, 12f, 67f, 23f, 7f, Color.rgb(116, 119, 137))
                fill(Color.rgb(125, 184, 226))
                for (var i = 0; i < 4; i++) {
                    val x = 32f + i * 10f
                    val y = 27f + ((phase * 5f + i * 6f) % 15f)
                    canvas.drawOval(x, y, x + 2.5f, y + 6f, paint)
                }
            }
            // Soft shadow
            fill(Color.argb(80, 0, 0, 0))
            canvas.drawOval(20f, 139f, 93f, 151f, paint)
            // Legs and shoes
            round(canvas, 40f, 101f+bob, 54f, 135f+bob, 7f, pants)
            round(canvas, 58f, 101f+bob, 72f, 135f+bob, 7f, pants)
            round(canvas, 35f, 132f+bob, 57f, 142f+bob, 5f, Color.rgb(13, 12, 17))
            round(canvas, 55f, 132f+bob, 78f, 142f+bob, 5f, Color.rgb(13, 12, 17))
            // Body and shirt
            round(canvas, 31f, 62f+bob, 81f, 111f+bob, 13f, jacket)
            round(canvas, 48f, 64f+bob, 64f, 105f+bob, 4f, shirt)
            // Arms
            canvas.save()
            if (dancing) { canvas.rotate(kotlin.math.sin(phase.toDouble() * 2.0).toFloat() * 24f, 29f, 69f+bob) }
            round(canvas, 23f, 68f+bob, 34f, 105f+bob, 6f, jacket)
            canvas.restore()
            canvas.save()
            if (dancing) { canvas.rotate(-kotlin.math.sin(phase.toDouble() * 2.0).toFloat() * 24f, 83f, 69f+bob) }
            round(canvas, 78f, 68f+bob, 89f, 105f+bob, 6f, jacket)
            canvas.restore()
            oval(canvas, 28f, 108f+bob, 6f, 8f, skin)
            oval(canvas, 84f, 108f+bob, 6f, 8f, skin)
            // Tie
            val tiePath = android.graphics.Path().apply {
                moveTo(53f, 68f+bob); lineTo(59f, 68f+bob); lineTo(62f, 91f+bob)
                lineTo(56f, 97f+bob); lineTo(50f, 91f+bob); close()
            }
            fill(Color.rgb(153, 96, 58)); canvas.drawPath(tiePath, paint)
            // Neck and ears
            round(canvas, 49f, 51f+bob, 63f, 68f+bob, 5f, skin)
            oval(canvas, 36f, 34f+bob, 6f, 9f, skin)
            oval(canvas, 76f, 34f+bob, 6f, 9f, skin)
            // Face
            oval(canvas, 56f, 34f+bob, 21f, 26f, skin)
            oval(canvas, 56f, 44f+bob, 16f, 13f, Color.rgb(202, 143, 111))
            // Hair and hairline
            oval(canvas, 56f, 19f+bob, 22f, 13f, hair)
            round(canvas, 35f, 17f+bob, 43f, 38f+bob, 7f, hair)
            round(canvas, 69f, 16f+bob, 78f, 36f+bob, 6f, hair)
            oval(canvas, 44f, 12f+bob, 8f, 7f, Color.rgb(48, 31, 24))
            oval(canvas, 58f, 10f+bob, 9f, 7f, hair)
            oval(canvas, 69f, 14f+bob, 7f, 7f, hair)
            // Eyes, brows, nose, mouth
            round(canvas, 43f, 31f+bob, 51f, 34f+bob, 2f, Color.WHITE)
            round(canvas, 62f, 31f+bob, 70f, 34f+bob, 2f, Color.WHITE)
            oval(canvas, 48f, 33f+bob, 2f, 2.5f, Color.rgb(37, 25, 21))
            oval(canvas, 66f, 33f+bob, 2f, 2.5f, Color.rgb(37, 25, 21))
            round(canvas, 42f, 27f+bob, 52f, 29f+bob, 1.5f, hair)
            round(canvas, 62f, 27f+bob, 72f, 29f+bob, 1.5f, hair)
            oval(canvas, 56f, 38f+bob, 2.2f, 4f, Color.rgb(210, 150, 117))
            fill(if (mood == "sad") Color.rgb(112, 56, 50) else Color.rgb(112, 56, 50))
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            if (mood == "sad") canvas.drawArc(RectF(50f, 47f+bob, 62f, 54f+bob), 190f, 160f, false, paint)
            else canvas.drawArc(RectF(50f, 42f+bob, 62f, 49f+bob), 10f, 160f, false, paint)
            paint.style = Paint.Style.FILL
            // Label
            fill(Color.argb(220, 30, 19, 42))
            canvas.drawRoundRect(RectF(24f, 143f, 88f, 154f), 6f, 6f, paint)
            fill(accent); paint.textSize = 9f; paint.textAlign = Paint.Align.CENTER; paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
            canvas.drawText(if (mood == "thinking") "بيفكر" else if (mood == "speaking") "بيتكلم" else if (mood == "dance") "بيرقص" else if (mood == "sad") "زعلان" else "سليم", 56f, 152f, paint)
            canvas.restore()
            phase += .08f
            postInvalidateDelayed(55)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        try { avatarView?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        avatarView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
