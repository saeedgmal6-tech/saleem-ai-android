package com.saeed.saleem

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Speech-to-text and streaming chat against Groq. Used by [LiveVoiceEngine]
 * so a conversation can start answering before the model has finished writing.
 */
object GroqAudio {
    private const val BASE = "https://api.groq.com/openai/v1"
    private val executor = Executors.newCachedThreadPool()

    class StreamHandle internal constructor(private val connection: HttpURLConnection) {
        fun cancel() {
            try { connection.disconnect() } catch (_: Exception) {}
        }
    }

    /** Transcribes a WAV clip. Returns null when the request failed. */
    fun transcribe(key: String, wav: ByteArray, callback: (String?) -> Unit) {
        executor.execute {
            val text = try { doTranscribe(key, wav) } catch (_: Exception) { null }
            callback(text)
        }
    }

    private fun doTranscribe(key: String, wav: ByteArray): String? {
        val model = sttModel(key)
        val boundary = "saleem" + UUID.randomUUID().toString().replace("-", "")
        val connection = URL("$BASE/audio/transcriptions").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer " + key.trim())
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.outputStream.use { out ->
                writeField(out, boundary, "model", model)
                writeField(out, boundary, "language", "ar")
                writeField(out, boundary, "response_format", "json")
                writeField(out, boundary, "temperature", "0")
                out.write(("--$boundary\r\n").toByteArray(StandardCharsets.UTF_8))
                out.write("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write("Content-Type: audio/wav\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                out.write(wav)
                out.write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes() }?.toString(StandardCharsets.UTF_8).orEmpty()
            if (status !in 200..299) return null
            JSONObject(body).optString("text").trim().ifBlank { null }
        } finally {
            connection.disconnect()
        }
    }

    private fun writeField(out: OutputStream, boundary: String, name: String, value: String) {
        out.write(("--$boundary\r\n").toByteArray(StandardCharsets.UTF_8))
        out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write((value + "\r\n").toByteArray(StandardCharsets.UTF_8))
    }

    private fun sttModel(key: String): String {
        val models = GroqClient.availableModels(key)
        return models.firstOrNull { it.contains("whisper-large-v3-turbo", true) }
            ?: models.firstOrNull { it.contains("whisper-large-v3", true) }
            ?: models.firstOrNull { it.contains("whisper", true) }
            ?: "whisper-large-v3-turbo"
    }

    /** Streams a chat completion. Deltas arrive on a background thread. */
    fun streamChat(
        key: String,
        messages: JSONArray,
        onDelta: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ): StreamHandle {
        val body = JSONObject()
            .put("model", GroqClient.preferredChatModel(key))
            .put("messages", messages)
            .put("stream", true)
            .put("temperature", 0.7)
            .put("max_tokens", 700)
        val connection = URL("$BASE/chat/completions").openConnection() as HttpURLConnection
        val handle = StreamHandle(connection)
        val cancelled = AtomicBoolean(false)
        executor.execute {
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15000
                connection.readTimeout = 60000
                connection.doOutput = true
                connection.setRequestProperty("Authorization", "Bearer " + key.trim())
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "text/event-stream")
                connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    val text = connection.errorStream?.use { it.readBytes() }?.toString(StandardCharsets.UTF_8).orEmpty()
                    val message = try {
                        JSONObject(text).optJSONObject("error")?.optString("message")
                    } catch (_: Exception) { null }
                    if (!cancelled.get()) onError(message?.takeIf { it.isNotBlank() } ?: "Groq API error ($status)")
                    return@execute
                }
                val reader = BufferedReader(InputStreamReader(connection.inputStream, StandardCharsets.UTF_8))
                reader.useLines { lines ->
                    for (line in lines) {
                        if (cancelled.get()) break
                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload.isEmpty()) continue
                        if (payload == "[DONE]") break
                        val delta = try {
                            JSONObject(payload).optJSONArray("choices")
                                ?.optJSONObject(0)?.optJSONObject("delta")
                                ?.optString("content").orEmpty()
                        } catch (_: Exception) { "" }
                        if (delta.isNotEmpty()) onDelta(delta)
                    }
                }
                if (!cancelled.get()) onDone()
            } catch (e: Exception) {
                if (!cancelled.get()) onError(e.message ?: "تعذر الاتصال بـ Groq.")
            } finally {
                try { connection.disconnect() } catch (_: Exception) {}
            }
        }
        return handle
    }

    fun wavFromPcm(pcm: ByteArray, sampleRate: Int = 16000): ByteArray {
        val header = ByteArrayOutputStream(44 + pcm.size)
        val byteRate = sampleRate * 2
        fun le32(v: Int) = byteArrayOf(
            (v and 0xff).toByte(), ((v shr 8) and 0xff).toByte(),
            ((v shr 16) and 0xff).toByte(), ((v shr 24) and 0xff).toByte()
        )
        fun le16(v: Int) = byteArrayOf((v and 0xff).toByte(), ((v shr 8) and 0xff).toByte())
        header.write("RIFF".toByteArray(StandardCharsets.US_ASCII))
        header.write(le32(36 + pcm.size))
        header.write("WAVE".toByteArray(StandardCharsets.US_ASCII))
        header.write("fmt ".toByteArray(StandardCharsets.US_ASCII))
        header.write(le32(16))
        header.write(le16(1))
        header.write(le16(1))
        header.write(le32(sampleRate))
        header.write(le32(byteRate))
        header.write(le16(2))
        header.write(le16(16))
        header.write("data".toByteArray(StandardCharsets.US_ASCII))
        header.write(le32(pcm.size))
        header.write(pcm)
        return header.toByteArray()
    }
}
