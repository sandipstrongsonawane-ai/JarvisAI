package com.jarvis.assistant.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.jarvis.assistant.util.SettingsManager
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Female-first Android TTS. Cloud/API text is spoken through this same path.
 * The bundled Piper model is male-only, so it is intentionally not selected.
 */
class TextToSpeechHelper(context: Context) {
    private val app = context.applicationContext
    private val settings = SettingsManager(app)
    private var androidTts: TextToSpeech? = null
    private val androidReady = AtomicBoolean(false)
    private val androidSpeechActive = AtomicBoolean(false)
    @Volatile private var activeAndroidUtteranceId: String? = null
    private val cloudRequestActive = AtomicBoolean(false)
    private val speechGeneration = AtomicInteger(0)
    private val cloudTts = ElevenLabsTtsClient(app)
    private val speechScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: String? = null
    private val speechQueue = java.util.ArrayDeque<String>()
    private val queueHandler = Handler(Looper.getMainLooper())
    private var queuePlaybackActive = false
    private var queuedUtteranceInFlight = false
    private val queueAdvanceRunnable = object : Runnable {
        override fun run() = advanceQueuedSpeech()
    }

    init {
        // The user explicitly requested a female default; migrate the old male default.
        if (settings.getVoiceType() != "female") settings.setVoiceType("female")
        androidTts = TextToSpeech(app) { status ->
            if (status == TextToSpeech.SUCCESS) {
                androidReady.set(true)
                configureAndroidVoice()
                pending?.let { queued ->
                    pending = null
                    startSpeech(queued)
                }
                Log.i(TAG, "Android TTS ready")
            } else {
                Log.e(TAG, "Android TTS init failed: $status")
            }
        }
        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == activeAndroidUtteranceId) androidSpeechActive.set(true)
            }
            override fun onDone(utteranceId: String?) {
                finishAndroidUtterance(utteranceId)
            }
            override fun onError(utteranceId: String?) {
                finishAndroidUtterance(utteranceId)
                Log.e(TAG, "Android TTS utterance error")
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                finishAndroidUtterance(utteranceId)
            }
        })
    }

    /** Immediate assistant response: preempts any current speech and clears stale announcements. */
    fun speak(text: String) {
        clearQueuedSpeech()
        startSpeech(text)
    }

    /** Non-interrupting announcement path for incoming calls and proactive alerts. */
    fun speakQueued(text: String) {
        val cleaned = cleanText(text)
        if (cleaned.isEmpty()) return
        if (speechQueue.size >= MAX_QUEUED_ANNOUNCEMENTS) speechQueue.removeFirst()
        speechQueue.addLast(cleaned)
        if (!queuePlaybackActive) {
            queuePlaybackActive = true
            advanceQueuedSpeech()
        }
    }

    private fun startSpeech(text: String) {
        val cleaned = cleanText(text)
        if (cleaned.isEmpty()) return
        val generation = speechGeneration.incrementAndGet()
        if (settings.getPreferCloudVoice() && cloudTts.isConfigured) {
            cloudRequestActive.set(true)
            speechScope.launch {
                try {
                    // Cancel any older cloud request before starting this utterance.
                    cloudTts.stop()
                    stopAndroidSpeech()
                    val started = cloudTts.speak(cleaned)
                    if (!started && generation == speechGeneration.get()) {
                        Log.w(TAG, "ElevenLabs unavailable; falling back to installed Android TTS voice")
                        speakAndroid(cleaned)
                    }
                } catch (e: Exception) {
                    if (generation == speechGeneration.get()) {
                        Log.w(TAG, "Cloud TTS failed; falling back to Android TTS: ${e.message}", e)
                        speakAndroid(cleaned)
                    }
                } finally {
                    if (generation == speechGeneration.get()) cloudRequestActive.set(false)
                }
            }
        } else {
            cloudTts.stop()
            cloudRequestActive.set(false)
            speakAndroid(cleaned)
        }
    }

    private fun cleanText(text: String): String = text.replace("...", ", ")
        .replace(" — ", ", ")
        .replace(" – ", ", ")
        .trim()

    private fun advanceQueuedSpeech() {
        if (!queuePlaybackActive) return
        if (isPlaybackActive()) {
            queueHandler.postDelayed(queueAdvanceRunnable, QUEUE_POLL_INTERVAL_MS)
            return
        }
        queuedUtteranceInFlight = false
        if (speechQueue.isEmpty()) {
            queuePlaybackActive = false
            return
        }
        queuedUtteranceInFlight = true
        startSpeech(speechQueue.removeFirst())
        queueHandler.postDelayed(queueAdvanceRunnable, QUEUE_POLL_INTERVAL_MS)
    }

    private fun isPlaybackActive(): Boolean =
        cloudRequestActive.get() || cloudTts.isPlaying() || androidSpeechActive.get() || pending != null

    private fun clearQueuedSpeech() {
        queueHandler.removeCallbacks(queueAdvanceRunnable)
        speechQueue.clear()
        queuePlaybackActive = false
        queuedUtteranceInFlight = false
    }

    private fun speakAndroid(text: String) {
        val tts = androidTts
        if (tts == null || !androidReady.get()) {
            pending = text
            Log.w(TAG, "Android TTS not ready — queued")
            return
        }
        try {
            stopAndroidSpeech()
            if (!configureAndroidVoice(text)) {
                Log.e(TAG, "No compatible Android TTS language/voice is available; cannot speak")
                return
            }
            val id = UUID.randomUUID().toString()
            activeAndroidUtteranceId = id
            androidSpeechActive.set(true)
            val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (result == TextToSpeech.ERROR) {
                finishAndroidUtterance(id)
                Log.e(TAG, "Android speak ERROR")
            } else {
                Log.i(TAG, "Spoke using female-first Android voice locale=${ReplyLanguageDetector.detect(text)}")
            }
        } catch (e: Exception) {
            activeAndroidUtteranceId = null
            androidSpeechActive.set(false)
            Log.e(TAG, "Android speak failed: ${e.message}", e)
        }
    }

    private fun finishAndroidUtterance(utteranceId: String?) {
        if (utteranceId != null && utteranceId == activeAndroidUtteranceId) {
            activeAndroidUtteranceId = null
            androidSpeechActive.set(false)
        }
    }

    private fun stopAndroidSpeech() {
        activeAndroidUtteranceId = null
        androidSpeechActive.set(false)
        try { androidTts?.stop() } catch (_: Exception) {}
    }

    private fun configureAndroidVoice(text: String = ""): Boolean {
        val tts = androidTts ?: return false
        return try {
            var locale = ReplyLanguageDetector.detect(text)
            var languageResult = tts.setLanguage(locale)
            // Marathi TTS is not installed on every Android image. Prefer Hindi as the
            // closest supported Indian-language fallback before switching to device English.
            if ((languageResult == TextToSpeech.LANG_MISSING_DATA ||
                    languageResult == TextToSpeech.LANG_NOT_SUPPORTED) &&
                locale.language == "mr"
            ) {
                locale = Locale("hi", "IN")
                languageResult = tts.setLanguage(locale)
            }
            val voices = tts.voices.orEmpty()
            val femaleVoices = voices.filter { voiceNameSuggestsFeminine(it.name) }
            val femaleVoice = femaleVoices
                .filter { it.locale.language.equals(locale.language, ignoreCase = true) }
                .sortedWith(
                    compareByDescending<Voice> { it.locale.country.equals(locale.country, ignoreCase = true) }
                        .thenByDescending { it.quality }
                )
                .firstOrNull()
                // Keep one consistent feminine speaker when this device lacks a Hindi/Marathi
                // voice: prefer an Indian English voice, then the best installed female voice.
                ?: femaleVoices
                    .sortedWith(
                        compareByDescending<Voice> {
                            it.locale.language.equals("en", ignoreCase = true) &&
                                it.locale.country.equals("IN", ignoreCase = true)
                        }.thenByDescending { it.quality }
                    )
                    .firstOrNull()

            if (femaleVoice == null) {
                Log.e(TAG, "No identifiable female Android voice is installed; refusing male/system-default fallback")
                return false
            }

            tts.voice = femaleVoice
            val selectedLanguage = tts.setLanguage(femaleVoice.locale)
            if (selectedLanguage == TextToSpeech.LANG_MISSING_DATA ||
                selectedLanguage == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                Log.e(TAG, "Selected female voice locale is unavailable: ${femaleVoice.locale}")
                return false
            }
            Log.i(TAG, "Selected female TTS voice=${femaleVoice.name} locale=${femaleVoice.locale}")
            tts.setSpeechRate(settings.getVoiceSpeed().coerceIn(0.7f, 1.4f))
            tts.setPitch(settings.getVoicePitch().coerceIn(0.8f, 1.2f))
            true
        } catch (e: Exception) {
            Log.w(TAG, "configureAndroidVoice: ${e.message}", e)
            false
        }
    }

    private fun voiceNameSuggestsFeminine(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return listOf(
            "female", "woman", "feminine", "samantha", "zira", "jenny",
            "aria", "sara", "karen", "moira", "tessa", "susan", "veena",
            "lekha", "neerja", "hi-in-x-hia", "en-in-x-ene", "en-in-x-ena",
            "en-us-x-sfg", "en-us-x-tpf"
        ).any { lower.contains(it) }
    }

    fun isSpeaking(): Boolean =
        isPlaybackActive() || speechQueue.isNotEmpty() || queuedUtteranceInFlight

    fun stop() {
        clearQueuedSpeech()
        speechGeneration.incrementAndGet()
        pending = null
        cloudRequestActive.set(false)
        androidSpeechActive.set(false)
        try { cloudTts.stop() } catch (_: Exception) {}
        stopAndroidSpeech()
    }

    fun shutdown() {
        stop()
        speechScope.cancel()
        try { androidTts?.shutdown() } catch (_: Exception) {}
        androidTts = null
        androidReady.set(false)
    }

    companion object {
        private const val TAG = "JarvisTTS"
        private const val MAX_QUEUED_ANNOUNCEMENTS = 8
        private const val QUEUE_POLL_INTERVAL_MS = 250L
    }
}
