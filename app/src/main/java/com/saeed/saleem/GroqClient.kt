package com.saeed.saleem

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Groq chat client (OpenAI-compatible REST API).
 *
 * The API key lives only in [ApiKeyVault] on the phone, encrypted with the Android
 * keystore. Nothing here is compiled into the APK.
 */
object GroqClient {
    private const val BASE = "https://api.groq.com/openai/v1"
    private const val SYSTEM_PROMPT =
        "أنت سليم، مساعد شخصي مصري تتحدث باللهجة المصرية الطبيعية. كن ودوداً ومباشراً وافهم سياق الحديث. " +
            "استخدم الأدوات لتنفيذ طلبات فتح التطبيقات والبحث والتذكير عندما يطلب المستخدم ذلك بوضوح. " +
            "لا تدّعِ تنفيذ شيء لم تنفذه. استخدم avatar_action عندما يطلب المستخدم تغيير حركة الشخصية مثل المشي أو الرقص أو التوقف. " +
            "لا تنفذ إرسال رسائل أو اتصالات أو مشتريات. أجب بالعربية المصرية ما لم يطلب المستخدم غير ذلك."

    // Preference order. Whatever Groq actually offers right now is checked first,
    // so the app keeps working when the model catalogue changes.
    private val PREFERRED_MODELS = listOf(
        "llama-3.3-70b-versatile",
        "openai/gpt-oss-120b",
        "qwen/qwen3.8-27b",
        "llama-3.1-8b-instant",
        "openai/gpt-oss-20b",
        "qwen/qwen3-32b",
        "moonshotai/kimi-k2-instruct"
    )
    private val NON_CHAT_HINTS = listOf("whisper", "tts", "guard", "embed", "moderation", "prompt-guard")

    private val executor = Executors.newCachedThreadPool()

    @Volatile private var cachedModel: String? = null

    private class HttpError(val status: Int, override val message: String) : Exception(message)

    fun validate(key: String, callback: (Boolean, String) -> Unit) {
        executor.execute {
            val result = try {
                val (status, body) = get(key, "/models")
                when {
                    status in 200..299 -> {
                        val ids = modelIds(body)
                        if (ids.isEmpty()) {
                            false to "Groq قبل المفتاح لكن مفيش موديلات متاحة للحساب ده."
                        } else {
                            val model = pickModel(ids)
                            cachedModel = model
                            true to "مفتاح Groq شغال. الموديل: $model"
                        }
                    }
                    status == 401 || status == 403 ->
                        false to "Groq رفض المفتاح. اتأكد إنه مفتاح API من console.groq.com ولسه شغال."
                    status == 429 ->
                        false to "Groq شغال، بس وصلت لحد الطلبات دلوقتي. جرّب تاني بعد شوية."
                    else ->
                        false to "تعذر التحقق من مفتاح Groq (HTTP $status). ${errorMessage(body)}"
                }
            } catch (e: Exception) {
                false to (e.message?.takeIf { it.isNotBlank() } ?: "تعذر الاتصال بـ Groq. راجع الإنترنت.")
            }
            callback(result.first, result.second)
        }
    }

    fun ask(context: Context, key: String, prompt: String, callback: (String) -> Unit) {
        executor.execute {
            val answer = try {
                runConversation(context, key, prompt)
            } catch (e: Exception) {
                e.message?.takeIf { it.isNotBlank() } ?: "حصل خطأ أثناء الاتصال بـ Groq."
            }
            callback(answer)
        }
    }

    private fun runConversation(context: Context, key: String, prompt: String): String {
        val models = candidateModels(key)
        var lastError: String? = null
        for (model in models) {
            try {
                return converse(context, key, model, prompt)
            } catch (e: HttpError) {
                val text = e.message.lowercase()
                val modelProblem = e.status == 404 || (e.status == 400 && (text.contains("model") || text.contains("does not exist")))
                if (!modelProblem) throw e
                lastError = e.message
            }
        }
        throw IllegalStateException(lastError ?: "كل موديلات Groq غير متاحة دلوقتي.")
    }

    private fun converse(context: Context, key: String, model: String, prompt: String): String {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
            .put(JSONObject().put("role", "user").put("content", prompt.take(8000)))

        var useTools = true
        var response = try {
            complete(key, model, messages, if (useTools) AiTools.openAiTools() else null)
        } catch (e: HttpError) {
            if (e.status == 400 && e.message.lowercase().contains("tool")) {
                useTools = false
                complete(key, model, messages, null)
            } else throw e
        }

        repeat(3) {
            val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IllegalStateException("Groq رجع رد غير مفهوم.")
            val calls = message.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                val text = if (message.isNull("content")) "" else message.optString("content").trim()
                return text.ifBlank { "مش قادر أطلع رد واضح دلوقتي." }
            }
            messages.put(JSONObject(message.toString()))
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val function = call.optJSONObject("function") ?: continue
                val name = function.optString("name")
                val rawArgs = function.optString("arguments")
                val args = try {
                    if (rawArgs.isBlank()) JSONObject() else JSONObject(rawArgs)
                } catch (_: Exception) {
                    JSONObject()
                }
                val result = AiTools.execute(context, name, args)
                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", call.optString("id"))
                        .put("name", name)
                        .put("content", result)
                )
            }
            response = complete(key, model, messages, if (useTools) AiTools.openAiTools() else null)
        }
        return "نفذت اللي قدرت عليه، بس محتاج تسألني تاني."
    }

    private fun complete(key: String, model: String, messages: JSONArray, tools: JSONArray?): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.6)
            .put("max_tokens", 1024)
        if (tools != null) {
            body.put("tools", tools).put("tool_choice", "auto")
        }
        val (status, text) = post(key, "/chat/completions", body)
        if (status !in 200..299) {
            throw HttpError(status, errorMessage(text).ifBlank { "Groq API error ($status)" })
        }
        return JSONObject(text)
    }

    private fun candidateModels(key: String): List<String> {
        cachedModel?.let { return listOf(it) }
        val available = try {
            modelIds(get(key, "/models").second)
        } catch (_: Exception) {
            emptyList()
        }
        val usable = available.filter { id -> NON_CHAT_HINTS.none { id.contains(it, true) } }
        if (usable.isEmpty()) return PREFERRED_MODELS.take(3)
        val ordered = PREFERRED_MODELS.filter { it in usable } + usable.filter { it !in PREFERRED_MODELS }
        return ordered.take(3)
    }

    /** Model ids the account can use right now; empty when the call fails. */
    fun availableModels(key: String): List<String> =
        try { modelIds(get(key, "/models").second) } catch (_: Exception) { emptyList() }

    /** Best chat model for this key, used by the streaming voice loop. */
    fun preferredChatModel(key: String): String =
        candidateModels(key).firstOrNull() ?: PREFERRED_MODELS.first()

    private fun pickModel(ids: List<String>): String {
        val usable = ids.filter { id -> NON_CHAT_HINTS.none { id.contains(it, true) } }
        if (usable.isEmpty()) return ids.first()
        return PREFERRED_MODELS.firstOrNull { it in usable } ?: usable.first()
    }

    private fun modelIds(body: String): List<String> {
        val data = try {
            JSONObject(body).optJSONArray("data") ?: return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }
        val ids = mutableListOf<String>()
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.optString("id").orEmpty()
            if (id.isNotBlank()) ids.add(id)
        }
        return ids
    }

    private fun errorMessage(body: String): String {
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun get(key: String, path: String): Pair<Int, String> {
        val connection = URL(BASE + path).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty("Authorization", "Bearer " + key.trim())
            connection.setRequestProperty("Accept", "application/json")
            readResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun post(key: String, path: String, body: JSONObject): Pair<Int, String> {
        val connection = URL(BASE + path).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20000
            connection.readTimeout = 90000
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer " + key.trim())
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
            readResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun readResponse(connection: HttpURLConnection): Pair<Int, String> {
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val output = ByteArrayOutputStream()
        stream?.use { it.copyTo(output) }
        return status to String(output.toByteArray(), StandardCharsets.UTF_8)
    }
}
