package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Base64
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
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var player: MediaPlayer? = null

    var lastError: String? = null
        private set

    val isConfigured: Boolean
        get() = apiKey().isNotBlank()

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

    private fun synthesize(model: String, key: String, text: String): Result {
        return try {
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text",
                        "Say warmly and naturally, like a close caring friend (not robotic, no 'sir'): $text"
                    )))
                }))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", VOICE_NAME)
                            })
                        })
                    })
                })
            }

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

    companion object {
        private const val TAG = "GeminiTTS"
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        // "Aoede" is a warm, natural female voice in Gemini TTS.
        private const val VOICE_NAME = "Aoede"
        private val MODELS = listOf(
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-pro-preview-tts"
        )
    }
}
