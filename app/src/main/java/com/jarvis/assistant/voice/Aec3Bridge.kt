package com.jarvis.assistant.voice

import android.media.AudioTrack
import android.util.Log
import com.getmaya.android.voice.barge.Aec3Native

/**
 * Software echo cancellation for barge-in: Maya's WebRTC AEC3 wrapper
 * (libmaya_aec3.so — WebRTC BSD-3-Clause, Maya wrapper MIT) fed with the
 * same PCM that Hunter/PocketTTS writes to AudioTrack.
 *
 * Render frames are generated from AudioTrack.playbackHeadPosition and
 * resampled 24 kHz -> 16 kHz, so the echo reference tracks what the speaker
 * is actually playing. When the library is unavailable, or no Hunter utterance
 * is active, [processCapture] returns false and the caller keeps using the
 * raw microphone RMS fallback (hardware VOICE_COMMUNICATION AEC on most phones).
 */
object Aec3Bridge {
    private const val TAG = "Aec3Bridge"
    private const val CAPTURE_RATE = 16000
    private const val CAPTURE_FRAME = 160        // 10 ms at 16 kHz
    private const val SRC_STEP = 240             // 10 ms at 24 kHz
    private const val MAX_QUEUED_FRAMES = 100    // 1 s backlog cap

    private val nativeLock = Any()
    private val queueLock = Any()
    private val sourceLock = Any()

    private var libraryTried = false
    private var libraryFailed = false
    private var handle = 0L

    private var sourcePcm = ShortArray(SRC_STEP * 100)
    private var sourceLen = 0
    private var sourceCursor = 0

    private val renderQueue = ArrayDeque<ShortArray>()
    private val silenceFrame = ShortArray(CAPTURE_FRAME)
    @Volatile private var renderActive = false
    @Volatile private var feeding = false
    private var feederThread: Thread? = null

    /** True once the native AEC3 library loaded and a canceller was created. */
    val isEngineAvailable: Boolean
        get() = ensureHandle() != 0L

    private fun ensureHandle(): Long {
        synchronized(nativeLock) {
            if (handle != 0L) return handle
            if (libraryFailed) return 0L
            if (!libraryTried) {
                libraryTried = true
                try {
                    System.loadLibrary("maya_aec3")
                } catch (t: Throwable) {
                    libraryFailed = true
                    Log.w(TAG, "AEC3 library unavailable: ${t.message}")
                    return 0L
                }
            }
            val h = try {
                Aec3Native.nativeCreate(CAPTURE_RATE)
            } catch (t: Throwable) {
                Log.w(TAG, "nativeCreate failed: ${t.message}")
                0L
            }
            if (h == 0L) {
                libraryFailed = true
                Log.w(TAG, "AEC3 create(16000) returned no handle")
                return 0L
            }
            handle = h
            Log.i(TAG, "WebRTC AEC3 ready (16 kHz)")
            return h
        }
    }

    /** Start an echo-reference window for a 24 kHz Hunter/PocketTTS utterance. */
    fun startUtterance(track: AudioTrack) {
        if (ensureHandle() == 0L) {
            renderActive = false
            return
        }
        synchronized(sourceLock) {
            sourceLen = 0
            sourceCursor = 0
        }
        synchronized(queueLock) { renderQueue.clear() }
        renderActive = true
        feeding = true
        val t = Thread({ runFeeder(track) }, "Aec3RenderFeeder")
        t.isDaemon = true
        feederThread = t
        t.start()
    }

    /** Feed PCM16LE bytes written to AudioTrack (24 kHz mono) into the reference buffer. */
    fun onPlaybackPcm(buffer: ByteArray, length: Int) {
        if (!renderActive) return
        val samples = length / 2
        if (samples <= 0) return
        synchronized(sourceLock) {
            if (sourceLen + samples > sourcePcm.size) {
                val newSize = maxOf(sourcePcm.size * 2, sourceLen + samples)
                sourcePcm = sourcePcm.copyOf(newSize)
            }
            var i = 0
            while (i < samples) {
                val lo = buffer[i * 2].toInt() and 0xFF
                val hi = buffer[i * 2 + 1].toInt()
                sourcePcm[sourceLen + i] = ((hi shl 8) or lo).toShort()
                i++
            }
            sourceLen += samples
        }
    }

    /** Stop the reference window and discard queued echo frames. */
    fun endUtterance() {
        renderActive = false
        feeding = false
        val old = feederThread
        feederThread = null
        old?.interrupt()
        try {
            old?.join(100)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(queueLock) { renderQueue.clear() }
        synchronized(sourceLock) {
            sourceLen = 0
            sourceCursor = 0
        }
    }

    private fun runFeeder(track: AudioTrack) {
        while (feeding) {
            val played = try {
                track.playbackHeadPosition.toLong()
            } catch (_: Exception) {
                0L
            }
            var produced = false
            while (true) {
                var frame: ShortArray? = null
                synchronized(sourceLock) {
                    if (sourceLen - sourceCursor >= SRC_STEP && played >= sourceCursor + SRC_STEP) {
                        frame = resample24kTo16k(sourcePcm, sourceCursor)
                        sourceCursor += SRC_STEP
                    }
                }
                val f = frame ?: break
                synchronized(queueLock) {
                    if (renderQueue.size >= MAX_QUEUED_FRAMES) renderQueue.removeFirst()
                    renderQueue.addLast(f)
                }
                produced = true
            }
            if (produced) continue
            try {
                Thread.sleep(5)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    /** Linear-interpolation resample of one 240-sample 24 kHz block to 160 samples at 16 kHz. */
    private fun resample24kTo16k(src: ShortArray, start: Int): ShortArray {
        val out = ShortArray(CAPTURE_FRAME)
        for (i in 0 until CAPTURE_FRAME) {
            val pos = i * 1.5
            val idx = start + pos.toInt()
            val frac = pos - pos.toInt()
            val a = src[idx].toInt()
            val b = src[idx + 1].toInt()
            out[i] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Run one 10 ms capture frame through AEC3 using the next queued render frame.
     * Returns true only when AEC3 produced a cleaned frame in [out]; otherwise the
     * caller should use raw [mic] energy (AEC3 unavailable or not playing Hunter).
     */
    fun processCapture(mic: ShortArray, out: ShortArray): Boolean {
        if (!renderActive) return false
        val h = ensureHandle()
        if (h == 0L) return false
        val render = synchronized(queueLock) { renderQueue.removeFirstOrNull() } ?: silenceFrame
        return synchronized(nativeLock) {
            try {
                if (Aec3Native.nativeProcessRender(h, render) != 0) {
                    false
                } else {
                    Aec3Native.nativeProcessCapture(h, mic, out) == 0
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AEC3 frame failed: ${t.message}")
                false
            }
        }
    }
}
