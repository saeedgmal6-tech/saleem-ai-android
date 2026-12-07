package com.saeed.saleem

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorCompletionService

object GeminiClient {
    private val executor = Executors.newCachedThreadPool()
    private val CHAT_MODELS = listOf(
        "gemini-3.8-flash",
        "gemini-3.5-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite"
    )
    private const val TTS_MODEL = "gemini-2.5-flash-preview-tts"


    fun validateApiKey(context: Context, apiKey: String, callback: (Boolean, String) -> Unit) {
        executor.execute {
            var connection: HttpURLConnection? = null
            val result = try {
                val clean = apiKey.trim().removeSurrounding("\"").removeSurrounding("'")
                if (clean.length !in 20..256 || clean.any { it.isWhitespace() }) {
                    throw IllegalArgumentException("صيغة المفتاح غير مكتملة. انسخ المفتاح كاملاً من Google AI Studio.")
                }
                connection = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
                    .openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 15000
                connection.readTimeout = 20000
                connection.setRequestProperty("x-goog-api-key", clean)
                connection.setRequestProperty("Accept", "application/json")
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val output = ByteArrayOutputStream()
                stream.use { input -> input.copyTo(output) }
                val response = String(output.toByteArray(), StandardCharsets.UTF_8)
                if (status in 200..299) {
                    val testBody = JSONObject()
                        .put("contents", JSONArray().put(JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "قل: تم")))))
                        .put("generationConfig", JSONObject().put("maxOutputTokens", 8))
                    val testResponse = generateWithModelPool(clean, testBody)
                    val testParts = testResponse.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                    if (extractText(testParts).isBlank()) {
                        throw IllegalStateException("المفتاح اتقبل، لكن Gemini لم يرجع استجابة اختبار. راجع صلاحية النماذج وحدود الاستخدام.")
                    }
                    val liveCheck = GeminiLiveSession.validateConnection(clean)
                    if (!liveCheck.first) {
                        throw IllegalStateException("مفتاح Gemini صالح للطلبات العادية، لكن اتصال الصوت المباشر لم ينجح: ${liveCheck.second}")
                    }
                    ApiKeyVault.save(context, clean)
                    true to "تم اختبار Gemini وGemini Live، وحُفظ المفتاح بأمان على الهاتف."
                } else {
                    val details = try {
                        JSONObject(response).optJSONObject("error")?.optString("message")
                    } catch (_: Exception) { null }
                    val message = when (status) {
                        400, 401 -> "Google رفض المفتاح. تأكد أنه مفتاح Gemini API من Google AI Studio وليس مفتاح مشروع آخر."
                        403 -> "المفتاح وصل إلى Google، لكن صلاحية Gemini API مرفوضة. راجع قيود المفتاح وتفعيل Gemini API."
                        429 -> "المفتاح معروف، لكن وصلت إلى حد الطلبات أو الحصة. راجع حدود الاستخدام في Google AI Studio."
                        else -> details?.takeIf { it.isNotBlank() } ?: "تعذر التحقق من المفتاح (HTTP $status)."
                    }
                    false to message
                }
            } catch (e: Exception) {
                false to (e.message ?: "تعذر الاتصال للتحقق من المفتاح. راجع الإنترنت.")
            } finally {
                connection?.disconnect()
            }
            callback(result.first, result.second)
        }
    }

    fun ask(context: Context, prompt: String, callback: (String) -> Unit) {
        executor.execute {
            val answer = try {
                val key = ApiKeyVault.read(context)
                    ?: throw IllegalStateException("أضف مفتاح Gemini API من إعدادات سليم أولاً.")
                val tools = buildTools()
                val contents = JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt.take(8000))))
                )
                val first = generateContent(key, contents, tools)
                val candidate = first.optJSONArray("candidates")?.optJSONObject(0)
                    ?: throw IllegalStateException("Gemini لم يرجع رداً. راجع المفتاح أو حدود الاستخدام.")
                val modelContent = candidate.optJSONObject("content") ?: JSONObject()
                val parts = modelContent.optJSONArray("parts") ?: JSONArray()
                val calls = mutableListOf<Pair<String, JSONObject>>()
                for (i in 0 until parts.length()) {
                    val functionCall = parts.optJSONObject(i)?.optJSONObject("functionCall") ?: continue
                    calls.add(functionCall.optString("name") to (functionCall.optJSONObject("args") ?: JSONObject()))
                }
                if (calls.isEmpty()) extractText(parts).ifBlank { "مش قادر أطلع رد واضح دلوقتي." }
                else {
                    contents.put(modelContent)
                    val functionResponses = JSONArray()
                    calls.forEach { (name, args) ->
                        val result = executeTool(context, name, args)
                        functionResponses.put(
                            JSONObject().put("functionResponse",
                                JSONObject().put("name", name)
                                    .put("response", JSONObject().put("result", result)))
                        )
                    }
                    contents.put(JSONObject().put("role", "user").put("parts", functionResponses))
                    val follow = generateContent(key, contents, tools)
                    val followParts = follow.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                    extractText(followParts).ifBlank { calls.joinToString(" ") { "تم تنفيذ الأمر المطلوب." } }
                }
            } catch (e: Exception) {
                e.message ?: "حصل خطأ أثناء الاتصال بـ Gemini."
            }
            callback(answer)
        }
    }

    fun speak(context: Context, text: String, callback: (ByteArray?) -> Unit) {
        executor.execute {
            val audio = try {
                val key = ApiKeyVault.read(context) ?: throw IllegalStateException("no_key")
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", text.take(4000)))))
                    )
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject()
                            .put("voiceConfig", JSONObject()
                                .put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Charon")))))
                val response = requestJson(key, TTS_MODEL, body)
                val parts = response.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                var result: ByteArray? = null
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val encoded = inline.optString("data")
                    if (encoded.isBlank()) continue
                    val raw = Base64.decode(encoded, Base64.DEFAULT)
                    val mime = inline.optString("mimeType", "audio/pcm")
                    result = if (mime.contains("wav", true)) raw else pcmToWav(raw, 24000, 1, 16)
                    break
                }
                result ?: throw IllegalStateException("Gemini لم يرجع صوتاً.")
            } catch (_: Exception) {
                null
            }
            callback(audio)
        }
    }

    private fun buildTools(): JSONArray {
        val declarations = JSONArray()
        declarations.put(functionDeclaration("open_app", "Open an installed app on the user's phone.",
            JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().put("app", JSONObject()
                    .put("type", "STRING")
                    .put("enum", JSONArray(listOf("youtube", "whatsapp", "gmail", "maps", "chrome")))))
                .put("required", JSONArray().put("app"))))
        declarations.put(functionDeclaration("web_search", "Open a Google web search for the requested query.",
            JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().put("query", JSONObject().put("type", "STRING")))
                .put("required", JSONArray().put("query"))))
        declarations.put(functionDeclaration("avatar_action", "Change Saleem's avatar animation when the user asks it to walk, dance, or stop.",
            JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().put("action", JSONObject()
                    .put("type", "STRING")
                    .put("enum", JSONArray(listOf("walk", "dance", "idle")))))
                .put("required", JSONArray().put("action"))))
        declarations.put(functionDeclaration("set_reminder", "Schedule a reminder after a number of seconds.",
            JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("seconds", JSONObject().put("type", "INTEGER"))
                    .put("message", JSONObject().put("type", "STRING")))
                .put("required", JSONArray(listOf("seconds", "message")))))
        return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    private fun functionDeclaration(name: String, description: String, parameters: JSONObject): JSONObject =
        JSONObject().put("name", name).put("description", description).put("parameters", parameters)

    private fun generateContent(key: String, contents: JSONArray, tools: JSONArray): JSONObject {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put(
                "text", "أنت سليم، مساعد شخصي مصري تتحدث باللهجة المصرية الطبيعية. كن ودوداً ومباشراً وافهم سياق الحديث. استخدم الأدوات لتنفيذ طلبات فتح التطبيقات والبحث والتذكير عندما يطلب المستخدم ذلك بوضوح. لا تدّعِ تنفيذ شيء لم تنفذه. استخدم avatar_action عندما يطلب المستخدم تغيير حركة الشخصية مثل المشي أو الرقص أو التوقف. لا تنفذ إرسال رسائل أو اتصالات أو مشتريات. أجب بالعربية المصرية ما لم يطلب المستخدم غير ذلك."
            ))))
            .put("contents", contents)
            .put("tools", tools)
        return generateWithModelPool(key, body)
    }

    // Launch independent model requests together. The first valid answer wins;
    // failed, unavailable, overloaded, or empty models are skipped automatically.
    private fun generateWithModelPool(key: String, body: JSONObject): JSONObject {
        val errors = mutableListOf<String>()
        // Two models race together; the next pair is used only if both fail.
        val modelWaves = listOf(
            listOf(CHAT_MODELS[0], CHAT_MODELS[1]),
            listOf(CHAT_MODELS[2], CHAT_MODELS[3])
        )
        for (wave in modelWaves) {
            val completion = ExecutorCompletionService<JSONObject>(executor)
            wave.forEach { model ->
                completion.submit(java.util.concurrent.Callable {
                    requestJson(key, model, JSONObject(body.toString()))
                })
            }
            repeat(wave.size) {
                try {
                    val response = completion.take().get()
                    val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
                    val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
                    if (candidate != null && parts != null && parts.length() > 0) {
                        return response
                    }
                    errors.add("أحد نماذج Gemini رجع استجابة فارغة.")
                } catch (e: Exception) {
                    val cause = e.cause ?: e
                    errors.add(cause.message ?: "تعذر الوصول إلى أحد نماذج Gemini.")
                }
            }
        }
        throw IllegalStateException(
            errors.firstOrNull { it.isNotBlank() }
                ?: "كل نماذج Gemini غير متاحة حالياً. تحقق من الإنترنت ومفتاح API وحدود الاستخدام."
        )
    }

    private fun requestJson(key: String, model: String, body: JSONObject): JSONObject {
        val bytes = requestBytes(key, model, body)
        return JSONObject(String(bytes, StandardCharsets.UTF_8))
    }

    private fun requestBytes(key: String, model: String, body: JSONObject): ByteArray {
        val connection = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 20000
        connection.readTimeout = 90000
        connection.doOutput = true
        connection.setRequestProperty("x-goog-api-key", key)
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json")
        OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val output = ByteArrayOutputStream()
        stream.use { input -> input.copyTo(output) }
        val bytes = output.toByteArray()
        if (status !in 200..299) {
            val message = try {
                JSONObject(String(bytes, StandardCharsets.UTF_8))
                    .optJSONObject("error")?.optString("message")
            } catch (_: Exception) { null }
            throw IllegalStateException(message?.takeIf { it.isNotBlank() } ?: "Gemini API error ($status)")
        }
        return bytes
    }

    private fun extractText(parts: JSONArray): String {
        val text = mutableListOf<String>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            part.optString("text").takeIf { it.isNotBlank() }?.let { text.add(it) }
        }
        return text.joinToString("\n").trim()
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val total = 44 + pcm.size
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(total - 8)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * bitsPerSample / 8).toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return header.array() + pcm
    }

    private fun executeTool(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "open_app" -> {
                val app = args.optString("app")
                val packages = mapOf(
                    "youtube" to "com.google.android.youtube",
                    "whatsapp" to "com.whatsapp",
                    "gmail" to "com.google.android.gm",
                    "maps" to "com.google.android.apps.maps",
                    "chrome" to "com.android.chrome"
                )
                val pkg = packages[app] ?: return "التطبيق غير مدعوم."
                val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return "التطبيق غير مثبت."
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                "تم فتح التطبيق."
            }
            "web_search" -> {
                val query = args.optString("query").trim()
                if (query.isBlank()) return "لم يصلني نص البحث."
                val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "تم فتح البحث."
            }
            "avatar_action" -> {
                val action = args.optString("action", "idle")
                val state = if (action in listOf("walk", "dance")) action else "idle"
                context.sendBroadcast(Intent(WakeWordService.ACTION_AVATAR_STATE)
                    .setPackage(context.packageName)
                    .putExtra(WakeWordService.EXTRA_STATE, state))
                when (state) {
                    "walk" -> "بدأت أمشي قدامك."
                    "dance" -> "يلا نرقص!"
                    else -> "وقفت الحركة."
                }
            }
            "set_reminder" -> {
                val seconds = args.optInt("seconds", 0)
                val message = args.optString("message").ifBlank { "حان موعد التذكير" }
                if (seconds < 5) return "مدة التذكير قصيرة جداً."
                ReminderScheduler.schedule(context, seconds, message)
                "تم ضبط التذكير."
            }
            else -> "الأمر غير مدعوم."
        }
    }
}
