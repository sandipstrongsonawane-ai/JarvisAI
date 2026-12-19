package com.jarvis.assistant.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.jarvis.assistant.util.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JARVIS TTS — Maya-style pipeline:
 *   Hunter/PocketTTS on-device Hindi voice (DEFAULT — instant, offline, warm Hindi)
 *   → Gemini TTS streaming (natural voice, plays as chunks arrive)
 *   → Piper on-device (instant offline)
 *   → ElevenLabs (when explicitly enabled)
 *   → Android system TTS (always-available fallback).
 * Barge-in VAD lets the user interrupt mid-speech, Maya-style.
 * Never goes fully mute if the device has any TTS engine.
 */
class TextToSpeechHelper(context: Context) {

    private val app = context.applicationContext
    private val settings = SettingsManager(app)
    private val pocket = PocketTtsEngine.shared(app)
    private val piper = PiperTtsEngine(app)
    private val geminiTts = GeminiTtsClient(app)
    private val elevenLabs = ElevenLabsTtsClient(app)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var androidTts: TextToSpeech? = null
    private val androidReady = AtomicBoolean(false)
    private var pending: String? = null
    private val isSpeaking = AtomicBoolean(false)

    /** Maya-style barge-in: user talks over Jarvis -> interrupt TTS, open mic. */
    private val bargeIn = BargeInDetector(app)
    var onBargeIn: (() -> Unit)? = null

    init {
        androidTts = TextToSpeech(app) { status ->
            if (status == TextToSpeech.SUCCESS) {
                androidReady.set(true)
                configureAndroidVoice()
                pending?.let { t ->
                    pending = null
                    speak(t)
                }
                Log.i(TAG, "Android TTS ready (fallback)")
            } else {
                Log.e(TAG, "Android TTS init failed: $status")
            }
        }
        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                // Utterance finished — no more barge-in window.
                bargeIn.stop()
            }
            override fun onError(utteranceId: String?) {
                Log.e(TAG, "Android TTS utterance error")
                bargeIn.stop()
            }
        })
        if (piper.isReady) Log.i(TAG, "Piper available")
        else Log.w(TAG, "Piper not ready — using Android TTS fallback")
    }

    /** Fire-and-forget (used for proactive alerts). */
    fun speak(text: String) {
        scope.launch { speakAwaitInternalSafe(text) }
    }

    /**
     * Speak and WAIT until playback is done (or best-effort for local TTS).
     * This prevents the mic from opening while Jarvis is still talking.
     */
    suspend fun speakAwait(text: String) {
        speakAwaitInternalSafe(text)
    }

    private suspend fun speakAwaitInternalSafe(text: String) {
        // Serialize speech to avoid overlap, but never drop replies.
        while (!isSpeaking.compareAndSet(false, true)) {
            kotlinx.coroutines.delay(40)  // Reduced wait
        }
        try {
            speakAwaitInternal(text)
        } finally {
            isSpeaking.set(false)
        }
    }

    private fun cleanForSpeech(text: String): String {
        var t = text
            .replace("```[\\s\\S]*?```".toRegex(), " code block ")
            .replace("`([^`]+)`".toRegex(), "$1")
            .replace("https?://\\S+".toRegex(), " link ")
            .replace("[*_#>|~\\[\\]()]".toRegex(), " ")
            .replace("::", " ")
            .replace("...", ", ")
            .replace(" — ", ", ")
            .replace(" – ", ", ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        if (t.length > 500) t = t.take(500).trimEnd() + "..."
        return t
    }

    private fun splitForSpeech(text: String): List<String> {
        val normalized = text.replace("\\s+".toRegex(), " ").trim()
        if (normalized.length <= 180) return listOf(normalized)
        val parts = normalized
            .split(Regex("(?<=[.!?।])\\s+"))
            .flatMap { p ->
                if (p.length <= 180) listOf(p)
                else p.split(Regex(",\\s+|:\\s+")).filter { it.isNotBlank() }
            }
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (parts.isEmpty()) return listOf(normalized.take(500))
        val out = mutableListOf<String>()
        var buf = ""
        for (p in parts) {
            val next = if (buf.isBlank()) p else "$buf $p"
            if (next.length <= 220) buf = next else {
                if (buf.isNotBlank()) out += buf
                buf = p
            }
        }
        if (buf.isNotBlank()) out += buf
        return out.take(4)
    }

    private suspend fun speakAwaitInternal(text: String) {
        val cleaned = cleanForSpeech(text)
        if (cleaned.isEmpty()) return

        val hunterEnabled = settings.getHunterTtsEnabled()
        if (hunterEnabled && !pocket.isReady) {
            // First reply after startup: the on-device ONNX graphs take ~1-3 s to
            // load. Wait (bounded) for Hunter instead of immediately falling through
            // to Gemini/Android TTS — that fallback was the glitchy "different
            // voice" heard for the first 2-3 seconds of the session.
            val ready = pocket.awaitReady(HUNTER_INIT_WAIT_MS)
            if (!ready) {
                Log.w(TAG, "Hunter not ready after wait (${pocket.lastError}) — using fallback")
            }
        }

        // Open the barge-in window only once we are about to speak (Maya-style interrupt).
        startBargeInWindow()

        // Maya-style voice pipeline:
        // 0. Hunter TTS — on-device Hindi voice (PocketTTS engine). DEFAULT for short replies.
        //    Long replies auto-fallback to cloud/system to avoid slow on-device render load.
        val hunterMaxChars = 220
        if (hunterEnabled && pocket.isReady && cleaned.length <= hunterMaxChars) {
            val chunks = if (settings.getBargeIn()) listOf(cleaned) else splitForSpeech(cleaned)
            var allOk = true
            for ((i, chunk) in chunks.withIndex()) {
                val ok = try {
                    pocket.speakAwait(chunk)
                } catch (e: Exception) {
                    Log.w(TAG, "Hunter TTS error: ${e.message}")
                    false
                }
                if (!ok) {
                    allOk = false
                    break
                }
                if (i < chunks.lastIndex) kotlinx.coroutines.delay(80)
            }
            if (allOk) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via Hunter TTS (on-device Hindi)")
                return
            }
            Log.w(TAG, "Hunter TTS failed (${pocket.lastError}) — falling back")
        } else if (hunterEnabled && pocket.isReady) {
            Log.i(TAG, "Hunter skipped for long reply (${cleaned.length} chars) — using clear fallback")
        }

        // 1. Gemini TTS STREAMING — audio chunks start playing as they arrive
        //    (natural Leda Indian voice, same key as the brain). Awaited so the
        //    mic never opens mid-sentence.
        if (geminiTts.isConfigured) {
            val ok = try {
                geminiTts.speak(cleaned)
            } catch (e: Exception) {
                Log.w(TAG, "Gemini TTS error: ${e.message}")
                false
            }
            if (ok) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via Gemini TTS (streaming)")
                return
            }
            Log.w(TAG, "Gemini TTS failed (${geminiTts.lastError}) — falling back")
        }

        // 2. Piper on-device (instant, no network) when the native stack is ready
        if (piper.isReady) {
            val ok = try {
                piper.stop()
                piper.speak(cleaned)
            } catch (e: Exception) {
                Log.w(TAG, "Piper failed: ${e.message}")
                false
            }
            if (ok) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via Piper (offline)")
                delayFor(cleaned)
                return
            }
        }

        // 3. ElevenLabs when explicitly enabled
        if (elevenLabs.isConfigured && settings.getPreferCloudVoice()) {
            val ok = try { elevenLabs.speak(cleaned) } catch (_: Exception) { false }
            if (ok) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via ElevenLabs")
                delayFor(cleaned)
                return
            }
        }

        // 4. Android system TTS — always-available last resort
        val androidOk = speakAndroid(cleaned)
        if (androidOk) {
            bargeIn.stop()
            delayFor(cleaned)
        } else {
            bargeIn.stop()
            Log.w(TAG, "No TTS backend delivered speech")
        }
    }

    /** Rough wait so local/ElevenLabs playback finishes before we open the mic. */
    private suspend fun delayFor(text: String) {
        val ms = (text.length * 30L).coerceIn(500L, 3000L)  // Reduced for faster response
        kotlinx.coroutines.delay(ms)
    }

    private fun startBargeInWindow() {
        if (!settings.getBargeIn()) return
        val cb = onBargeIn ?: return
        bargeIn.start {
            try { stop() } catch (_: Exception) {}
            cb()
        }
    }

    private fun speakLocal(cleaned: String) {
        // Prefer Piper when native stack is ready
        if (piper.isReady) {
            try {
                piper.stop()
                val ok = piper.speak(cleaned)
                if (ok) {
                    Log.i(TAG, "Spoke via Piper")
                    return
                }
                Log.w(TAG, "Piper speak failed — falling back to Android TTS")
            } catch (e: Exception) {
                Log.e(TAG, "Piper error: ${e.message}")
            }
        }

        speakAndroid(cleaned)
    }

    private fun speakAndroid(text: String): Boolean {
        val tts = androidTts
        if (tts == null || !androidReady.get()) {
            Log.w(TAG, "Android TTS not ready")
            return false
        }
        return try {
            configureAndroidVoice()
            tts.stop()
            val id = UUID.randomUUID().toString()
            val r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (r == TextToSpeech.ERROR) {
                Log.e(TAG, "Android speak ERROR")
                false
            } else {
                Log.i(TAG, "Spoke via Android TTS")
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Android speak failed: ${e.message}")
            false
        }
    }

    private fun configureAndroidVoice() {
        val tts = androidTts ?: return
        try {
            // Prefer Indian/Hindi voice when available, fallback to UK English
            val voices = try { tts.voices } catch (_: Exception) { null }
            
            // Try Hindi/Indian first
            val hindi = voices?.firstOrNull { v ->
                v.locale.language == "hi" || 
                (v.locale.country == "IN" && v.locale.language == "en")
            }
            
            val targetVoice = hindi ?: voices?.firstOrNull { v ->
                val n = v.name.lowercase()
                (n.contains("male") || n.contains("gb") || n.contains("uk")) &&
                    !n.contains("female") &&
                    v.locale.language == "en"
            } ?: voices?.firstOrNull {
                it.locale.language == "en" && !it.name.lowercase().contains("female")
            }
            
            if (targetVoice != null) tts.voice = targetVoice
            
            // Set speech rate and pitch for natural Indian Hindi delivery
            val speed = settings.getVoiceSpeed().coerceIn(0.9f, 1.3f)  // Slower is better for Hindi
            val pitch = settings.getVoicePitch().coerceIn(0.9f, 1.1f)  // Natural pitch
            tts.setSpeechRate(speed)
            tts.setPitch(pitch)
        } catch (e: Exception) {
            Log.w(TAG, "configureAndroidVoice: ${e.message}")
        }
    }

    fun stop() {
        bargeIn.stop()
        try { pocket.stop() } catch (_: Exception) {}
        try { geminiTts.stop() } catch (_: Exception) {}
        try { elevenLabs.stop() } catch (_: Exception) {}
        try { piper.stop() } catch (_: Exception) {}
        try { androidTts?.stop() } catch (_: Exception) {}
    }

    fun stopBargeInOnly() {
        try { bargeIn.stop() } catch (_: Exception) {}
    }

    fun shutdown() {
        stop()
        try { scope.cancel() } catch (_: Exception) {}
        try { piper.release() } catch (_: Exception) {}
        try {
            androidTts?.shutdown()
        } catch (_: Exception) {}
        androidTts = null
        androidReady.set(false)
    }

    companion object {
        private const val TAG = "JarvisTTS"
        private const val HUNTER_INIT_WAIT_MS = 8000L
    }
}
