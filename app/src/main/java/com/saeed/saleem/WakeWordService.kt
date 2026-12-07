package com.saeed.saleem

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import java.util.Locale

class WakeWordService : Service(), RecognitionListener {
    companion object {
        const val ACTION_START = "com.saeed.saleem.START_WAKE"
        const val ACTION_STOP = "com.saeed.saleem.STOP_WAKE"
        const val ACTION_WAKE = "com.saeed.saleem.WAKE_PHRASE"
        const val EXTRA_COMMAND = "command"
        private const val CHANNEL = "saleem_listener"
        private const val NOTIFICATION_ID = 701
        @Volatile var isRunning: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var stopping = false
    private var retryDelay = 1500L
    private lateinit var audioManager: AudioManager
    private var previousAudioMode = AudioManager.MODE_NORMAL

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopListening()
                stopService(Intent(this, FloatingBubbleService::class.java))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                stopping = false
                try {
                    startForeground(NOTIFICATION_ID, buildNotification("جاري تجهيز الميكروفون…"))
                    startListening()
                } catch (_: Exception) {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "استماع سليم الصوتي", NotificationManager.IMPORTANCE_LOW)
            channel.description = "إشعار دائم أثناء تشغيل الاستماع الصوتي لسليم"
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("سليم | SALEEM AI")
            .setContentText(message)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف الاستماع", stop)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun notifyStatus(message: String) {
        try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message)) } catch (_: Exception) {}
    }

    private fun routeBluetoothInput(): String {
        previousAudioMode = audioManager.mode
        if (Build.VERSION.SDK_INT >= 31) {
            val granted = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                val device = audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    ?: audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (device != null) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    if (audioManager.setCommunicationDevice(device)) return "سماعة البلوتوث"
                }
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                return "سماعة البلوتوث إن كانت متاحة"
            } catch (_: Exception) {}
        }
        return "ميكروفون الهاتف"
    }

    private fun restoreAudioRoute() {
        try {
            if (Build.VERSION.SDK_INT >= 31) audioManager.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
            }
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {}
    }

    private fun startListening() {
        if (stopping || active) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notifyStatus("إذن الميكروفون غير ممنوح. افتح سليم واسمح به.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            notifyStatus("خدمة التعرف على الكلام غير متاحة على الهاتف.")
            scheduleRestart()
            return
        }
        try {
            val route = routeBluetoothInput()
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(this) }
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            active = true
            notifyStatus("سليم جاهز — الميكروفون: $route — قل يا سليم")
            recognizer?.startListening(request)
        } catch (e: Exception) {
            active = false
            restoreAudioRoute()
            notifyStatus("تعذر تشغيل الميكروفون. هحاول تاني.")
            scheduleRestart()
        }
    }

    private fun stopListening() {
        stopping = true
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        active = false
        restoreAudioRoute()
    }

    private fun scheduleRestart() {
        if (stopping) return
        active = false
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, retryDelay)
        retryDelay = (retryDelay + 1000L).coerceAtMost(6000L)
    }

    private val restartRunnable = Runnable { startListening() }

    override fun onReadyForSpeech(params: android.os.Bundle?) {
        retryDelay = 1500L
        notifyStatus("سليم سامعك — نادِ: يا سليم")
    }
    override fun onBeginningOfSpeech() { notifyStatus("سمعت صوتك…") }
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() { active = false }
    override fun onError(error: Int) {
        active = false
        restoreAudioRoute()
        notifyStatus("حصل توقف في الاستماع (رمز $error)، جاري إعادة المحاولة")
        scheduleRestart()
    }

    override fun onResults(results: android.os.Bundle?) {
        active = false
        restoreAudioRoute()
        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        matches.firstOrNull()?.let { phrase -> processPhrase(phrase) }
        scheduleRestart()
    }

    override fun onPartialResults(partialResults: android.os.Bundle?) {}
    override fun onEvent(eventType: Int, params: android.os.Bundle?) {}

    private fun normalize(value: String): String = value.lowercase(Locale("ar", "EG"))
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ى', 'ي').replace('ة', 'ه')
        .replace(Regex("[ًٌٍَُِّْـ]"), "").replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private fun processPhrase(raw: String) {
        val text = normalize(raw)
        val aliases = listOf("يا سليم", "سليم", "يا سلييم")
        val alias = aliases.firstOrNull { text.contains(it) } ?: return
        val command = text.substringAfter(alias).trim()
        if (command.isBlank()) {
            notifyStatus("أنا سامعك. اتكلم دلوقتي")
            if (MainActivity.isActive) {
                sendBroadcast(Intent(ACTION_WAKE).setPackage(packageName).putExtra(EXTRA_COMMAND, ""))
            } else {
                val open = Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_LISTEN_NOW, true)
                try { startActivity(open) } catch (_: Exception) {}
            }
            return
        }
        if (MainActivity.isActive) {
            sendBroadcast(Intent(ACTION_WAKE).setPackage(packageName).putExtra(EXTRA_COMMAND, command))
        } else {
            val handled = runNativeShortcut(command)
            if (!handled) {
                val open = Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_COMMAND, command)
                try { startActivity(open) } catch (_: Exception) {}
            }
        }
    }

    private fun runNativeShortcut(command: String): Boolean {
        val c = normalize(command)
        val packages = mapOf(
            "يوتيوب" to "com.google.android.youtube",
            "واتساب" to "com.whatsapp",
            "جيميل" to "com.google.android.gm",
            "خرائط" to "com.google.android.apps.maps",
            "كروم" to "com.android.chrome"
        )
        val target = packages.entries.firstOrNull { c.contains(it.key) }
        if (c.startsWith("افتح") && target != null) {
            val launch = packageManager.getLaunchIntentForPackage(target.value)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { startActivity(launch); return true } catch (_: Exception) {}
            }
        } else if (c.contains("ابحث عن")) {
            val query = c.substringAfter("ابحث عن").trim()
            val search = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(query)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { startActivity(search); return true } catch (_: Exception) {}
        } else if (c.contains("فكرني") || c.contains("نبهني") || c.contains("منبه")) {
            val match = Regex("(\\d+)\\s*(ثانيه|ثواني|دقيقه|دقايق|دقائق|ساعه|ساعات)?").find(c)
            if (match != null) {
                val amount = match.groupValues[1].toIntOrNull() ?: 1
                val unit = match.groupValues.getOrElse(2) { "دقيقه" }
                val factor = if (unit.startsWith("ث")) 1 else if (unit.startsWith("ساع")) 3600 else 60
                val message = c.substring(match.range.last + 1).trim().ifBlank { "حان موعد التذكير" }
                ReminderScheduler.schedule(this, amount * factor, message)
                return true
            }
        }
        return false
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        stopListening()
        isRunning = false
        super.onDestroy()
    }
}
