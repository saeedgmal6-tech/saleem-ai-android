package com.saeed.saleem

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Hands-free conversation loop on top of Groq:
 *
 *   AudioRecord -> local voice-activity detection -> Groq Whisper (STT)
 *   -> streamed Groq chat -> sentences spoken as they arrive.
 *
 * The microphone stays open while the assistant talks, so the user can cut it
 * off mid-sentence (barge-in). States are reported through [onState].
 */
class LiveVoiceEngine(
    private val context: Context,
    private val onUserText: (String) -> Unit,
    private val onAssistantText: (String) -> Unit,
    private val onState: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        const val STATE_IDLE = "idle"
        const val STATE_LISTENING = "listening"
        const val STATE_THINKING = "thinking"
        const val STATE_SPEAKING = "speaking"

        private const val SAMPLE_RATE = 16000
        private const val FRAME = 320                 // 20 ms of 16 kHz audio
        private const val SPEECH_FRAMES_ON = 3        // 60 ms of speech opens the turn
        private const val SILENCE_FRAMES_END = 35     // 700 ms of silence ends the turn
        private const val MIN_TURN_FRAMES = 18        // ignore coughs and clicks
        private const val MAX_TURN_FRAMES = 1000      // 20 s hard stop
        private const val BARGE_FRAMES = 12           // 240 ms of speech interrupts the assistant
        private const val HISTORY_TURNS = 12
        private const val SYSTEM_PROMPT =
            "أنت سليم، مساعد شخصي مصري. اتكلم باللهجة المصرية الطبيعية زي صاحب بيكلم صاحبه: " +
                "جمل قصيرة، ودود، ومباشر. من غير مقدمات ولا شرح زيادة. " +
                "إجاباتك بتتقرا بصوت عالي، فاكتب كلام منطوق بس، بدون رموز ولا نقاط ولا إيموجي. " +
                "لو مش عارف حاجة قول مش عارف، وما تدّعيش إنك عملت حاجة ما عملتهاش."
    }

    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var echoCanceller: AcousticEchoCanceler? = null
    private var captureThread: Thread? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var key: String = ""
    private var history = JSONArray()

    @Volatile private var state: String = STATE_IDLE
    private var pendingSpeech = 0
    private var streamDone = true
    private var stream: GroqAudio.StreamHandle? = null
    private var utteranceSeq = 0

    fun start(): Boolean {
        if (running.get()) return true
        val storedKey = ApiKeyVault.read(context) ?: return false
        if (Assistant.detectProvider(storedKey) != AiProvider.GROQ) return false
        key = storedKey
        history = JSONArray()
        initTts()
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, FRAME * 2 * 8)
            )
        } catch (e: Exception) {
            onError(e.message ?: "تعذر فتح الميكروفون.")
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try { record.release() } catch (_: Exception) {}
            onError("الميكروفون مش متاح دلوقتي.")
            return false
        }
        recorder = record
        running.set(true)
        try { record.startRecording() } catch (e: Exception) {
            running.set(false)
            onError("تعذر تشغيل الميكروفون.")
            return false
        }
        // Cancels the assistant's own voice coming back through the speaker, so
        // barge-in reacts to the user and not to the reply.
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceller = AcousticEchoCanceler.create(record.audioSessionId)
                echoCanceller?.enabled = true
            }
        } catch (_: Exception) {}
        setState(STATE_LISTENING)
        captureThread = Thread { captureLoop() }.also {
            it.isDaemon = true
            it.start()
        }
        return true
    }

    fun stop() {
        running.set(false)
        stream?.cancel()
        stream = null
        try { echoCanceller?.enabled = false } catch (_: Exception) {}
        try { echoCanceller?.release() } catch (_: Exception) {}
        echoCanceller = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { tts?.stop() } catch (_: Exception) {}
        handler.post { setState(STATE_IDLE) }
        captureThread = null
    }

    fun release() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
    }

    // ---------------------------------------------------------------- capture

    private fun captureLoop() {
        val buffer = ShortArray(FRAME)
        val turn = ByteArrayOutputStream()
        var speechFrames = 0
        var silenceFrames = 0
        var turnFrames = 0
        var inTurn = false
        var bargeFrames = 0
        var noiseFloor = 400.0

        while (running.get()) {
            val read = try { recorder?.read(buffer, 0, buffer.size) ?: -1 } catch (_: Exception) { -1 }
            if (read <= 0) {
                Thread.sleep(20)
                continue
            }
            val rms = rms(buffer, read)
            val assistantSpeaking = state == STATE_SPEAKING
            val threshold = if (assistantSpeaking) maxOf(noiseFloor * 4.0, 2400.0) else maxOf(noiseFloor * 2.6, 650.0)
            val voiced = rms > threshold

            if (!assistantSpeaking && !voiced) {
                noiseFloor = noiseFloor * 0.995 + rms * 0.005
            }

            if (assistantSpeaking) {
                bargeFrames = if (voiced) bargeFrames + 1 else 0
                if (bargeFrames >= BARGE_FRAMES) {
                    bargeFrames = 0
                    interrupt()
                    turn.reset()
                    inTurn = false
                    turnFrames = 0
                    speechFrames = 0
                    silenceFrames = 0
                    setState(STATE_LISTENING)
                }
                continue
            }

            if (state == STATE_THINKING) continue

            if (voiced) {
                speechFrames++
                silenceFrames = 0
            } else {
                silenceFrames++
                speechFrames = 0
            }
            if (!inTurn && speechFrames >= SPEECH_FRAMES_ON) {
                inTurn = true
                turn.reset()
                turnFrames = 0
            }
            if (!inTurn) continue
            writePcm(turn, buffer, read)
            turnFrames++
            val tooLong = turnFrames >= MAX_TURN_FRAMES
            val ended = !voiced && silenceFrames >= SILENCE_FRAMES_END && turnFrames >= MIN_TURN_FRAMES
            if (tooLong || ended) {
                val pcm = turn.toByteArray()
                turn.reset()
                inTurn = false
                turnFrames = 0
                speechFrames = 0
                silenceFrames = 0
                handleTurn(pcm)
            }
        }
    }

    private fun handleTurn(pcm: ByteArray) {
        if (pcm.size < SAMPLE_RATE / 2) return
        setState(STATE_THINKING)
        GroqAudio.transcribe(key, GroqAudio.wavFromPcm(pcm)) { text ->
            if (!running.get()) return@transcribe
            if (text.isNullOrBlank()) {
                setState(STATE_LISTENING)
                return@transcribe
            }
            onUserText(text)
            ask(text)
        }
    }

    // ---------------------------------------------------------------- brain

    private fun ask(userText: String) {
        history.put(JSONObject().put("role", "user").put("content", userText))
        trimHistory()
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
        for (i in 0 until history.length()) messages.put(history.getJSONObject(i))

        val sentence = StringBuilder()
        val whole = StringBuilder()
        pendingSpeech = 0
        streamDone = false
        setState(STATE_THINKING)

        stream = GroqAudio.streamChat(
            key,
            messages,
            onDelta = { delta ->
                whole.append(delta)
                sentence.append(delta)
                val cut = sentenceEnd(sentence)
                if (cut > 0) {
                    val part = sentence.substring(0, cut).trim()
                    sentence.delete(0, cut)
                    if (part.isNotBlank()) speak(part)
                }
                onAssistantText(whole.toString())
            },
            onDone = {
                val rest = sentence.toString().trim()
                sentence.setLength(0)
                if (rest.isNotBlank()) speak(rest)
                streamDone = true
                history.put(JSONObject().put("role", "assistant").put("content", whole.toString()))
                trimHistory()
                handler.post { if (pendingSpeech <= 0) setState(STATE_LISTENING) }
            },
            onError = { message ->
                streamDone = true
                onError(message)
                handler.post { if (pendingSpeech <= 0) setState(STATE_LISTENING) }
            }
        )
    }

    private fun trimHistory() {
        while (history.length() > HISTORY_TURNS) history.remove(0)
    }

    /** Index just past a sentence break, or 0 when the sentence is still open. */
    private fun sentenceEnd(text: CharSequence): Int {
        for (i in text.indices) {
            when (text[i]) {
                '.', '؟', '!', '\n', '،' -> if (i >= 12) return i + 1
            }
        }
        return 0
    }

    // ---------------------------------------------------------------- speech

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(context) { result ->
            if (result == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                engine.setLanguage(Locale("ar", "EG"))
                engine.voices?.firstOrNull { it.locale.language == "ar" && it.locale.country.equals("EG", true) }
                    ?.let { engine.voice = it }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) = speechFinished()
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = speechFinished()
                })
                ttsReady = true
            }
        }
    }

    private fun speak(text: String) {
        handler.post {
            if (!ttsReady) return@post
            pendingSpeech++
            setState(STATE_SPEAKING)
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "live-${++utteranceSeq}")
        }
    }

    private fun speechFinished() {
        handler.post {
            if (pendingSpeech > 0) pendingSpeech--
            if (pendingSpeech == 0 && streamDone && running.get()) setState(STATE_LISTENING)
        }
    }

    private fun interrupt() {
        try { tts?.stop() } catch (_: Exception) {}
        stream?.cancel()
        stream = null
        pendingSpeech = 0
        streamDone = true
    }

    // ---------------------------------------------------------------- helpers

    private fun setState(next: String) {
        if (state == next) return
        state = next
        handler.post { onState(next) }
    }

    private fun rms(buffer: ShortArray, length: Int): Double {
        if (length <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until length) {
            val v = buffer[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / length)
    }

    private fun writePcm(out: ByteArrayOutputStream, buffer: ShortArray, length: Int) {
        for (i in 0 until length) {
            val v = buffer[i].toInt()
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
        }
    }
}
