package com.jarvis.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Maya-style barge-in.
 *
 * Listens on a VOICE_COMMUNICATION AudioRecord source (device echo cancellation
 * on most phones) while Jarvis is speaking. When Hunter/PocketTTS is playing,
 * capture frames also pass through WebRTC AEC3 via [Aec3Bridge] so Jarvis's own
 * voice doesn't self-trigger; if AEC3 is unavailable we fall back to raw RMS.
 * If the user talks over Jarvis — sustained speech energy above threshold for
 * SUSTAIN_MS — the callback fires so the caller can stop TTS and open the mic.
 */
class BargeInDetector(private val context: Context) {

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    /** Speech-vs-idle noise gate; raise if Jarvis's own voice triggers it. */
    @Volatile
    var thresholdRms: Double = 1800.0

    fun isRunning(): Boolean = running.get()

    fun start(onBargeIn: () -> Unit) {
        if (running.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // Caller must hold RECORD_AUDIO; skip silently otherwise.
            return
        }
        // Without the echo canceller, Jarvis's own speaker output would trip the
        // RMS gate and cut its reply after 1-2 seconds. Only run barge-in when
        // AEC3 is actually available; otherwise let Jarvis finish speaking.
        if (!Aec3Bridge.isEngineAvailable) {
            Log.i(TAG, "BargeIn skipped — AEC3 unavailable (won't risk self-cut)")
            return
        }
        running.set(true)
        val t = Thread({ runLoop(onBargeIn) }, "BargeInDetector")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
    }

    private fun runLoop(onBargeIn: () -> Unit) {
        var record: AudioRecord? = null
        try {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return
            val bufSize = maxOf(minBuf, 4096)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, // enables HW AEC where present
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "BargeIn: AudioRecord not initialized")
                return
            }
            val samples = ShortArray(160) // 10 ms frames (AEC3 native frame size)
            val clean = ShortArray(160)
            record.startRecording()
            var sustainedFrames = 0
            val sustainNeeded = SUSTAIN_MS / 10
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val read = record.read(samples, 0, samples.size)
                if (read <= 0) continue
                // Only judge the AEC3-cleaned signal; raw mic samples contain
                // Jarvis's own playback and would self-trigger immediately.
                if (read != samples.size || !Aec3Bridge.processCapture(samples, clean)) continue
                val frame = clean
                var sum = 0.0
                for (i in 0 until read) {
                    val s = frame[i].toDouble()
                    sum += s * s
                }
                val rms = sqrt(sum / read)
                if (rms >= thresholdRms) {
                    sustainedFrames++
                    if (sustainedFrames >= sustainNeeded) {
                        Log.i(TAG, "Barge-in detected (rms=$rms)")
                        sustainedFrames = 0
                        running.set(false) // one utterance fires once
                        try { onBargeIn() } catch (_: Exception) {}
                        return
                    }
                } else {
                    sustainedFrames = 0
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "BargeIn loop ended: ${e.message}")
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            running.set(false)
        }
    }

    companion object {
        private const val TAG = "BargeIn"
        private const val SUSTAIN_MS = 300  // ~30 frames of 10 ms (less twitchy)
    }
}