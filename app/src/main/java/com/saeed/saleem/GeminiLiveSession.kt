package com.saeed.saleem

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persistent Gemini Live audio session.
 * Input: PCM16 mono 16 kHz. Output: PCM16 mono 24 kHz.
 */
class GeminiLiveSession(
    private val apiKey: String,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (String, Boolean) -> Unit,
    private val onToolCall: (String, JSONObject) -> String,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val MODEL = "gemini-3.8-live"
        private const val INPUT_RATE = 16000
        private const val OUTPUT_RATE = 24000
        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        private const val CHANNEL_OUT = AudioFormat.CHANNEL_OUT_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_BYTES = 1024

        fun validateConnection(apiKey: String): Pair<Boolean, String> {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
            val latch = CountDownLatch(1)
            var accepted = false
            var detail = "تعذر تأكيد اتصال Gemini Live."
            val request = Request.Builder()
                .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey")
                .build()
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val setup = JSONObject().put("setup", JSONObject().put("model", "models/$MODEL"))
                    if (!webSocket.send(setup.toString())) {
                        detail = "تعذر إرسال اختبار Gemini Live."
                        latch.countDown()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val message = JSONObject(text)
                        if (message.has("setupComplete") || message.has("setup_complete")) {
                            accepted = true
                            detail = "تم التحقق من مفتاح Gemini وGemini Live بنجاح."
                            latch.countDown()
                        } else if (message.has("error")) {
                            detail = message.optJSONObject("error")?.optString("message")
                                ?.takeIf { it.isNotBlank() } ?: "Google رفض اتصال Gemini Live."
                            latch.countDown()
                        }
                    } catch (_: Exception) {
                        detail = "استجابة اختبار Gemini Live غير مفهومة."
                        latch.countDown()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    detail = t.message ?: "تعذر الاتصال بخدمة Gemini Live."
                    latch.countDown()
                }
            })
            val completed = try { latch.await(18, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
            if (!completed) detail = "انتهت مهلة اختبار Gemini Live. تأكد من الإنترنت وإتاحة النموذج للمفتاح."
            try { socket.close(1000, "Validation complete") } catch (_: Exception) {}
            client.dispatcher.executorService.shutdown()
            return accepted to detail
        }
    }

    private val running = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val playbackEpoch = AtomicInteger(0)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val playbackExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var initialPrompt: String? = null

    fun connect(firstPrompt: String? = null) {
        if (!running.compareAndSet(false, true)) return
        initialPrompt = firstPrompt?.trim()?.takeIf { it.isNotBlank() }
        onStatus("سليم بيتصل...")
        val request = Request.Builder()
            .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject()
                    .put("setup", JSONObject()
                        .put("model", "models/$MODEL")
                        .put("generationConfig", JSONObject()
                            .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                            .put("speechConfig", JSONObject()
                                .put("voiceConfig", JSONObject()
                                    .put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Aoede")))))
                        .put("systemInstruction", JSONObject().put("parts",
                            org.json.JSONArray().put(JSONObject().put("text",
                                "أنت سليم، مساعد شخصي مصري. تحدث باللهجة المصرية الطبيعية وباختصار ووضوح. استمع للمستخدم ورد بصوت طبيعي. استمر في المحادثة ولا تطلب منه تكرار كلامه بلا داعٍ. استخدم الأدوات المتاحة لتنفيذ فتح التطبيقات والبحث والتذكيرات وتغيير حركة الشخصية عند طلب المستخدم ذلك. لا تدّعِ تنفيذ شيء لم تنفذه. إذا قاطعك المستخدم فتوقف فوراً واستمع إليه."))))
                        .put("tools", buildLiveTools())
                        .put("inputAudioTranscription", JSONObject())
                        .put("outputAudioTranscription", JSONObject()))
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (running.get()) {
                    onError("اتصال سليم المباشر فشل: ${t.message ?: "خطأ شبكة"}")
                    close()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (running.get()) {
                    onError("اتصال سليم اتقفل. افتح المحادثة الصوتية من جديد.")
                    close()
                }
            }
        })
    }

    private fun buildLiveTools(): org.json.JSONArray {
        val declarations = org.json.JSONArray()

        val openAppParameters = JSONObject()
            .put("type", "OBJECT")
            .put("properties", JSONObject().put("app", JSONObject()
                .put("type", "STRING")
                .put("enum", org.json.JSONArray(listOf("youtube", "whatsapp", "gmail", "maps", "chrome")))))
            .put("required", org.json.JSONArray().put("app"))
        declarations.put(JSONObject()
            .put("name", "open_app")
            .put("description", "Open an installed app on the user's phone.")
            .put("parameters", openAppParameters))

        val searchParameters = JSONObject()
            .put("type", "OBJECT")
            .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
            .put("required", org.json.JSONArray().put("query"))
        declarations.put(JSONObject()
            .put("name", "web_search")
            .put("description", "Open a Google search for the user's query.")
            .put("parameters", searchParameters))

        val reminderParameters = JSONObject()
            .put("type", "OBJECT")
            .put("properties", JSONObject()
                .put("seconds", JSONObject().put("type", "INTEGER"))
                .put("message", JSONObject().put("type", "STRING")))
            .put("required", org.json.JSONArray(listOf("seconds", "message")))
        declarations.put(JSONObject()
            .put("name", "set_reminder")
            .put("description", "Schedule a reminder after a number of seconds.")
            .put("parameters", reminderParameters))

        val avatarParameters = JSONObject()
            .put("type", "OBJECT")
            .put("properties", JSONObject().put("action", JSONObject()
                .put("type", "STRING")
                .put("enum", org.json.JSONArray(listOf("walk", "run", "dance", "idle")))))
            .put("required", org.json.JSONArray().put("action"))
        declarations.put(JSONObject()
            .put("name", "avatar_action")
            .put("description", "Change the avatar animation to walk, run, dance, or idle.")
            .put("parameters", avatarParameters))

        return org.json.JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    private fun handleToolCalls(root: JSONObject) {
        val toolCall = root.optJSONObject("toolCall") ?: root.optJSONObject("tool_call") ?: return
        val calls = toolCall.optJSONArray("functionCalls") ?: toolCall.optJSONArray("function_calls") ?: return
        val responses = org.json.JSONArray()
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            val name = call.optString("name")
            val id = call.optString("id")
            val args = call.optJSONObject("args") ?: JSONObject()
            val result = try { onToolCall(name, args) } catch (e: Exception) {
                e.message ?: "تعذر تنفيذ الأمر."
            }
            responses.put(JSONObject()
                .put("id", id)
                .put("name", name)
                .put("response", JSONObject().put("result", result)))
        }
        if (responses.length() > 0) {
            socket?.send(JSONObject()
                .put("toolResponse", JSONObject().put("functionResponses", responses))
                .toString())
        }
    }

    private fun handleServerMessage(raw: String) {
        try {
            val root = JSONObject(raw)
            handleToolCalls(root)
            if (root.has("setupComplete") || root.has("setup_complete")) {
                if (setupReady.compareAndSet(false, true)) {
                    startAudioPipelines()
                    val prompt = initialPrompt
                    if (!prompt.isNullOrBlank()) sendText(prompt)
                    onStatus("سليم سامعك")
                }
                return
            }

            val serverContent = root.optJSONObject("serverContent")
                ?: root.optJSONObject("server_content")
            if (serverContent != null) {
                if (serverContent.optBoolean("interrupted", false)) {
                    playbackEpoch.incrementAndGet()
                    try {
                        player?.pause()
                        player?.flush()
                        player?.play()
                    } catch (_: Exception) {}
                    onStatus("سليم بيسمعك")
                }

                val inputTranscript = serverContent.optJSONObject("inputTranscription")
                    ?: serverContent.optJSONObject("input_transcription")
                inputTranscript?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                    onTranscript(it, true)
                }

                val outputTranscript = serverContent.optJSONObject("outputTranscription")
                    ?: serverContent.optJSONObject("output_transcription")
                outputTranscript?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                    onTranscript(it, false)
                }

                val parts = serverContent.optJSONObject("modelTurn")
                    ?.optJSONArray("parts")
                    ?: serverContent.optJSONObject("model_turn")?.optJSONArray("parts")
                if (parts != null) {
                    for (index in 0 until parts.length()) {
                        val part = parts.optJSONObject(index) ?: continue
                        val inline = part.optJSONObject("inlineData")
                            ?: part.optJSONObject("inline_data")
                        val encoded = inline?.optString("data").orEmpty()
                        if (encoded.isNotBlank()) {
                            val pcm = Base64.decode(encoded, Base64.DEFAULT)
                            val epoch = playbackEpoch.get()
                            playbackExecutor.execute { playPcm(pcm, epoch) }
                            onStatus("سليم بيتكلم")
                        }
                    }
                }
                if (serverContent.optBoolean("turnComplete", false) ||
                    serverContent.optBoolean("turn_complete", false)) {
                    onStatus("سليم سامعك")
                }
            }
            if (root.has("goAway") || root.has("go_away")) {
                onStatus("سليم بيجهز استمرار الاتصال...")
            }
        } catch (e: Exception) {
            onError("وصلت رسالة صوت غير مفهومة من Gemini.")
        }
    }

    private fun startAudioPipelines() {
        try {
            val minInput = AudioRecord.getMinBufferSize(INPUT_RATE, CHANNEL_IN, ENCODING)
            if (minInput <= 0) throw IllegalStateException("ميكروفون الهاتف غير متاح.")
            val input = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_RATE,
                CHANNEL_IN,
                ENCODING,
                maxOf(minInput, CHUNK_BYTES * 4)
            )
            if (input.state != AudioRecord.STATE_INITIALIZED) {
                input.release()
                throw IllegalStateException("تعذر تهيئة الميكروفون.")
            }

            val minOutput = AudioTrack.getMinBufferSize(OUTPUT_RATE, CHANNEL_OUT, ENCODING)
            if (minOutput <= 0) {
                input.release()
                throw IllegalStateException("مخرج الصوت غير متاح.")
            }
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(ENCODING)
                    .setSampleRate(OUTPUT_RATE)
                    .setChannelMask(CHANNEL_OUT)
                    .build())
                .setBufferSizeInBytes(maxOf(minOutput, OUTPUT_RATE / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (output.state != AudioTrack.STATE_INITIALIZED) {
                input.release()
                output.release()
                throw IllegalStateException("تعذر تهيئة تشغيل الصوت.")
            }

            recorder = input
            player = output
            output.play()
            input.startRecording()
            captureExecutor.execute {
                val buffer = ByteArray(CHUNK_BYTES)
                while (running.get() && setupReady.get()) {
                    val count = try { input.read(buffer, 0, buffer.size) } catch (_: Exception) { -1 }
                    if (count > 0) {
                        val audio = Base64.encodeToString(buffer.copyOf(count), Base64.NO_WRAP)
                        val message = JSONObject()
                            .put("realtimeInput", JSONObject()
                                .put("audio", JSONObject()
                                    .put("mimeType", "audio/pcm;rate=$INPUT_RATE")
                                    .put("data", audio)))
                        if (socket?.send(message.toString()) != true) {
                            onError("انقطع إرسال صوتك إلى سليم.")
                            break
                        }
                    } else if (count < 0) {
                        onError("حصل خطأ في قراءة الميكروفون.")
                        break
                    }
                }
            }
            onStatus("سليم سامعك")
        } catch (e: Exception) {
            onError(e.message ?: "تعذر تشغيل المحادثة الصوتية.")
            close()
        }
    }

    private fun playPcm(bytes: ByteArray, epoch: Int) {
        if (!running.get() || epoch != playbackEpoch.get()) return
        val output = player ?: return
        try {
            var offset = 0
            while (offset < bytes.size && running.get() && epoch == playbackEpoch.get()) {
                val written = output.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
        } catch (_: Exception) {}
    }

    fun sendText(text: String) {
        if (!running.get() || !setupReady.get()) return
        val clean = text.trim().take(4000)
        if (clean.isBlank()) return
        val message = JSONObject()
            .put("clientContent", JSONObject()
                .put("turnComplete", true)
                .put("turns", org.json.JSONArray().put(JSONObject()
                    .put("role", "user")
                    .put("parts", org.json.JSONArray().put(JSONObject().put("text", clean))))))
        socket?.send(message.toString())
    }

    fun close() {
        if (!running.getAndSet(false)) return
        setupReady.set(false)
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { player?.pause(); player?.flush(); player?.release() } catch (_: Exception) {}
        player = null
        try { socket?.close(1000, "User stopped") } catch (_: Exception) {}
        socket = null
        captureExecutor.shutdownNow()
        playbackExecutor.shutdownNow()
        client.dispatcher.executorService.shutdown()
    }
}
