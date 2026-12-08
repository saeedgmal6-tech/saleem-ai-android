package com.saeed.saleem

import android.content.Context

enum class AiProvider { GROQ, GEMINI, NONE }

/**
 * Single entry point for the assistant brain, so the UI and the voice services do
 * not care which provider is configured.
 *
 * Groq keys start with "gsk_", Google AI Studio keys start with "AIza".
 * The key is typed by the user once and stored encrypted on the device only.
 */
object Assistant {

    fun detectProvider(rawKey: String?): AiProvider {
        val clean = rawKey?.trim().orEmpty()
        if (clean.isEmpty()) return AiProvider.NONE
        return when {
            clean.startsWith("gsk_", true) -> AiProvider.GROQ
            clean.startsWith("AIza", true) -> AiProvider.GEMINI
            clean.startsWith("AQ.", true) -> AiProvider.GEMINI
            else -> AiProvider.NONE
        }
    }

    fun provider(context: Context): AiProvider {
        val key = ApiKeyVault.read(context) ?: return AiProvider.NONE
        return when (ApiKeyVault.provider(context)) {
            "groq" -> AiProvider.GROQ
            "gemini" -> AiProvider.GEMINI
            else -> detectProvider(key)
        }
    }

    fun hasKey(context: Context): Boolean = ApiKeyVault.hasKey(context)

    fun validate(context: Context, rawKey: String, callback: (Boolean, String) -> Unit) {
        val key = rawKey.trim().removeSurrounding("\"").removeSurrounding("'").trim()
        when (detectProvider(key)) {
            AiProvider.GROQ -> GroqClient.validate(key) { ok, message ->
                if (ok) {
                    try {
                        ApiKeyVault.save(context, key, "groq")
                        callback(true, "مفتاح Groq شغال واتحفظ مشفّر على هذا الجهاز. $message")
                    } catch (e: Exception) {
                        callback(false, e.message ?: "تعذر حفظ المفتاح على الجهاز.")
                    }
                } else callback(false, message)
            }
            AiProvider.GEMINI -> GeminiClient.validateApiKey(context, key) { ok, message ->
                if (ok) ApiKeyVault.save(context, key, "gemini")
                callback(ok, message)
            }
            AiProvider.NONE -> GroqClient.validate(key) { ok, message ->
                if (ok) {
                    try {
                        ApiKeyVault.save(context, key, "groq")
                        callback(true, "مفتاح Groq شغال واتحفظ مشفّر على هذا الجهاز. $message")
                    } catch (e: Exception) {
                        callback(false, e.message ?: "تعذر حفظ المفتاح على الجهاز.")
                    }
                } else {
                    // Not a Groq key: try Google AI Studio before giving up.
                    GeminiClient.validateApiKey(context, key) { ok2, message2 ->
                        if (ok2) {
                            ApiKeyVault.save(context, key, "gemini")
                            callback(true, message2)
                        } else callback(false, message)
                    }
                }
            }
        }
    }

    fun ask(context: Context, prompt: String, callback: (String) -> Unit) {
        val key = ApiKeyVault.read(context)
        when (detectProvider(key)) {
            AiProvider.GROQ -> GroqClient.ask(context, key.orEmpty(), prompt, callback)
            AiProvider.GEMINI -> GeminiClient.ask(context, prompt, callback)
            AiProvider.NONE -> callback("لسه محتاج تضيف مفتاح من إعدادات سليم (Groq أو Gemini).")
        }
    }

    /**
     * Natural speech. Only Gemini offers a TTS model here; with Groq the caller
     * falls back to the Android speech engine.
     */
    fun speak(context: Context, text: String, callback: (ByteArray?) -> Unit) {
        if (provider(context) == AiProvider.GEMINI) GeminiClient.speak(context, text, callback)
        else callback(null)
    }

    /** Gemini Live (real-time voice) needs a Gemini key; Groq uses STT + chat + TTS. */
    fun supportsLiveVoice(context: Context): Boolean = provider(context) == AiProvider.GEMINI
}
