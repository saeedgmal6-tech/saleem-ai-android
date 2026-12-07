package com.saeed.saleem

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

object OpenAiClient {
    private val executor = Executors.newCachedThreadPool()
    private const val MODEL = "gpt-4.1-mini"
    private const val TTS_MODEL = "gpt-4o-mini-tts"

    fun ask(context: Context, prompt: String, callback: (String) -> Unit) {
        executor.execute {
            val answer = try {
                val key = ApiKeyVault.read(context) ?: throw IllegalStateException("أضف مفتاح OpenAI من إعدادات سليم أولاً.")
                val first = requestResponse(key, buildRequest(prompt))
                val calls = extractCalls(first)
                if (calls.isEmpty()) extractText(first).ifBlank { "مش قادر أطلع رد واضح دلوقتي." }
                else {
                    val outputs = JSONArray()
                    calls.forEach { call ->
                        val result = executeTool(context, call.first, call.second)
                        outputs.put(JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", call.third)
                            .put("output", result))
                    }
                    val follow = JSONObject()
                        .put("model", MODEL)
                        .put("previous_response_id", first.optString("id"))
                        .put("input", outputs)
                    val finalResponse = requestResponse(key, follow)
                    extractText(finalResponse).ifBlank { calls.joinToString(" ") { it.second.optString("message", "تم تنفيذ الأمر.") } }
                }
            } catch (e: Exception) {
                e.message ?: "حصل خطأ أثناء الاتصال بالذكاء الاصطناعي."
            }
            callback(answer)
        }
    }

    fun speak(context: Context, text: String, callback: (ByteArray?) -> Unit) {
        executor.execute {
            val audio = try {
                val key = ApiKeyVault.read(context) ?: throw IllegalStateException("no_key")
                val body = JSONObject()
                    .put("model", TTS_MODEL)
                    .put("voice", "onyx")
                    .put("input", text.take(4000))
                    .put("instructions", "Speak naturally and warmly in Egyptian Arabic, like a real Egyptian man talking conversationally. Use clear pronunciation, natural pauses, and no robotic announcer delivery.")
                    .put("response_format", "mp3")
                requestBytes(key, "https://api.openai.com/v1/audio/speech", body)
            } catch (_: Exception) {
                null
            }
            callback(audio)
        }
    }

    private fun buildRequest(prompt: String): JSONObject {
        val tools = JSONArray()
        tools.put(functionTool("open_app", "Open an installed app on the user's phone.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("app", JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(listOf("youtube", "whatsapp", "gmail", "maps", "chrome")))))
            .put("required", JSONArray(listOf("app")))
            .put("additionalProperties", false)))
        tools.put(functionTool("web_search", "Open a Google web search for the requested query.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("query", JSONObject().put("type", "string")))
            .put("required", JSONArray(listOf("query")))
            .put("additionalProperties", false)))
        tools.put(functionTool("set_reminder", "Schedule a reminder after a number of seconds.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("seconds", JSONObject().put("type", "integer").put("minimum", 5).put("maximum", 604800))
                .put("message", JSONObject().put("type", "string")))
            .put("required", JSONArray(listOf("seconds", "message")))
            .put("additionalProperties", false)))
        return JSONObject()
            .put("model", MODEL)
            .put("instructions", "أنت سليم، مساعد شخصي مصري تتحدث باللهجة المصرية الطبيعية. كن ودوداً ومباشراً. افهم سياق الحديث. استخدم الأدوات لتنفيذ طلبات فتح التطبيقات والبحث والتذكير عندما يطلب المستخدم ذلك بوضوح. لا تدّعِ تنفيذ شيء لم تنفذه. لا تنفذ إرسال رسائل أو اتصالات أو مشتريات. أجب بالعربية المصرية ما لم يطلب المستخدم غير ذلك.")
            .put("input", prompt.take(8000))
            .put("tools", tools)
            .put("tool_choice", "auto")
    }

    private fun functionTool(name: String, description: String, parameters: JSONObject): JSONObject =
        JSONObject().put("type", "function").put("name", name)
            .put("description", description).put("parameters", parameters).put("strict", true)

    private fun requestResponse(key: String, body: JSONObject): JSONObject {
        val bytes = requestBytes(key, "https://api.openai.com/v1/responses", body)
        return JSONObject(String(bytes, StandardCharsets.UTF_8))
    }

    private fun requestBytes(key: String, endpoint: String, body: JSONObject): ByteArray {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 20000
        connection.readTimeout = 60000
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", if (endpoint.endsWith("/speech")) "audio/mpeg" else "application/json")
        OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { it.write(body.toString()) }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val output = ByteArrayOutputStream()
        stream.use { input -> input.copyTo(output) }
        val bytes = output.toByteArray()
        if (status !in 200..299) {
            val message = try { JSONObject(String(bytes, StandardCharsets.UTF_8)).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
            throw IllegalStateException(message?.takeIf { it.isNotBlank() } ?: "OpenAI API error ($status)")
        }
        return bytes
    }

    private fun extractText(response: JSONObject): String {
        response.optString("output_text").takeIf { it.isNotBlank() }?.let { return it }
        val output = response.optJSONArray("output") ?: return ""
        val parts = mutableListOf<String>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            if (item.optString("type") != "message") continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                if (part.optString("type") == "output_text") parts.add(part.optString("text"))
            }
        }
        return parts.joinToString("\n").trim()
    }

    private fun extractCalls(response: JSONObject): List<Triple<String, JSONObject, String>> {
        val output = response.optJSONArray("output") ?: return emptyList()
        val calls = mutableListOf<Triple<String, JSONObject, String>>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            if (item.optString("type") == "function_call") {
                val args = try { JSONObject(item.optString("arguments", "{}")) } catch (_: Exception) { JSONObject() }
                calls.add(Triple(item.optString("name"), args, item.optString("call_id")))
            }
        }
        return calls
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
