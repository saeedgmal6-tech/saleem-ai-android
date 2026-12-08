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
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import java.io.File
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
        const val ACTION_START_LIVE = "com.saeed.saleem.START_LIVE"
        const val ACTION_LIVE_STATUS = "com.saeed.saleem.LIVE_STATUS"
        const val ACTION_LIVE_TRANSCRIPT = "com.saeed.saleem.LIVE_TRANSCRIPT"
        const val EXTRA_LIVE_TEXT = "live_text"
        const val EXTRA_LIVE_IS_USER = "live_is_user"
        const val ACTION_WAKE = "com.saeed.saleem.WAKE_PHRASE"
        const val EXTRA_COMMAND = "command"
        const val ACTION_AVATAR_STATE = "com.saeed.saleem.AVATAR_STATE"
        const val EXTRA_STATE = "state"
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
    private var speaking = false
    private var awaitingCommand = false
    private var replySeq = 0
    private var mediaPlayer: MediaPlayer? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    @Volatile private var liveSession: GeminiLiveSession? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createChannel()
        speech = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                speech?.let { engine ->
                    engine.setLanguage(Locale("ar", "EG"))
                    engine.voices?.firstOrNull { it.locale.language == "ar" && it.locale.country.equals("EG", true) }?.let { engine.voice = it }
                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { handler.post { if (speaking) finishBackgroundReply() } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { handler.post { if (speaking) finishBackgroundReply() } }
                    })
                    speechReady = true
                }
            }
        }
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
            ACTION_START_LIVE -> {
                stopping = false
                try {
                    startForeground(NOTIFICATION_ID, buildNotification("سليم بيجهز المحادثة الصوتية…"))
                    startLiveConversation(null)
                } catch (_: Exception) {
                    stopSelf()
                }
                return START_STICKY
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
        if (stopping || active || speaking) return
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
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
        speaking = false
        try { mediaPlayer?.stop(); mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        try { speech?.stop() } catch (_: Exception) {}
        try { liveSession?.close() } catch (_: Exception) {}
        liveSession = null
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        active = false
        restoreAudioRoute()
    }

    private fun scheduleRestart() {
        if (stopping || speaking) return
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
        val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (awaitingCommand) {
            awaitingCommand = false
            if (phrase.isNotBlank()) {
                answerInBackground(phrase)
                return
            }
            notifyStatus("مكنتش سامعك، جرّب تاني")
            scheduleRestart()
            return
        }
        val handled = phrase.let { processPhrase(it) }
        if (!handled) scheduleRestart()
    }

    override fun onPartialResults(partialResults: android.os.Bundle?) {
        if (liveSession != null || stopping) return
        val phrase = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        val normalized = normalize(phrase)
        if (normalized.contains("يا سليم") || normalized.startsWith("سليم")) {
            processPhrase(phrase)
        }
    }
    override fun onEvent(eventType: Int, params: android.os.Bundle?) {}

    private fun normalize(value: String): String = value.lowercase(Locale("ar", "EG"))
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ى', 'ي').replace('ة', 'ه')
        .replace(Regex("[ًٌٍَُِّْـ]"), "").replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        .replace(Regex("\\s+"), " ").trim()

    private fun processPhrase(raw: String): Boolean {
        if (liveSession != null || stopping || speaking) return true
        val text = normalize(raw)
        val aliases = listOf("يا سليم", "سليم", "يا سلييم")
        val alias = aliases.firstOrNull { text.contains(it) } ?: return false
        val command = text.substringAfter(alias).trim()
        if (command.isNotBlank() && runNativeShortcut(command)) {
            setAvatarState("happy")
            return false
        }
        if (!Assistant.supportsLiveVoice(this)) {
            // Groq (or any non-Gemini key): listen to the next sentence, then answer.
            if (command.isNotBlank()) {
                answerInBackground(command)
                return true
            }
            awaitingCommand = true
            retryDelay = 1500L
            notifyStatus("سليم سامعك — اسألني أي حاجة")
            speakFallback("أيوه؟ أنا سامعك.")
            return true
        }
        val livePrompt = command.ifBlank { "المستخدم ناداك للتو بقول يا سليم. رد عليه بجملة مصرية قصيرة تؤكد إنك معاه، وبعدها استمع له." }
        startLiveConversation(livePrompt)
        return true
    }

    private fun startLiveConversation(firstPrompt: String?) {
        if (liveSession != null) {
            if (!firstPrompt.isNullOrBlank()) liveSession?.sendText(firstPrompt)
            notifyLiveStatus("سليم سامعك")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notifyLiveStatus("اسمح لسليم باستخدام الميكروفون من إعدادات التطبيق.")
            return
        }
        val key = ApiKeyVault.read(this)
        if (key.isNullOrBlank()) {
            notifyLiveStatus("أضف مفتاح Groq أو Gemini من إعدادات سليم أولاً.")
            speakFallback("محتاج تضيف مفتاح من إعدادات سليم الأول.")
            val open = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            try { startActivity(open) } catch (_: Exception) {}
            return
        }
        if (!Assistant.supportsLiveVoice(this)) {
            // One listening turn with the phone recogniser, then a normal answer.
            if (!firstPrompt.isNullOrBlank()) {
                answerInBackground(firstPrompt)
                return
            }
            awaitingCommand = true
            retryDelay = 1500L
            setAvatarState("listening")
            notifyLiveStatus("سليم سامعك — اتكلم")
            active = false
            handler.removeCallbacks(restartRunnable)
            try { recognizer?.cancel() } catch (_: Exception) {}
            startListening()
            return
        }
        active = false
        handler.removeCallbacks(restartRunnable)
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        try { routeBluetoothInput() } catch (_: Exception) {}
        setAvatarState("listening")
        notifyLiveStatus("سليم بيتصل...")
        val session = GeminiLiveSession(
            key,
            onStatus = { status ->
                handler.post {
                    if (liveSession != null) {
                        notifyLiveStatus(status)
                        setAvatarState(if (status.contains("بيتكلم")) "speaking" else "listening")
                    }
                }
            },
            onTranscript = { text, isUser ->
                sendBroadcast(Intent(ACTION_LIVE_TRANSCRIPT)
                    .setPackage(packageName)
                    .putExtra(EXTRA_LIVE_TEXT, text)
                    .putExtra(EXTRA_LIVE_IS_USER, isUser))
            },
            onToolCall = { name, args -> executeLiveTool(name, args) },
            onError = { message ->
                handler.post {
                    liveSession = null
                    notifyLiveStatus(message)
                    setAvatarState("idle")
                    restoreAudioRoute()
                    if (!stopping) scheduleRestart()
                }
            }
        )
        liveSession = session
        session.connect(firstPrompt)
    }

    private fun executeLiveTool(name: String, args: org.json.JSONObject): String {
        return when (name) {
            "open_app" -> {
                val packages = mapOf(
                    "youtube" to "com.google.android.youtube",
                    "whatsapp" to "com.whatsapp",
                    "gmail" to "com.google.android.gm",
                    "maps" to "com.google.android.apps.maps",
                    "chrome" to "com.android.chrome"
                )
                val app = args.optString("app").lowercase()
                val packageName = packages[app] ?: return "التطبيق المطلوب غير مدعوم."
                val launch = packageManager.getLaunchIntentForPackage(packageName)
                    ?: return "التطبيق المطلوب غير مثبت."
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                "تم فتح التطبيق."
            }
            "web_search" -> {
                val query = args.optString("query").trim()
                if (query.isBlank()) return "لم يصلني نص البحث."
                val uri = android.net.Uri.parse("https://www.google.com/search?q=" + android.net.Uri.encode(query))
                startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "تم فتح البحث."
            }
            "set_reminder" -> {
                val seconds = args.optInt("seconds", 0).coerceAtLeast(5)
                val message = args.optString("message").ifBlank { "حان موعد التذكير" }
                ReminderScheduler.schedule(this, seconds, message)
                "تم ضبط التذكير."
            }
            "avatar_action" -> {
                val action = args.optString("action", "idle")
                val state = if (action in listOf("walk", "run", "dance")) action else "idle"
                setAvatarState(state)
                when (state) {
                    "walk" -> "بدأت أمشي."
                    "run" -> "بدأت أجري."
                    "dance" -> "بدأت أرقص."
                    else -> "وقفت الحركة."
                }
            }
            else -> "الأداة المطلوبة غير متاحة."
        }
    }

    private fun notifyLiveStatus(message: String) {
        notifyStatus(message)
        sendBroadcast(Intent(ACTION_LIVE_STATUS)
            .setPackage(packageName)
            .putExtra(EXTRA_LIVE_TEXT, message))
    }

    private fun setAvatarState(state: String) {
        sendBroadcast(Intent(ACTION_AVATAR_STATE).setPackage(packageName).putExtra(EXTRA_STATE, state))
    }

    private fun answerInBackground(command: String) {
        if (command.isBlank()) {
            scheduleRestart()
            return
        }
        speaking = true
        active = false
        setAvatarState("idle")
        notifyStatus("سليم معاك")
        if (!Assistant.hasKey(this)) {
            speakFallback("محتاج تضيف مفتاح من إعدادات سليم الأول.")
            return
        }
        Assistant.ask(this, command) { answer ->
            handler.post {
                if (stopping) return@post
                val normalized = normalize(answer)
                val sad = listOf("حزين", "زعلان", "آسف", "صعب", "فقد", "وحيد", "مؤلم").any { normalized.contains(it) }
                setAvatarState(if (sad) "sad" else "speaking")
                notifyStatus("سليم بيرد عليك…")
                Assistant.speak(this, answer) { audio ->
                    handler.post {
                        if (stopping) return@post
                        if (audio != null) playBackgroundAudio(audio, answer) else speakFallback(answer)
                    }
                }
            }
        }
    }

    private fun playBackgroundAudio(audio: ByteArray, fallbackText: String) {
        try {
            val file = File(cacheDir, "saleem_background_reply.wav")
            file.writeBytes(audio)
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener { it.start(); setAvatarState("speaking") }
                setOnCompletionListener { player ->
                    player.release()
                    if (mediaPlayer === player) mediaPlayer = null
                    finishBackgroundReply()
                }
                setOnErrorListener { player, _, _ ->
                    player.release()
                    if (mediaPlayer === player) mediaPlayer = null
                    speakFallback(fallbackText)
                    true
                }
                prepareAsync()
            }
        } catch (_: Exception) { speakFallback(fallbackText) }
    }

    private fun speakFallback(text: String) {
        if (speechReady && speech != null) {
            speaking = true
            setAvatarState("speaking")
            val seq = ++replySeq
            speech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "saleem-bg-$seq")
            handler.postDelayed({
                if (seq == replySeq && speaking) finishBackgroundReply()
            }, (text.length * 95L).coerceIn(1800L, 14000L))
        } else finishBackgroundReply()
    }

    private fun finishBackgroundReply() {
        if (stopping) return
        speaking = false
        setAvatarState("idle")
        notifyStatus("سليم جاهز — قل يا سليم")
        retryDelay = 1500L
        scheduleRestart()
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
        try { speech?.shutdown() } catch (_: Exception) {}
        isRunning = false
        super.onDestroy()
    }
}
