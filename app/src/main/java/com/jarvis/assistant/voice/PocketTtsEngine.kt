package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Environment
import android.util.Log
import com.getmaya.android.agentic.ondevice.PcmSink
import com.getmaya.android.agentic.ondevice.PocketTtsNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * "Hunter" on-device Hindi voice — the PocketTTS engine extracted from the Maya app
 * (`libpockettts_jni.so`) running the public Hindi model (saryps-labs/pocket-tts-hindi,
 * CC BY 4.0 — Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS).
 *
 * Model files (placed once, ~200 MB, NOT bundled in the APK):
 *   <storage>/Download/pocket-tts/
 *     text_conditioner.onnx, flow_lm_main_int8.onnx, flow_lm_flow_int8.onnx,
 *     mimi_decoder_int8.onnx, tokenizer.model, voice.npy
 *
 * `voice.npy` is a pre-encoded voice prompt: NumPy .npy, dtype '<f4', shape
 * (1, frames, 1024) — BOS frame + Mimi-encoder output (this is the exact format
 * nativeVoiceFromFile() expects).
 *
 * Init is asynchronous (loads ~200 MB of ONNX graphs); [isReady] flips when done.
 * Until then [speakAwait] returns false and the caller falls back to cloud TTS.
 * Process-wide singleton — the native engine must never be loaded twice.
 */
class PocketTtsEngine private constructor(private val app: Context) {

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var lastError: String = ""
        private set

    private var engineId: Long = 0L
    @Volatile
    private var initInProgress = false
    @Volatile
    private var lastAttemptMs = 0L
    private val speakMutex = Mutex()

    @Volatile
    private var cutRequested = false

    @Volatile
    private var activeTrack: AudioTrack? = null

    companion object {
        private const val TAG = "PocketTTS"
        private const val VOICE_NAME = "jarvis"
        private const val SAMPLE_RATE = 24000
        private const val BYTES_PER_SECOND = SAMPLE_RATE * 2 // PCM16 mono

        private const val FILE_TEXT = "text_conditioner.onnx"
        private const val FILE_MAIN = "flow_lm_main_int8.onnx"
        private const val FILE_FLOW = "flow_lm_flow_int8.onnx"
        private const val FILE_DECODER = "mimi_decoder_int8.onnx"
        private const val FILE_TOKENIZER = "tokenizer.model"
        private const val FILE_VOICE = "voice.npy"

        private val REQUIRED_FILES = listOf(
            FILE_TEXT, FILE_MAIN, FILE_FLOW, FILE_DECODER, FILE_TOKENIZER, FILE_VOICE
        )

        @Volatile
        private var shared: PocketTtsEngine? = null

        /** Process-wide shared engine (models are ~200 MB — never load twice). */
        fun shared(context: Context): PocketTtsEngine {
            return shared ?: synchronized(this) {
                shared ?: PocketTtsEngine(context.applicationContext).also { shared = it }
            }
        }
    }

    init {
        startInit()
    }

    /** First directory (of several) that contains every required model file. */
    private fun modelDir(): File? {
        val ext = app.getExternalFilesDir(null)
        val candidates = listOfNotNull(
            File(app.filesDir, "pocket-tts"),
            ext?.let { File(it, "pocket-tts") },
            File(Environment.getExternalStorageDirectory(), "Download/pocket-tts"),
            File(Environment.getExternalStorageDirectory(), "pocket-tts")
        )
        for (dir in candidates) {
            if (dir.isDirectory && dir.canRead() && REQUIRED_FILES.all { File(dir, it).exists() }) return dir
        }
        return null
    }

    /** True when the required model folder is readable from storage. */
    fun hasModelFiles(): Boolean = modelDir() != null

    /** Human-readable status for Settings/Setup UI. */
    fun statusText(): String {
        if (isReady) return "Engine: READY (on-device Hindi voice active)"
        if (initInProgress) return "Engine: loading models…"
        val storageOk = android.os.Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        return when {
            !storageOk -> "Storage permission missing — 'All files access' do taaki Download/pocket-tts padha ja sake"
            modelDir() == null -> "Model files Download/pocket-tts/ me nahi mile"
            lastError.isNotBlank() -> "Engine error: $lastError"
            else -> "Engine: starting…"
        }
    }

    /** Re-attempt loading (e.g. after user granted storage access or copied model files). */
    fun retryInit() = startInit(force = true)

    private fun startInit(force: Boolean = false) {
        synchronized(this) {
            if (isReady || initInProgress) return
            val now = System.currentTimeMillis()
            if (!force && lastAttemptMs != 0L && now - lastAttemptMs < 5000L) return
            initInProgress = true
            lastAttemptMs = now
        }
        Thread({
            try {
                val loadErr = PocketTtsNative.load()
                if (loadErr != null) {
                    lastError = loadErr
                    Log.w(TAG, "native load failed: $loadErr")
                    return@Thread
                }
                val dir = modelDir()
                if (dir == null) {
                    lastError = "model files not found or unreadable (need $REQUIRED_FILES in " +
                        "filesDir/pocket-tts or Download/pocket-tts + All files access)"
                    Log.w(TAG, lastError)
                    return@Thread
                }
                Log.i(TAG, "model dir: ${dir.absolutePath}")
                fun f(name: String) = File(dir, name).absolutePath

                val id = PocketTtsNative.nativeNew(2)
                if (id == 0L) {
                    lastError = "nativeNew failed (out of memory?)"
                    Log.e(TAG, lastError)
                    return@Thread
                }
                fun fail(step: String, code: Int) {
                    lastError = "$step failed (code=$code) " +
                        (PocketTtsNative.nativeLastError(id) ?: "")
                    Log.e(TAG, lastError)
                    try { PocketTtsNative.nativeClose(id) } catch (_: Exception) {}
                }

                if (PocketTtsNative.nativeGraphFromFile(id, PocketTtsNative.GRAPH_TEXT, f(FILE_TEXT)) != 0) {
                    fail("graph:text", -1); return@Thread
                }
                if (PocketTtsNative.nativeGraphFromFile(id, PocketTtsNative.GRAPH_MAIN, f(FILE_MAIN)) != 0) {
                    fail("graph:main", -1); return@Thread
                }
                if (PocketTtsNative.nativeGraphFromFile(id, PocketTtsNative.GRAPH_FLOW, f(FILE_FLOW)) != 0) {
                    fail("graph:flow", -1); return@Thread
                }
                if (PocketTtsNative.nativeGraphFromFile(id, PocketTtsNative.GRAPH_DECODER, f(FILE_DECODER)) != 0) {
                    fail("graph:decoder", -1); return@Thread
                }
                if (PocketTtsNative.nativeTokenizerFromFile(id, f(FILE_TOKENIZER)) != 0) {
                    fail("tokenizer", -1); return@Thread
                }

                val vcode = PocketTtsNative.nativeVoiceFromFile(id, VOICE_NAME, f(FILE_VOICE))
                if (vcode <= 0) {
                    fail("voice", vcode); return@Thread
                }

                // Configure exactly like Maya: temp 0.3, eosThreshold -4.0, auto eos-frames,
                // 1-frame chunks, 50 tokens/chunk, no padding, no terminal punctuation,
                // voiceStateCache 6 (EngineSettings defaults: maxTokensPerChunk=50, 24 kHz).
                if (PocketTtsNative.nativeConfigure(id, 0.3f, -4.0f, -1, 1, 1, 50, false, false, 6) != 0) {
                    fail("configure", -1); return@Thread
                }
                if (PocketTtsNative.nativeReady(id) != 0) {
                    fail("ready", -1); return@Thread
                }
                if (PocketTtsNative.nativeSetVoice(id, VOICE_NAME) != 0) {
                    fail("setVoice", -1); return@Thread
                }
                if (PocketTtsNative.nativePrime(id) != 0) {
                    fail("prime", -1); return@Thread
                }

                engineId = id
                isReady = true
                lastError = ""
                Log.i(TAG, "READY — hunter voice engine online (${dir.absolutePath})")
            } catch (e: Throwable) {
                lastError = "init crashed: ${e.message}"
                Log.e(TAG, lastError, e)
            } finally {
                initInProgress = false
            }
        }, "pockettts-init").start()
    }

    /**
     * Wait up to [timeoutMs] for the initial model load to finish. Returns true when
     * ready. Returns immediately when there is nothing to load (no model files) or
     * when a previous load attempt already failed (so failed engines don't add delay
     * to every utterance).
     */
    suspend fun awaitReady(timeoutMs: Long): Boolean {
        if (isReady) return true
        if (initInProgress) {
            // already loading — just wait below
        } else if (hasModelFiles()) {
            startInit()
        } else {
            return false
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!isReady && initInProgress && System.currentTimeMillis() < deadline) {
            delay(40)
        }
        return isReady
    }

    /**
     * Synthesize + play [text], returning only when playback has drained (or failed).
     * Returns false when the engine isn't ready or synthesis failed — callers then
     * fall back to the next TTS engine. An intentional interruption (stop()/barge-in)
     * is NOT a failure and returns true so callers don't start another voice.
     */
    suspend fun speakAwait(text: String): Boolean {
        if (!isReady) {
            // Retry if models became readable (e.g. user granted all-files access).
            if (hasModelFiles()) startInit()
            return false
        }
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        return withContext(Dispatchers.IO) {
            speakMutex.withLock { speakBlocking(cleaned) }
        }
    }

    private fun speakBlocking(text: String): Boolean {
        val id = engineId
        if (id == 0L) return false
        cutRequested = false

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = try {
            AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                maxOf(minBuf, BYTES_PER_SECOND), // >= 1 s buffer
                AudioTrack.MODE_STREAM,
                0
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack create failed: ${e.message}")
            return false
        }
        activeTrack = track

        // Select the voice exactly like Maya does before each utterance.
        val voiceCode = try { PocketTtsNative.nativeSetVoice(id, VOICE_NAME) } catch (_: Exception) { -1 }
        if (voiceCode != 0) {
            Log.w(TAG, "nativeSetVoice failed (code=$voiceCode)")
            try { track.release() } catch (_: Exception) {}
            activeTrack = null
            return false
        }

        val startedMs = System.currentTimeMillis()
        var bytesWritten = 0L
        var writeFailed = false
        val sink = object : PcmSink {
            override fun onPcm(buffer: ByteArray, length: Int): Boolean {
                if (cutRequested) return false
                try {
                    var off = 0
                    while (off < length) {
                        if (cutRequested) return false
                        val w = track.write(buffer, off, length - off)
                        if (w <= 0) {
                            writeFailed = true
                            return false
                        }
                        if (off == 0) {
                            Aec3Bridge.onPlaybackPcm(buffer, w)
                        } else {
                            Aec3Bridge.onPlaybackPcm(buffer.copyOfRange(off, off + w), w)
                        }
                        off += w
                        bytesWritten += w
                    }
                    // Real-time pacing exactly like Maya's PcmSink (48,000 B/s =
                    // 24 kHz mono PCM16): stay at playback speed instead of dumping
                    // the whole utterance at once, sleeping <= 20 ms per loop so
                    // stop()/barge-in cancels within a frame.
                    val expectedMs = bytesWritten * 1000L / BYTES_PER_SECOND
                    while (!cutRequested) {
                        val lag = expectedMs - (System.currentTimeMillis() - startedMs)
                        if (lag <= 0) break
                        try {
                            Thread.sleep(minOf(lag, 20L))
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return false
                        }
                    }
                    return !cutRequested
                } catch (e: Exception) {
                    writeFailed = true
                    Log.w(TAG, "pcm write failed: ${e.message}")
                    return false
                }
            }
        }

        return try {
            track.play()
            // Feed the played PCM (24 kHz) as the echo reference for AEC3 barge-in.
            Aec3Bridge.startUtterance(track)
            val result = PocketTtsNative.nativeSpeak(id, text.toByteArray(Charsets.UTF_8), sink)
            // Wait for the buffered tail to drain so the mic never opens mid-word.
            val frames = bytesWritten / 2
            val expectedMs = frames * 1000L / SAMPLE_RATE
            val deadline = System.currentTimeMillis() + expectedMs + 2500
            while (!cutRequested &&
                track.playbackHeadPosition < frames &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(40)
            }
            when {
                result == PocketTtsNative.SPOKEN -> true
                // Interrupted via stop()/barge-in: not an error, don't fall back.
                result == PocketTtsNative.CUT && !writeFailed -> true
                else -> {
                    Log.w(TAG, "nativeSpeak result=$result " +
                        (PocketTtsNative.nativeLastError(id) ?: ""))
                    false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "speak failed: ${e.message}")
            false
        } finally {
            Aec3Bridge.endUtterance()
            activeTrack = null
            try { track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
        }
    }

    /** Barge-in / interruption: stop generation + silence immediately. Engine stays alive. */
    fun stop() {
        cutRequested = true
        try {
            val id = engineId
            if (id != 0L) PocketTtsNative.nativeCut(id)
        } catch (_: Exception) {}
        try {
            // stop() (not pause()) so a blocked write() in the PCM sink unblocks
            // immediately — pause() would hang the synth thread until the mutex
            // is never released again.
            activeTrack?.let {
                if (it.state == AudioTrack.STATE_INITIALIZED) it.stop()
            }
        } catch (_: Exception) {}
    }

    /** Full teardown (only on process shutdown paths that won't speak again). */
    fun release() {
        stop()
        try {
            val id = engineId
            if (id != 0L) {
                PocketTtsNative.nativeClose(id)
                engineId = 0L
            }
        } catch (_: Exception) {}
        isReady = false
    }
}
