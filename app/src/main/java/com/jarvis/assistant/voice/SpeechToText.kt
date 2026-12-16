package com.jarvis.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.io.File
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

class SpeechToText(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null
    private var isListeningContinuously = false
    private var lastWakeMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private val wakeWords = listOf(
        "hey jarvis", "ok jarvis", "okay jarvis", "hi jarvis",
        "hello jarvis", "hey jarwis", "jarvis ji",
        "jarvis", "jarwis", "jaarvis", "jarviz", "jarves", "jarvus",
        "jervis", "jarvish",
        "जार्विस", "जारविस", "जर्विस", "हे जार्विस"
    )

    fun listenOnce(onResult: (String) -> Unit, onError: () -> Unit) {
        // Full stop: clear pending continuous restarts too, otherwise a stale delayed
        // restartContinuous() runnable can steal the mic during command capture.
        isListeningContinuously = false
        mainHandler.removeCallbacksAndMessages(null)
        stopInternal()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.e("SpeechToText", "SpeechRecognizer not available on this device")
            mainHandler.post(onError)
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer?.setRecognitionListener(simpleListener(onResult, onError))
        recognizer?.startListening(buildIntent(forWakeWord = false))
    }

    /**
     * Deepgram command capture: record mic audio (16 kHz mono), stop on trailing
     * silence or max duration, encode WAV, transcribe via Deepgram nova-2.
     * Used when the user configured a Deepgram key + enabled it in settings.
     * On any failure the caller should fall back to [listenOnce].
     */
    fun listenOnceDeepgram(
        apiKey: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        isListeningContinuously = false
        mainHandler.removeCallbacksAndMessages(null)
        stopInternal()
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            mainHandler.post { onError("Microphone permission denied") }
            return
        }
        Thread({
            try {
                val wav = captureWav(maxMs = 10_000, silenceMs = 1_200)
                if (wav == null || wav.size < 64_000) {
                    mainHandler.post { onError("No usable audio captured") }
                    return@Thread
                }
                DeepgramAsrClient().transcribe(
                    audioBytes = wav,
                    apiKey = apiKey,
                    language = "hi", // nova-2 handles Hinglish well with hi
                    onComplete = { text ->
                        if (text.isNotBlank()) onResult(text)
                        else mainHandler.post { onError("Empty transcript") }
                    },
                    onError = { err -> mainHandler.post { onError(err) } }
                )
            } catch (e: Exception) {
                Log.e("SpeechToText", "Deepgram capture failed: ${e.message}")
                mainHandler.post { onError(e.message ?: "capture failed") }
            }
        }, "DeepgramCapture").start()
    }

    /** Record until trailing silence or maxMs; returns a WAV byte array. */
    private fun captureWav(maxMs: Int, silenceMs: Int): ByteArray? {
        val rate = 16000
        val minBuf = android.media.AudioRecord.getMinBufferSize(
            rate,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val rec = android.media.AudioRecord(
            android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            rate,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 4096)
        )
        if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        val chunk = ShortArray(1600) // 100 ms
        val out = java.io.ByteArrayOutputStream()
        rec.startRecording()
        val start = System.currentTimeMillis()
        var speechSeen = false
        var silenceStart = 0L
        try {
            while (System.currentTimeMillis() - start < maxMs) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                val bytes = ByteArray(n * 2)
                var sum = 0.0
                for (i in 0 until n) {
                    val v = chunk[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    sum += v.toDouble() * v
                }
                out.write(bytes)
                val rms = kotlin.math.sqrt(sum / n)
                if (rms > 400) {
                    speechSeen = true
                    silenceStart = 0
                } else if (speechSeen) {
                    if (silenceStart == 0L) silenceStart = System.currentTimeMillis()
                    else if (System.currentTimeMillis() - silenceStart > silenceMs) break
                }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
        val pcm = out.toByteArray()
        if (pcm.isEmpty()) return null
        return wrapWav(pcm, rate)
    }

    private fun wrapWav(pcm: ByteArray, rate: Int): ByteArray {
        val h = ByteArray(44)
        fun le16(v: Int, o: Int) { h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte() }
        fun le32(v: Int, o: Int) {
            h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte()
            h[o + 2] = ((v shr 16) and 0xFF).toByte(); h[o + 3] = ((v shr 24) and 0xFF).toByte()
        }
        h[0] = 'R'.code.toByte(); h[1] = 'I'.code.toByte(); h[2] = 'F'.code.toByte(); h[3] = 'F'.code.toByte()
        le32(36 + pcm.size, 4)
        h[4] = 'W'.code.toByte(); h[5] = 'A'.code.toByte(); h[6] = 'V'.code.toByte(); h[7] = 'E'.code.toByte()
        h[8] = 'f'.code.toByte(); h[9] = 'm'.code.toByte(); h[10] = 't'.code.toByte(); h[11] = ' '.code.toByte()
        le32(16, 12); le16(1, 14); le16(1, 16); le32(rate, 20); le32(rate * 2, 24)
        le16(2, 28); le16(16, 30)
        h[32] = 'd'.code.toByte(); h[33] = 'a'.code.toByte(); h[34] = 't'.code.toByte(); h[35] = 'a'.code.toByte()
        le32(pcm.size, 40)
        return h + pcm
    }

    fun listenContinuous(onWakeWordDetected: (trailingCommand: String) -> Unit) {
        if (isListeningContinuously) return
        isListeningContinuously = true
        startContinuousSession(onWakeWordDetected)
    }

    fun isListening(): Boolean = isListeningContinuously

    private fun startContinuousSession(onWakeWordDetected: (String) -> Unit) {
        if (!isListeningContinuously) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            private var triggeredThisSession = false

            override fun onPartialResults(partialResults: Bundle?) {
                if (triggeredThisSession) return
                val heard = bestTranscript(partialResults).lowercase().trim()
                if (heard.isBlank()) return
                tryFireWake(heard, onWakeWordDetected) { triggeredThisSession = true }
            }

            override fun onResults(results: Bundle?) {
                if (!triggeredThisSession) {
                    val heard = bestTranscript(results).lowercase().trim()
                    Log.d("SpeechToText", "Final heard: $heard")
                    tryFireWake(heard, onWakeWordDetected) { triggeredThisSession = true }
                }
                restartContinuous(onWakeWordDetected)
            }

            override fun onError(error: Int) {
                Log.d("SpeechToText", "Recognizer error: $error")
                restartContinuous(onWakeWordDetected, error)
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer?.startListening(buildIntent(forWakeWord = true))
    }

    private fun tryFireWake(
        heard: String,
        onWakeWordDetected: (String) -> Unit,
        onFired: () -> Unit
    ) {
        val now = System.currentTimeMillis()
        if (now - lastWakeMs < 2200) return
        val match = findWakeWord(heard) ?: return
        lastWakeMs = now
        onFired()
        val trailing = extractTrailing(heard, match)
        Log.d("SpeechToText", "Wake matched=$match trailing=$trailing")
        onWakeWordDetected(trailing)
    }

    private fun findWakeWord(heard: String): String? {
        for (w in wakeWords.sortedByDescending { it.length }) {
            if (matchesWake(heard, w)) return w
        }
        return null
    }

    private fun matchesWake(heard: String, wake: String): Boolean {
        if (heard == wake) return true
        if (heard.startsWith("$wake ")) return true
        if (heard.endsWith(" $wake")) return true
        if (heard.contains(" $wake ")) return true
        if (wake.length >= 4 && heard.contains(wake)) return true
        return false
    }

    private fun extractTrailing(heard: String, wake: String): String {
        val idx = heard.indexOf(wake)
        if (idx < 0) return ""
        return heard.substring(idx + wake.length).trim().trimStart(',', '.', ' ')
    }

    private fun restartContinuous(onWakeWordDetected: (String) -> Unit, error: Int = -1) {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        if (!isListeningContinuously) return

        // Avoid beep/listen loops when recognizer is unavailable or permission/audio is broken.
        val fatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
            error == SpeechRecognizer.ERROR_AUDIO ||
            error == SpeechRecognizer.ERROR_CLIENT
        if (fatal) {
            Log.w("SpeechToText", "Stopping continuous listen due to STT error=$error")
            isListeningContinuously = false
            return
        }

        val delayMs = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 1200L
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> 1800L
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> 2500L
            else -> 1500L
        }
        mainHandler.postDelayed({
            if (isListeningContinuously) startContinuousSession(onWakeWordDetected)
        }, delayMs)
    }

    fun stopContinuous() {
        isListeningContinuously = false
        mainHandler.removeCallbacksAndMessages(null)
        stopInternal()
    }

    private fun stopInternal() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun simpleListener(onResult: (String) -> Unit, onError: () -> Unit) =
        object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                onResult(bestTranscript(results))
            }
            override fun onError(error: Int) = onError()
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }

    private fun bestTranscript(results: Bundle?): String {
        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return ""
        if (matches.isEmpty()) return ""
        val boost = listOf(
            "jarvis", "screen", "analyze", "analyse", "weather", "mausam",
            "remember", "macro", "whatsapp", "call", "brief", "morning",
            "chrome", "bluetooth", "flashlight", "volume", "alarm"
        )
        return matches.filter { it.isNotBlank() }.maxByOrNull { m ->
            val lower = m.lowercase()
            var score = m.length
            boost.forEach { if (lower.contains(it)) score += 40 }
            score
        } ?: matches.first()
    }

    private fun buildIntent(forWakeWord: Boolean) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN")
        if (forWakeWord) {
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300L)
        } else {
            // Long window so reactor/command is not cut after ~2s
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 6000L)
        }
    }

    fun destroy() {
        isListeningContinuously = false
        mainHandler.removeCallbacksAndMessages(null)
        stopInternal()
    }

    /***
     * Vosk offline STT (stub — model assets bundled, falls back to Google STT).
     * 
     * Thevosk-model-small-hi-0.22 is bundled in assets. If present, this function
     * will attempt Vosk recognition; on any error or missing model it falls back
     * to the Google SpeechRecognizer path already wired in [listenOnce].
     * 
     * @param apiKey Not used (offline).
     * @param onResult Called with the recognized text when listening finishes.
     * @param onError Called if microphone permission is denied or Vosk is unavailable.
     */
    fun listenOnceVosk(apiKey: String, onResult: (String) -> Unit, onError: () -> Unit) {
        isListeningContinuously = false
        mainHandler.removeCallbacksAndMessages(null)
        stopInternal()

        // Check microphone permission
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.e("SpeechToText", "Microphone permission denied for Vosk STT")
            mainHandler.post(onError)
            return
        }

        // Check if Vosk model exists in assets/cached dir
        val modelDir = context.getFilesDir()
        val modelFile = modelDir?.let { File(it, "vosk-model-small-hi-0.22") } ?: File(context.cacheDir, "vosk-model-small-hi-0.22")
        val modelList = try { context.assets.list("vosk") } catch (_: Exception) { emptyArray<String>() }
        val modelInAssets = modelList?.toList()?.contains("vosk-model-small-hi-0.22.zip") ?: false

        if (!modelFile.exists() && !modelInAssets) {
            Log.w("SpeechToText", "Vosk model not found — falling back to Google STT")
            // Fall through to Google STT below
            listenOnce(onResult, onError)
            return
        } else {
            Log.i("SpeechToText", "Vosk model available — attempting offline recognition")
            // TODO: implement full Vosk recognition here; for now fallback to Google
            Log.w("SpeechToText", "Vosk offline STT not yet fully wired — using Google fallback")
            listenOnce(onResult, onError)
            return
        }
    }
}
