package com.saeed.saleem

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    companion object { @Volatile var isActive: Boolean = false }
    private lateinit var web: WebView
    private lateinit var bridge: WebBridge
    private val requestCode = 410

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WakeWordService.ACTION_WAKE) return
            val phrase = intent.getStringExtra(WakeWordService.EXTRA_COMMAND).orEmpty()
            if (phrase.isNotBlank()) {
                val safe = org.json.JSONObject.quote(phrase)
                web.post { web.evaluateJavascript("if(window.handle){window.handle($safe)}", null) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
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
        web.loadUrl("file:///android_asset/index.html")
        registerWakeReceiver()
        handleCommandIntent(intent)
    }

    private fun registerWakeReceiver() {
        val filter = IntentFilter(WakeWordService.ACTION_WAKE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(wakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(wakeReceiver, filter)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCommandIntent(intent)
    }

    private fun handleCommandIntent(intent: Intent?) {
        val phrase = intent?.getStringExtra(WakeWordService.EXTRA_COMMAND) ?: return
        val safe = org.json.JSONObject.quote(phrase)
        web.post { web.evaluateJavascript("if(window.handle){window.handle($safe)}", null) }
    }

    fun requestAndStartListening() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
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
                Toast.makeText(this, "افتح إذن الظهور فوق التطبيقات لتفعيل الشخصية العائمة", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            Toast.makeText(this, "سليم بدأ الاستماع. قول: يا سليم", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل الاستماع: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    fun stopListening() {
        stopService(Intent(this, WakeWordService::class.java))
        stopService(Intent(this, FloatingBubbleService::class.java))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == this.requestCode && results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) startListeningNow()
        else Toast.makeText(this, "لازم تسمح بالميكروفون علشان سليم يسمع نداءه", Toast.LENGTH_LONG).show()
    }

    override fun onResume() { super.onResume(); isActive = true; if (Settings.canDrawOverlays(this)) startService(Intent(this, FloatingBubbleService::class.java)) }
    override fun onPause() { isActive = false; super.onPause() }

    override fun onDestroy() {
        isActive = false
        try { unregisterReceiver(wakeReceiver) } catch (_: Exception) {}
        bridge.shutdown()
        web.destroy()
        super.onDestroy()
    }

    inner class WebBridge(private val activity: MainActivity) {
        private var tts: TextToSpeech? = null
        private var ttsReady = false

        @JavascriptInterface fun speak(text: String) {
            runOnUiThread {
                if (tts == null) {
                    tts = TextToSpeech(activity) { result ->
                        if (result == TextToSpeech.SUCCESS) {
                            val engine = tts ?: return@TextToSpeech
                            engine.setLanguage(Locale("ar", "EG"))
                            val arabicVoices = engine.voices?.filter { it.locale.language == "ar" }.orEmpty()
                            val maleVoice = arabicVoices.firstOrNull { voice ->
                                voice.name.contains("male", true) || voice.features.any { it.contains("male", true) || it.contains("masculine", true) }
                            }
                            val egyptian = arabicVoices.firstOrNull { it.locale.country.equals("EG", true) }
                            (maleVoice ?: egyptian)?.let { engine.voice = it }
                            ttsReady = true
                            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "saleem-${System.currentTimeMillis()}")
                        }
                    }
                } else if (ttsReady) {
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "saleem-${System.currentTimeMillis()}")
                }
            }
        }

        fun shutdown() { try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {} }

        @JavascriptInterface fun startWake() { runOnUiThread { requestAndStartListening() } }
        @JavascriptInterface fun stopWake() { runOnUiThread { stopListening() } }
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
                if (launch != null) startActivity(launch) else Toast.makeText(activity, "التطبيق غير مثبت أو غير متاح", Toast.LENGTH_SHORT).show()
            }
        }
        @JavascriptInterface fun setReminder(seconds: Int, message: String) {
            ReminderScheduler.schedule(activity, seconds.coerceAtLeast(5), message)
        }
    }
}
