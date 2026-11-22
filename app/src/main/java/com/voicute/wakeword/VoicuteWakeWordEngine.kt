package com.voicute.wakeword

import android.content.Context
import android.util.Log

/**
 * Service adapter for Voicute's upstream ONNX wake-word runtime.
 * Audio capture, inference, and anti-false-trigger gates run locally.
 */
class VoicuteWakeWordEngine(context: Context) {
    private val appContext = context.applicationContext
    @Volatile private var running = false
    private var engine: WakeWordEngine? = null
    private var capture: AudioCapture? = null
    private var inferenceThread: Thread? = null
    // Preserve cooldown/burst history across short listen-cycle restarts.
    private val detection = DetectionLogic()

    @Synchronized
    fun start(onWake: () -> Unit, onError: (() -> Unit)? = null): Boolean {
        if (!stop()) {
            Log.w(TAG, "Start rejected: previous Voicute session is still shutting down")
            return false
        }
        val activeEngine = engine ?: WakeWordEngine(appContext).also { engine = it }
        if (!activeEngine.isLoaded) {
            Log.e(TAG, "Voicute model load failed: ${activeEngine.errorMessage}")
            try { activeEngine.close() } catch (_: Exception) {}
            engine = null
            return false
        }

        val activeCapture = AudioCapture()
        activeCapture.setListener { message ->
            Log.e(TAG, "Voicute microphone error: $message")
            running = false
            onError?.invoke()
        }
        val gates = detection
        capture = activeCapture
        if (!activeCapture.start()) {
            Log.e(TAG, "Voicute microphone failed to initialize; wake listener not armed")
            activeCapture.stop()
            if (!activeCapture.stop()) capture = activeCapture else capture = null
            return false
        }
        // This engine is reused across command cycles. Re-arm the cold-start
        // false-positive guard for every fresh microphone PCM stream.
        activeEngine.resetStartupGuard()
        running = true

        inferenceThread = Thread({
            try {
                Thread.sleep(500L)
                while (running && !Thread.currentThread().isInterrupted) {
                    val startedAt = System.currentTimeMillis()
                    val chunk = activeCapture.readChunk(
                        activeCapture.ringPos,
                        activeEngine.audioSamplesNeeded
                    )
                    var sumSquares = 0.0
                    for (sample in chunk) sumSquares += sample.toDouble() * sample.toDouble()
                    val rms = kotlin.math.sqrt(sumSquares / chunk.size).toFloat()

                    var result: WakeWordEngine.DetectionResult? = null
                    if (rms >= RMS_GATE) result = activeEngine.process(chunk)

                    val now = System.currentTimeMillis()
                    val word = result?.wakeWord ?: ""
                    val probability = result?.probability ?: 0f
                    val consecutiveFrames = result?.recommendedConsFrames ?: DEFAULT_CONSECUTIVE_FRAMES

                    gates.record(probability, word, rms, now)
                    val detected = gates.evaluate(
                        word,
                        probability,
                        rms,
                        THRESHOLD,
                        consecutiveFrames,
                        0,
                        now
                    )
                    if (detected != null) {
                        Log.i(TAG, "Voicute wake detected: $detected score=$probability rms=$rms")
                        running = false
                        onWake()
                        break
                    }

                    val elapsed = System.currentTimeMillis() - startedAt
                    val sleep = INFERENCE_INTERVAL_MS - elapsed
                    if (sleep > 0) Thread.sleep(sleep)
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                running = false
                Log.e(TAG, "Voicute inference loop failed", error)
                try { activeCapture.stop() } catch (_: Exception) {}
                onError?.invoke()
            }
        }, "VoicuteInference").also {
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "Voicute engine active for Hey Jarvis; threshold=$THRESHOLD L1-L4 enabled")
        return true
    }

    fun isRunning(): Boolean = running && capture?.isAlive == true

    @Synchronized
    fun stop(): Boolean {
        running = false
        var captureStopped = true
        try {
            captureStopped = capture?.stop() ?: true
        } catch (e: Exception) {
            Log.w(TAG, "capture stop: ${e.message}")
            captureStopped = false
        }

        val thread = inferenceThread
        try {
            thread?.interrupt()
            if (thread != null && thread !== Thread.currentThread()) thread.join(2500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }

        val inferenceStopped = thread == null || thread === Thread.currentThread() || !thread.isAlive
        if (!captureStopped || !inferenceStopped) {
            Log.e(TAG, "Voicute stop incomplete; retaining session references to prevent overlapping mic/ONNX sessions")
            return false
        }
        capture = null
        inferenceThread = null
        return true
    }

    @Synchronized
    fun release(): Boolean {
        if (!stop()) return false
        try { engine?.close() } catch (e: Exception) { Log.w(TAG, "engine close: ${e.message}") }
        engine = null
        return true
    }

    companion object {
        private const val TAG = "VoicuteWake"
        private const val RMS_GATE = 30f
        private const val THRESHOLD = 0.55f
        private const val DEFAULT_CONSECUTIVE_FRAMES = 3
        private const val INFERENCE_INTERVAL_MS = 30L
    }
}
