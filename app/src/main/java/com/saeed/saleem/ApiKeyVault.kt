package com.saeed.saleem

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted on-device store for the assistant API key (Groq or Gemini).
 * The key never leaves the phone and is never part of the APK or the repo.
 */
object ApiKeyVault {
    private const val ALIAS = "saleem_ai_key_v2"
    private const val LEGACY_ALIAS = "saleem_gemini_key_v1"
    private const val PREFS = "saleem_secure_store"
    private const val VALUE = "ai_key"
    private const val LEGACY_VALUE = "gemini_key"
    private const val PROVIDER = "ai_provider"

    private fun secretKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun save(context: Context, apiKey: String, provider: String? = null) {
        val clean = apiKey.trim()
        require(clean.length in 20..300 && clean.none { it.isWhitespace() }) {
            "صيغة المفتاح غير مكتملة. الصق المفتاح كاملاً بدون مسافات."
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(ALIAS))
        val encrypted = cipher.doFinal(clean.toByteArray(StandardCharsets.UTF_8))
        val packed = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + encrypted
        val encoded = Base64.encodeToString(packed, Base64.NO_WRAP)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(VALUE, encoded)
        if (provider != null) editor.putString(PROVIDER, provider)
        editor.apply()
    }

    /** "groq" or "gemini" for the stored key, when the app knows it. */
    fun provider(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PROVIDER, null)

    fun read(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(VALUE, null)?.let { return decrypt(it, ALIAS) }
        // Keys saved by older versions of the app lived in the Gemini-only slot.
        return prefs.getString(LEGACY_VALUE, null)?.let { decrypt(it, LEGACY_ALIAS) }
    }

    private fun decrypt(encoded: String, alias: String): String? {
        return try {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            if (packed.isEmpty()) return null
            val ivLength = packed[0].toInt() and 0xff
            if (ivLength !in 12..16 || packed.size <= 1 + ivLength) return null
            val iv = packed.copyOfRange(1, 1 + ivLength)
            val encrypted = packed.copyOfRange(1 + ivLength, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(alias), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(VALUE).remove(LEGACY_VALUE).remove(PROVIDER).apply()
    }

    fun hasKey(context: Context): Boolean = !read(context).isNullOrBlank()
}
