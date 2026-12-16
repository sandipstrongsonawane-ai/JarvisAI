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
 * JARVIS TTS — ElevenLabs (best, when configured) → Piper (on-device) →
 * Android system TTS (always-available fallback).
 * Never goes fully mute if the device has any TTS engine.
 */
class TextToSpeechHelper(context: Context) {

    private val app = context.applicationContext
    private val settings = SettingsManager(app)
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

    private suspend fun speakAwaitInternal(text: String) {
        val cleaned = text
            .replace("...", ", ")
            .replace(" — ", ", ")
            .replace(" – ", ", ")
            .trim()
        if (cleaned.isEmpty()) return

        // Open the barge-in window while Jarvis speaks (Maya-style interrupt).
        startBargeInWindow()

        // 1. Gemini TTS first (user choice) — uses the same Gemini key/brain.
        if (geminiTts.isConfigured) {
            val ok = try {
                geminiTts.speak(cleaned)
            } catch (e: Exception) {
                Log.e(TAG, "Gemini TTS error: ${e.message}")
                false
            }
            if (ok) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via Gemini TTS")
                return
            }
            Log.w(TAG, "Gemini TTS failed (${geminiTts.lastError}) — trying fallbacks")
            // 2. ElevenLabs only if explicitly enabled.
            if (elevenLabs.isConfigured && settings.getPreferCloudVoice()) {
                val elOk = try { elevenLabs.speak(cleaned) } catch (_: Exception) { false }
                if (elOk) {
                    bargeIn.stop()
                    Log.i(TAG, "Spoke via ElevenLabs")
                    delayFor(cleaned)
                    return
                }
            }
            speakLocal(cleaned)
            bargeIn.stop()
            delayFor(cleaned)
            return
        }

        // No Gemini key: ElevenLabs if enabled, else local.
        if (elevenLabs.isConfigured && settings.getPreferCloudVoice()) {
            val ok = try { elevenLabs.speak(cleaned) } catch (_: Exception) { false }
            if (ok) {
                bargeIn.stop()
                Log.i(TAG, "Spoke via ElevenLabs")
                delayFor(cleaned)
                return
            }
        }

        // 3. Local engines (Piper → Android TTS)
        speakLocal(cleaned)
        bargeIn.stop()
        delayFor(cleaned)
    }

    /** Rough wait so local/ElevenLabs playback finishes before we open the mic. */
    private suspend fun delayFor(text: String) {
        val ms = (text.length * 30L).coerceIn(500L, 3000L)  // Reduced for faster response
        kotlinx.coroutines.delay(ms)
    }

    private fun startBargeInWindow() {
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

    private fun speakAndroid(text: String) {
        val tts = androidTts
        if (tts == null || !androidReady.get()) {
            pending = text
            Log.w(TAG, "Android TTS not ready — queued")
            return
        }
        try {
            configureAndroidVoice()
            tts.stop()
            val id = UUID.randomUUID().toString()
            val r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (r == TextToSpeech.ERROR) Log.e(TAG, "Android speak ERROR")
            else Log.i(TAG, "Spoke via Android TTS")
        } catch (e: Exception) {
            Log.e(TAG, "Android speak failed: ${e.message}")
        }
    }

    private fun configureAndroidVoice() {
        val tts = androidTts ?: return
        try {
            // Prefer UK English male-ish system voice when available
            tts.language = Locale.UK
            val voices = try { tts.voices } catch (_: Exception) { null }
            if (voices != null) {
                val male = voices.firstOrNull { v ->
                    val n = v.name.lowercase()
                    (n.contains("male") || n.contains("gb") || n.contains("uk")) &&
                        !n.contains("female") &&
                        v.locale.language == "en"
                } ?: voices.firstOrNull {
                    it.locale.language == "en" && !it.name.lowercase().contains("female")
                }
                if (male != null) tts.voice = male
            }
            val speed = settings.getVoiceSpeed().coerceIn(0.7f, 1.4f)
            val pitch = settings.getVoicePitch().coerceIn(0.8f, 1.2f)
            tts.setSpeechRate(speed)
            tts.setPitch(pitch)
        } catch (e: Exception) {
            Log.w(TAG, "configureAndroidVoice: ${e.message}")
        }
    }

    fun stop() {
        bargeIn.stop()
        try { geminiTts.stop() } catch (_: Exception) {}
        try { elevenLabs.stop() } catch (_: Exception) {}
        try { piper.stop() } catch (_: Exception) {}
        try { androidTts?.stop() } catch (_: Exception) {}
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
    }
}
