package com.saeed.saleem

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tool (function calling) definitions shared by every AI provider.
 * The same tool list is rendered in Gemini and OpenAI-compatible shapes.
 */
object AiTools {

    private class Tool(val name: String, val description: String, val parameters: JSONObject)

    private fun obj(vararg pairs: Pair<String, Any>): JSONObject {
        val json = JSONObject()
        pairs.forEach { (key, value) -> json.put(key, value) }
        return json
    }

    private fun definitions(): List<Tool> = listOf(
        Tool(
            "open_app",
            "Open an installed app on the user's phone.",
            obj(
                "type" to "OBJECT",
                "properties" to obj(
                    "app" to obj(
                        "type" to "STRING",
                        "enum" to JSONArray(listOf("youtube", "whatsapp", "gmail", "maps", "chrome"))
                    )
                ),
                "required" to JSONArray(listOf("app"))
            )
        ),
        Tool(
            "web_search",
            "Open a Google web search for the requested query.",
            obj(
                "type" to "OBJECT",
                "properties" to obj("query" to obj("type" to "STRING")),
                "required" to JSONArray(listOf("query"))
            )
        ),
        Tool(
            "avatar_action",
            "Change Saleem's avatar animation when the user asks it to walk, run, dance, or stop.",
            obj(
                "type" to "OBJECT",
                "properties" to obj(
                    "action" to obj(
                        "type" to "STRING",
                        "enum" to JSONArray(listOf("walk", "run", "dance", "idle"))
                    )
                ),
                "required" to JSONArray(listOf("action"))
            )
        ),
        Tool(
            "set_reminder",
            "Schedule a reminder after a number of seconds.",
            obj(
                "type" to "OBJECT",
                "properties" to obj(
                    "seconds" to obj("type" to "INTEGER"),
                    "message" to obj("type" to "STRING")
                ),
                "required" to JSONArray(listOf("seconds", "message"))
            )
        )
    )

    /** Shape expected by the Gemini generateContent API. */
    fun geminiTools(): JSONArray {
        val declarations = JSONArray()
        definitions().forEach { tool ->
            declarations.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", tool.parameters)
            )
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    /** Shape expected by OpenAI-compatible APIs such as Groq. */
    fun openAiTools(): JSONArray {
        val tools = JSONArray()
        definitions().forEach { tool ->
            tools.put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put("parameters", tool.parameters)
                )
            )
        }
        return tools
    }

    fun execute(context: Context, name: String, args: JSONObject): String {
        return when (name) {
            "open_app" -> {
                val app = args.optString("app").lowercase()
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
                try {
                    context.startActivity(launch)
                    "تم فتح التطبيق."
                } catch (_: Exception) {
                    "تعذر فتح التطبيق."
                }
            }
            "web_search" -> {
                val query = args.optString("query").trim()
                if (query.isBlank()) return "لم يصلني نص البحث."
                val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "تم فتح البحث."
                } catch (_: Exception) {
                    "تعذر فتح البحث."
                }
            }
            "avatar_action" -> {
                val action = args.optString("action", "idle")
                val state = if (action in listOf("walk", "run", "dance")) action else "idle"
                context.sendBroadcast(
                    Intent(WakeWordService.ACTION_AVATAR_STATE)
                        .setPackage(context.packageName)
                        .putExtra(WakeWordService.EXTRA_STATE, state)
                )
                when (state) {
                    "walk" -> "بدأت أمشي قدامك."
                    "run" -> "بدأت أجري."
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
