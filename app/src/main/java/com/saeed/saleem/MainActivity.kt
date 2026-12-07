package com.saeed.saleem

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.ContactsContract
import android.app.AlertDialog
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.tts.TextToSpeech
import java.io.File
import java.util.Locale
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    companion object {
        @Volatile var isActive: Boolean = false
        const val EXTRA_LISTEN_NOW = "listen_now"
    }
    private lateinit var web: WebView
    private lateinit var bridge: WebBridge
    private val requestCode = 410
    private val assistantRoleRequestCode = 415
    private val contactPickerRequestCode = 416
    private var commandRecognizer: SpeechRecognizer? = null
    private var pendingAssistantInvocation = false
    private var pendingVoicePhrase: String? = null
    private var pageLoaded = false
    private var restartWakeAfterAssistant = false
    private var bluetoothPermissionAsked = false
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var audioManager: AudioManager? = null

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WakeWordService.ACTION_WAKE) return
            val phrase = intent.getStringExtra(WakeWordService.EXTRA_COMMAND).orEmpty()
            if (phrase.isNotBlank()) dispatchPhrase(phrase) else startAssistantCapture()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                if (pendingAssistantInvocation) {
                    pendingAssistantInvocation = false
                    web.postDelayed({ startAssistantCapture() }, 350)
                } else {
                    pendingVoicePhrase?.let { phrase ->
                        pendingVoicePhrase = null
                        dispatchPhrase(phrase)
                    }
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    catch (_: Exception) { view.loadUrl(url) }
                    return true
                }
                return false
            }
        }
        bridge = WebBridge(this)
        web.addJavascriptInterface(bridge, "SaleemAndroid")
        setContentView(web)
        registerWakeReceiver()
        web.loadUrl("file:///android_asset/index.html")
        handleIncomingIntent(intent)
    }

    private fun registerWakeReceiver() {
        val filter = IntentFilter(WakeWordService.ACTION_WAKE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(wakeReceiver, filter)
        }
    }


    private fun pickContactForCall() {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 417)
            return
        }
        try { startActivityForResult(Intent(Intent.ACTION_PICK, ContactsContract.Contacts.CONTENT_URI), contactPickerRequestCode) }
        catch (_: Exception) { Toast.makeText(this, "تطبيق جهات الاتصال غير متاح", Toast.LENGTH_LONG).show() }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != contactPickerRequestCode || resultCode != RESULT_OK || data?.data == null) return
        var name = "جهة الاتصال"
        var number: String? = null
        contentResolver.query(data.data!!, arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME, ContactsContract.Contacts.HAS_PHONE_NUMBER), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val contactId = cursor.getString(0)
                name = cursor.getString(1) ?: name
                if (cursor.getInt(2) > 0) {
                    contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?", arrayOf(contactId), null)?.use { phones ->
                        if (phones.moveToFirst()) number = phones.getString(0)
                    }
                }
            }
        }
        if (number.isNullOrBlank()) {
            Toast.makeText(this, "جهة الاتصال دي مفيهاش رقم هاتف محفوظ", Toast.LENGTH_LONG).show()
        } else {
            AlertDialog.Builder(this).setTitle("الاتصال بـ " + name)
                .setMessage("الرقم: " + number + "\nهل تريد فتح شاشة الاتصال؟")
                .setNegativeButton("إلغاء", null)
                .setPositiveButton("اتصال") { _, _ ->
                    try { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))) }
                    catch (_: Exception) { Toast.makeText(this, "تعذر فتح تطبيق الهاتف", Toast.LENGTH_LONG).show() }
                }.show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_ASSIST || intent?.getBooleanExtra(EXTRA_LISTEN_NOW, false) == true) {
            pendingAssistantInvocation = true
            web.evaluateJavascript("window.showAssistantReady && window.showAssistantReady()", null)
            if (web.url?.contains("android_asset/index.html") == true) {
                pendingAssistantInvocation = false
                web.postDelayed({ startAssistantCapture() }, 350)
            }
            return
        }
        val phrase = intent?.getStringExtra(WakeWordService.EXTRA_COMMAND) ?: return
        if (pageLoaded) dispatchPhrase(phrase) else pendingVoicePhrase = phrase
    }

    private fun dispatchPhrase(phrase: String) {
        if (!pageLoaded) {
            pendingVoicePhrase = phrase
            return
        }
        val safe = org.json.JSONObject.quote(phrase)
        web.post { web.evaluateJavascript("window.handleVoiceCommand && window.handleVoiceCommand($safe)", null) }
    }

    private fun requiredPermissions(includeNotifications: Boolean): Array<String> {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (includeNotifications && Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        return needed.toTypedArray()
    }

    fun requestAndStartListening() {
        val needed = requiredPermissions(true).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), requestCode)
            return
        }
        startListeningNow()
    }

    private fun startListeningNow() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java).setAction(WakeWordService.ACTION_START))
            if (Settings.canDrawOverlays(this)) startService(Intent(this, FloatingBubbleService::class.java))
            else {
                Toast.makeText(this, "اسمح لسليم بالظهور فوق التطبيقات لتفعيل الشخصية العائمة", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            Toast.makeText(this, "سليم بدأ الاستماع. قل: يا سليم", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل الاستماع: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun routeAudioToBluetooth(): String {
        val manager = audioManager ?: return "ميكروفون الهاتف"
        previousAudioMode = manager.mode
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            val device = manager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                ?: manager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (device != null) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (manager.setCommunicationDevice(device)) return "ميكروفون السماعة"
            }
        } else if (Build.VERSION.SDK_INT < 31) {
            @Suppress("DEPRECATION")
            manager.startBluetoothSco()
            @Suppress("DEPRECATION")
            manager.isBluetoothScoOn = true
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            return "ميكروفون السماعة إن كان متاحاً"
        }
        return "ميكروفون الهاتف"
    }

    private fun restoreAudioRoute() {
        val manager = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                manager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                manager.isBluetoothScoOn = false
            }
            manager.mode = previousAudioMode
        } catch (_: Exception) {}
    }

    private fun startAssistantCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAssistantInvocation = true
            requestPermissions(requiredPermissions(false), requestCode)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "خدمة التعرف على الكلام غير متاحة. فعّل خدمة Google Speech في الهاتف.", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED &&
            !bluetoothPermissionAsked) {
            bluetoothPermissionAsked = true
            pendingAssistantInvocation = true
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), requestCode)
            return
        }
        if (WakeWordService.isRunning && !restartWakeAfterAssistant) {
            restartWakeAfterAssistant = true
            stopService(Intent(this, WakeWordService::class.java))
            web.postDelayed({ startAssistantCapture() }, 450)
            return
        }
        try {
            commandRecognizer?.cancel()
            commandRecognizer?.destroy()
            val route = routeAudioToBluetooth()
            web.evaluateJavascript("window.setAssistantStatus && window.setAssistantStatus('سامعك عبر $route')", null)
            commandRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        web.evaluateJavascript("window.setAssistantStatus && window.setAssistantStatus('اتكلم، أنا سامعك')", null)
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        restoreAudioRoute()
                        web.evaluateJavascript("window.setAssistantStatus && window.setAssistantStatus('ماسمعتش كلام واضح. اضغط زر السماعة وجرّب تاني')", null)
                        releaseCommandRecognizer()
                        restartWakeListenerIfNeeded()
                    }
                    override fun onResults(results: Bundle?) {
                        restoreAudioRoute()
                        val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        releaseCommandRecognizer()
                        if (phrase.isNotBlank()) dispatchPhrase(phrase)
                        else web.evaluateJavascript("window.setAssistantStatus && window.setAssistantStatus('ماوصلنيش كلام. جرّب تاني')", null)
                        restartWakeListenerIfNeeded()
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                }
                recognizer.startListening(request)
            }
        } catch (e: Exception) {
            restoreAudioRoute()
            Toast.makeText(this, "تعذر تشغيل ميكروفون السماعة: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            restartWakeListenerIfNeeded()
        }
    }

    private fun restartWakeListenerIfNeeded() {
        if (restartWakeAfterAssistant) {
            restartWakeAfterAssistant = false
            web.postDelayed({ startListeningNow() }, 2500)
        }
    }

    private fun releaseCommandRecognizer() {
        try { commandRecognizer?.destroy() } catch (_: Exception) {}
        commandRecognizer = null
    }

    fun requestAssistantRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            val manager = getSystemService(RoleManager::class.java)
            if (manager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (manager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                    Toast.makeText(this, "سليم هو المساعد الافتراضي بالفعل", Toast.LENGTH_SHORT).show()
                } else startActivityForResult(manager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT), assistantRoleRequestCode)
            } else {
                Toast.makeText(this, "اختيار المساعد الافتراضي غير متاح على هذا النظام", Toast.LENGTH_LONG).show()
            }
        } else {
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            catch (_: Exception) { Toast.makeText(this, "افتح إعدادات المساعد الرقمي واختر سليم", Toast.LENGTH_LONG).show() }
        }
    }

    fun stopListening() {
        stopService(Intent(this, WakeWordService::class.java))
        stopService(Intent(this, FloatingBubbleService::class.java))
        releaseCommandRecognizer()
        restoreAudioRoute()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 417) { if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) pickContactForCall(); return }
        if (requestCode != this.requestCode) return
        if (Build.VERSION.SDK_INT >= 31 && permissions.contains(Manifest.permission.BLUETOOTH_CONNECT)) {
            bluetoothPermissionAsked = true
        }
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!audioGranted) {
            pendingAssistantInvocation = false
            Toast.makeText(this, "لازم تسمح بالميكروفون علشان سليم يسمعك", Toast.LENGTH_LONG).show()
            return
        }
        if (pendingAssistantInvocation) {
            pendingAssistantInvocation = false
            startAssistantCapture()
        } else startListeningNow()
    }

    override fun onResume() {
        super.onResume()
        isActive = true
        if (Settings.canDrawOverlays(this)) startService(Intent(this, FloatingBubbleService::class.java))
    }

    override fun onPause() {
        isActive = false
        super.onPause()
    }

    override fun onDestroy() {
        isActive = false
        restoreAudioRoute()
        releaseCommandRecognizer()
        try { unregisterReceiver(wakeReceiver) } catch (_: Exception) {}
        bridge.shutdown()
        web.destroy()
        super.onDestroy()
    }

    inner class WebBridge(private val activity: MainActivity) {
        private var tts: TextToSpeech? = null
        private var ttsReady = false
        private var player: MediaPlayer? = null

        @JavascriptInterface fun speak(text: String) {
            if (ApiKeyVault.hasKey(activity)) {
                GeminiClient.speak(activity, text) { bytes ->
                    runOnUiThread {
                        if (bytes != null) {
                            try {
                                val file = File(cacheDir, "saleem_voice.mp3")
                                file.writeBytes(bytes)
                                player?.release()
                                player = MediaPlayer().apply {
                                    setDataSource(file.absolutePath)
                                    setOnPreparedListener { it.start() }
                                    setOnCompletionListener { it.release(); if (player === it) player = null }
                                    prepareAsync()
                                }
                            } catch (_: Exception) { speakFallback(text) }
                        } else speakFallback(text)
                    }
                }
            } else runOnUiThread { speakFallback(text) }
        }

        private fun speakFallback(text: String) {
            if (tts == null) {
                tts = TextToSpeech(activity) { result ->
                    if (result == TextToSpeech.SUCCESS) {
                        val engine = tts ?: return@TextToSpeech
                        engine.setLanguage(Locale("ar", "EG"))
                        val arabicVoices = engine.voices?.filter { it.locale.language == "ar" }.orEmpty()
                        val egyptian = arabicVoices.firstOrNull { it.locale.country.equals("EG", true) }
                        egyptian?.let { engine.voice = it }
                        ttsReady = true
                        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "saleem-${System.currentTimeMillis()}")
                    }
                }
            } else if (ttsReady) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "saleem-${System.currentTimeMillis()}")
            }
        }

        @JavascriptInterface fun askAi(prompt: String) {
            if (!ApiKeyVault.hasKey(activity)) {
                val message = org.json.JSONObject.quote("لسه محتاج تضيف مفتاح Gemini من إعدادات سليم.")
                web.post { web.evaluateJavascript("window.onAiReply && window.onAiReply($message)", null) }
                return
            }
            GeminiClient.ask(activity, prompt) { answer ->
                val safe = org.json.JSONObject.quote(answer)
                web.post { web.evaluateJavascript("window.onAiReply && window.onAiReply($safe)", null) }
            }
        }

        @JavascriptInterface fun saveApiKey(key: String) {
            web.post { web.evaluateJavascript("window.onKeyResult && window.onKeyResult(false, 'جاري التحقق من المفتاح مع Google…')", null) }
            GeminiClient.validateApiKey(activity, key) { success, message ->
                val safe = org.json.JSONObject.quote(message)
                web.post {
                    web.evaluateJavascript("window.onKeyResult && window.onKeyResult($success, $safe)", null)
                    if (success) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface fun hasApiKey(): Boolean = ApiKeyVault.hasKey(activity)
        @JavascriptInterface fun clearApiKey() { ApiKeyVault.clear(activity) }
        @JavascriptInterface fun startWake() { runOnUiThread { requestAndStartListening() } }
        @JavascriptInterface fun startVoiceCapture() { runOnUiThread { startAssistantCapture() } }
        @JavascriptInterface fun stopWake() { runOnUiThread { stopListening() } }
        @JavascriptInterface fun requestAssistantRole() { runOnUiThread { this@MainActivity.requestAssistantRole() } }
        @JavascriptInterface fun openMusicAccessSettings() { runOnUiThread { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Exception) { Toast.makeText(activity, "افتح إعدادات الوصول إلى الإشعارات وفعّل سليم", Toast.LENGTH_LONG).show() } } }
        @JavascriptInterface fun callContact() { runOnUiThread { pickContactForCall() } }

        @JavascriptInterface fun showBubble() {
            runOnUiThread {
                if (!Settings.canDrawOverlays(activity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else startService(Intent(activity, FloatingBubbleService::class.java))
            }
        }

        @JavascriptInterface fun openUrl(url: String) {
            runOnUiThread { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {} }
        }

        @JavascriptInterface fun openApp(app: String) {
            runOnUiThread {
                val packages = mapOf(
                    "youtube" to "com.google.android.youtube",
                    "whatsapp" to "com.whatsapp",
                    "gmail" to "com.google.android.gm",
                    "maps" to "com.google.android.apps.maps",
                    "chrome" to "com.android.chrome"
                )
                val pkg = packages[app.lowercase()]
                val launch = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
                if (launch != null) startActivity(launch)
                else Toast.makeText(activity, "التطبيق غير مثبت أو غير متاح", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface fun setReminder(seconds: Int, message: String) {
            ReminderScheduler.schedule(activity, seconds.coerceAtLeast(5), message)
        }

        fun shutdown() {
            try { player?.stop(); player?.release(); player = null } catch (_: Exception) {}
            try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        }
    }
}
