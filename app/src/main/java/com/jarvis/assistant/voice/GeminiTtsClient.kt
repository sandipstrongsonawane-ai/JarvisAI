package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.util.Base64
import java.io.BufferedReader
import java.io.InputStreamReader
import android.util.Log
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.util.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Gemini native TTS (generateContent with AUDIO response).
 * Primary voice when Gemini key is set, per product choice.
 */
class GeminiTtsClient(private val context: Context) {

    private val settings = SettingsManager(context)
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var player: MediaPlayer? = null

    /** Live streaming player, so barge-in / stop() can cut it off mid-sentence. */
    @Volatile
    private var activeTrack: AudioTrack? = null

    var lastError: String? = null
        private set

    val isConfigured: Boolean
        get() = apiKey().isNotBlank()

    /**
     * Persona-matched voice. Girlfriend -> Sulafat (warm, soft, close-sounding),
     * friend -> Aoede (breezy), professional -> Kore (firm), funny -> Puck (upbeat).
     */
    private fun voiceName(): String {
        // Use Indian-friendly voices by default
        val custom = settings.getGeminiTtsVoice().trim()
        if (custom.isNotEmpty()) return custom
        // Default to Indian voice for natural Hindi delivery
        return when (settings.getPersona()) {
            "professional" -> "Kore"
            "funny" -> "Puck"
            "girlfriend" -> "Leda"  // Female, Indian-accent friendly
            else -> "Leda"          // friend + default -> warm Indian-friendly voice
        }
    }

    /** Spoken delivery hint, so the voice matches the chosen persona. */
    private fun styleHint(): String = when (settings.getPersona()) {
        "girlfriend" ->
            "softly, warmly and playfully, like a loving girlfriend talking casually " +
                "to someone she is close to"
        "professional" -> "clearly and confidently, in a calm professional tone"
        "funny" -> "with a light, funny, upbeat tone"
        else -> "warmly and naturally, like a close caring friend"
    }

    private fun apiKey(): String {
        val fromSettings = settings.getGeminiApiKey().trim()
        val raw = if (fromSettings.isNotEmpty()) fromSettings else BuildConfig.GEMINI_API_KEY.trim()
        return raw.removePrefix("Bearer ").trim().removeSurrounding("\"").removeSurrounding("'").trim()
    }

    suspend fun speak(text: String): Boolean = withContext(Dispatchers.IO) {
        lastError = null
        val key = apiKey()
        if (key.isBlank()) {
            lastError = "Gemini key missing"
            return@withContext false
        }
        val cleaned = clean(text)
        if (cleaned.isBlank()) return@withContext false

        for (model in MODELS) {
            // Fast path: stream the audio and start speaking on the first chunk.
            // This removes the "wait for the whole sentence to be generated" delay.
            when (val s = streamSpeak(model, key, cleaned)) {
                is Stream.Ok -> return@withContext true
                is Stream.Fatal -> {
                    lastError = s.reason
                    return@withContext false
                }
                is Stream.TryNext -> Log.d(TAG, "stream $model skipped: ${s.reason}")
            }
            // Slow path: one-shot generateContent (also the fallback if SSE is unsupported.
            when (val r = synthesize(model, key, cleaned)) {
                is Result.Ok -> {
                    val played = withContext(Dispatchers.Main) { playAwait(r.file) }
                    return@withContext played
                }
                is Result.TryNext -> {
                    lastError = r.reason
                    continue
                }
                is Result.Fatal -> {
                    lastError = r.reason
                    return@withContext false
                }
            }
        }
        false
    }

    /**
     * Streaming TTS: `:streamGenerateContent?alt=sse` returns the speech as PCM
     * chunks as soon as they are generated, so playback starts immediately instead
     * of waiting for the whole reply. Returns [Stream.Ok] as soon as any audio has
     * actually been played (so we never double-speak by falling back afterwards).
     */
    private suspend fun streamSpeak(model: String, key: String, text: String): Stream {
        var sawAudio = false
        var framesWritten = 0L
        var mine: AudioTrack? = null
        try {
            val req = Request.Builder()
                .url("$BASE/$model:streamGenerateContent?alt=sse&key=$key")
                .addHeader("Content-Type", "application/json")
                .post(ttsBody(text).toString().toRequestBody(JSON))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = apiMessage(resp.body?.string().orEmpty())
                    Log.w(TAG, "TTS stream $model HTTP ${resp.code}: ${msg.take(160)}")
                    return when {
                        resp.code == 401 || resp.code == 403 -> Stream.Fatal("Gemini key rejected (${resp.code})")
                        resp.code == 429 -> Stream.Fatal("Gemini quota limit (429)")
                        resp.code == 404 || (resp.code == 400 && msg.contains("not found", true)) ->
                            Stream.TryNext("$model unavailable")
                        resp.code in 500..599 -> Stream.TryNext("Gemini server ${resp.code}")
                        else -> Stream.TryNext("TTS stream HTTP ${resp.code}")
                    }
                }

                val raw = resp.body?.byteStream() ?: return Stream.TryNext("empty stream")
                val reader = BufferedReader(InputStreamReader(raw, Charsets.UTF_8))
                var rate = 24000
                var channels = AudioFormat.CHANNEL_OUT_MONO
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.substringAfter("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val json = try { JSONObject(payload) } catch (_: Exception) { continue }
                    if (json.has("error")) {
                        if (sawAudio) break
                        return Stream.TryNext(apiMessage(payload).ifBlank { "stream error" })
                    }
                    val parts = json.optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts") ?: continue
                    for (i in 0 until parts.length()) {
                        val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                        val b64 = inline.optString("data", null)
                        if (b64.isNullOrBlank()) continue
                        val mime = inline.optString("mimeType", "")
                        Regex("rate=(\\d+)").find(mime)?.groupValues?.getOrNull(1)
                            ?.toIntOrNull()?.let { rate = it }
                        var pcm = Base64.decode(b64, Base64.DEFAULT)
                        if (pcm.isEmpty()) continue
                        // Gemini sometimes hands back real WAV bytes. Playing a RIFF
                        // header (and a possibly different sample rate / channels) as
                        // raw PCM is exactly what made streaming sound worse than the
                        // old MediaPlayer path — strip the header and honour its format.
                        if (pcm.size >= 12 && String(pcm, 0, 4) == "RIFF") {
                            val fmt = WavFormat.parse(pcm)
                            if (fmt == null) {
                                // Non-PCM WAV we can't feed to AudioTrack safely:
                                // fall back to the one-shot path (old quality).
                                if (!sawAudio) return Stream.TryNext("unsupported WAV format")
                                continue
                            }
                            rate = fmt.sampleRate
                            channels = if (fmt.channels >= 2)
                                AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                            pcm = fmt.data
                            if (pcm.isEmpty()) continue
                        }
                        if (activeTrack == null) {
                            try {
                                val nt = newTrack(rate, channels)
                                nt.play()
                                activeTrack = nt
                                mine = nt
                                Log.i(TAG, "Gemini TTS streaming ($model @ ${rate}Hz)")
                            } catch (e: Exception) {
                                Log.w(TAG, "AudioTrack init failed: ${e.message}")
                                return Stream.TryNext("AudioTrack: ${e.message}")
                            }
                        }
                        val cur = activeTrack ?: continue
                        var off = 0
                        while (off < pcm.size) {
                            val n = cur.write(pcm, off, pcm.size - off)
                            if (n <= 0) break
                            off += n
                        }
                        sawAudio = true
                        framesWritten += pcm.size / 2
                    }
                }

                if (!sawAudio) return Stream.TryNext("no streamed audio")
                val cur = activeTrack
                if (cur != null && framesWritten > 0) {
                    val deadline = System.currentTimeMillis() + 20_000L
                    while (System.currentTimeMillis() < deadline) {
                        // Barge-in / stop() replaced or dropped this track — stop waiting.
                        if (activeTrack !== cur) break
                        val head = cur.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        if (head >= framesWritten) break
                        kotlinx.coroutines.delay(40)
                    }
                    if (activeTrack === cur) {
                        try { cur.stop() } catch (_: Exception) {}
                        activeTrack = null
                    }
                }
                return Stream.Ok
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gemini TTS stream error: ${e.message}")
            return if (sawAudio) Stream.Ok
            else Stream.TryNext("stream: ${e.message ?: "network"}")
        } finally {
            val m = mine
            if (m != null) {
                if (activeTrack === m) activeTrack = null
                try { m.release() } catch (_: Exception) {}
            }
        }
    }

    private fun newTrack(sampleRate: Int, channelMask: Int = AudioFormat.CHANNEL_OUT_MONO): AudioTrack {
        var minBuf = try {
            AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        } catch (_: Exception) { -2 }
        if (minBuf <= 0) minBuf = sampleRate * 2
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            // Headroom so a network burst never starves the mixer (that is the
            // crackle), but small enough that queued audio stays under ~0.5s.
            .setBufferSizeInBytes(maxOf(minBuf * 4, sampleRate))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /** Minimal RIFF/WAVE reader: only uncompressed 16-bit PCM is accepted. */
    private object WavFormat {
        data class Parsed(val sampleRate: Int, val channels: Int, val data: ByteArray)

        fun parse(bytes: ByteArray): Parsed? {
            return try {
                if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF") return null
            var pos = 12
            var rate = 0
            var channels = 0
            var bits = 0
            var dataStart = -1
            var dataSize = 0
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4)
                val size = le32(bytes, pos + 4)
                val body = pos + 8
                when (id) {
                    "fmt " -> {
                        if (body + 16 > bytes.size) return null
                        val formatTag = le16(bytes, body)
                        channels = le16(bytes, body + 2)
                        rate = le32(bytes, body + 4)
                        bits = le16(bytes, body + 14)
                        if (formatTag != 1) return null // compressed audio
                    }
                    "data" -> {
                        dataStart = body
                        dataSize = if (size <= 0 || size > bytes.size - body)
                            bytes.size - body else size
                        break
                    }
                }
                if (size <= 0) break
                pos = body + size + (size and 1)
            }
                if (rate <= 0 || channels <= 0 || bits != 16 || dataStart < 0) return null
                Parsed(rate, channels, bytes.copyOfRange(dataStart, dataStart + dataSize))
            } catch (_: Exception) { null }
        }

        private fun le16(b: ByteArray, i: Int): Int {
            return (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
        }

        private fun le32(b: ByteArray, i: Int): Int {
            return (b[i].toInt() and 0xff) or
                ((b[i + 1].toInt() and 0xff) shl 8) or
                ((b[i + 2].toInt() and 0xff) shl 16) or
                ((b[i + 3].toInt() and 0xff) shl 24)
        }
    }

    private fun ttsBody(text: String): JSONObject = JSONObject().apply {
        put("contents", JSONArray().put(JSONObject().apply {
            put("role", "user")
            put("parts", JSONArray().put(JSONObject().put("text",
                "Say ${styleHint()} (not robotic, no 'sir'), " +
                    "in the same language the text is written in " +
                    "(Hindi, Marathi, English or Hinglish) — do not translate, " +
                    "do not change a single word. If it is Hindi or Hinglish, speak it " +
                    "exactly like a native Indian speaker from India: natural Indian " +
                    "accent and pronunciation, never a foreign/American accent: $text"
            )))
        }))
        put("generationConfig", JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("speechConfig", JSONObject().apply {
                languageFor(text)?.let { put("languageCode", it) }
                put("voiceConfig", JSONObject().apply {
                    put("prebuiltVoiceConfig", JSONObject().apply {
                        put("voiceName", voiceName())
                    })
                })
            })
        })
    }

    private fun synthesize(model: String, key: String, text: String): Result {
        return try {
            val body = ttsBody(text)

            val req = Request.Builder()
                .url("$BASE/$model:generateContent?key=$key")
                .addHeader("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON))
                .build()

            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = apiMessage(raw)
                    Log.w(TAG, "TTS $model HTTP ${resp.code}: ${msg.take(160)}")
                    return when {
                        resp.code == 401 || resp.code == 403 -> Result.Fatal("Gemini key rejected (${resp.code})")
                        resp.code == 429 -> Result.Fatal("Gemini quota limit (429)")
                        resp.code == 404 || (resp.code == 400 && msg.contains("not found", true)) -> Result.TryNext("$model unavailable")
                        resp.code in 500..599 -> Result.TryNext("Gemini server ${resp.code}")
                        else -> Result.TryNext("Gemini TTS HTTP ${resp.code}")
                    }
                }

                val root = JSONObject(raw)
                val parts = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: return Result.TryNext("empty audio response")

                var audioB64: String? = null
                var mime = "audio/wav"
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    audioB64 = inline.optString("data", null)
                    mime = inline.optString("mimeType", mime)
                    if (!audioB64.isNullOrBlank()) break
                }
                if (audioB64.isNullOrBlank()) return Result.TryNext("no audio data")

                val bytes = Base64.decode(audioB64, Base64.DEFAULT)
                if (bytes.isEmpty()) return Result.TryNext("decoded audio empty")

                val out = File(context.cacheDir, "jarvis_gemini_tts.wav")
                if (mime.contains("L16") || mime.contains("pcm", true)) {
                    val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 24000
                    FileOutputStream(out).use { it.write(pcmToWav(bytes, rate)) }
                } else {
                    // mp3/wav/ogg etc - write as-is but keep .wav name; MediaPlayer handles by content
                    val ext = when {
                        mime.contains("mp3", true) -> "mp3"
                        mime.contains("ogg", true) -> "ogg"
                        else -> "wav"
                    }
                    val f = File(context.cacheDir, "jarvis_gemini_tts.$ext")
                    f.writeBytes(bytes)
                    return Result.Ok(f)
                }
                Result.Ok(out)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gemini TTS error: ${e.message}", e)
            Result.TryNext("Gemini TTS unreachable: ${e.message ?: "network"}")
        }
    }

    /**
     * Play and AWAIT completion so callers don't start the STT mic while TTS is
     * still speaking (which caused "aage-piche"/overlapping conversation).
     */
    private suspend fun playAwait(file: File): Boolean = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        stop()
        try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                try { it.release() } catch (_: Exception) {}
                if (player === it) player = null
                if (cont.isActive) cont.resume(true) {}
            }
            mp.setOnErrorListener { m, _, _ ->
                try { m.release() } catch (_: Exception) {}
                if (player === m) player = null
                if (cont.isActive) cont.resume(false) {}
                true
            }
            cont.invokeOnCancellation { try { mp.stop(); mp.release() } catch (_: Exception) {} }
            mp.prepare()
            mp.start()
        } catch (e: Exception) {
            Log.e(TAG, "Gemini TTS play failed: ${e.message}")
            player = null
            if (cont.isActive) cont.resume(false) {}
        }
    }

    fun stop() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        activeTrack?.let { t ->
            activeTrack = null
            try { t.pause() } catch (_: Exception) {}
            try { t.flush() } catch (_: Exception) {}
            try { t.release() } catch (_: Exception) {}
        }
    }

    private fun clean(text: String): String = text
        .replace("**", "").replace("__", "").replace("`", "")
        .replace("...", ", ").replace(" — ", ", ").replace(" – ", ", ")
        .replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        .take(1200)

    private fun apiMessage(raw: String): String = try {
        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
    } catch (_: Exception) { raw.take(160) }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcm.size
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16) // PCM chunk size
        buf.putShort(1) // PCM format
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray())
        buf.putInt(dataSize)
        buf.put(pcm)
        return buf.array()
    }

    private sealed class Result {
        data class Ok(val file: File) : Result()
        data class TryNext(val reason: String) : Result()
        data class Fatal(val reason: String) : Result()
    }

    private sealed class Stream {
        object Ok : Stream()
        data class TryNext(val reason: String) : Stream()
        data class Fatal(val reason: String) : Stream()
    }

    companion object {
        private const val TAG = "GeminiTTS"
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val MODELS = listOf(
            // GA TTS models (v1beta): 130+ languages incl. Hindi, accept languageCode
            // for a proper Indian accent, and stream raw PCM on :streamGenerateContent.
            "gemini-3.8-flash-tts",
            "gemini-3.8-flash-lite-tts",
            // Older preview models kept as fallback if the new IDs are not enabled yet.
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-pro-preview-tts"
        )

        /**
         * BCP-47 languageCode that makes the voice sound INDIAN instead of the
         * default (often American) pronunciation of Hindi/Hinglish words.
         * Returns null when the text is clearly some other language, so Gemini's
         * auto-detection stays in charge.
         */
        fun languageFor(text: String): String? {
            if (text.any { it in '\u0900'..'\u097F' }) return "hi-IN" // Devanagari -> Hindi (India)
            // Other scripts: Gemini's own detection knows them better.
            if (text.any { it in '\u0400'..'\u04FF' } ||
                text.any { it in '\u0600'..'\u06FF' } ||
                text.any { it in '\u4E00'..'\u9FFF' } ||
                text.any { it in '\u3040'..'\u30FF' }
            ) return null
            // This app's users are Indian and Gemini's default for Latin text is an
            // American accent. hi-IN keeps English/Hinglish words naturally Indian.
            return "hi-IN"
        }
    }
}
