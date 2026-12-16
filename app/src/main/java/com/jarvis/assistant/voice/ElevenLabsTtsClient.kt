package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.util.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Cloud TTS via ElevenLabs — the natural female voice for Jarvis.
 *
 * Setup: https://elevenlabs.io → API key (`sk_...`) → Settings → Cloud API Keys.
 * Optional: paste any voice ID from the ElevenLabs voice library to override.
 *
 * Voice choice (verified against ElevenLabs docs, Dec 2026):
 * ElevenLabs retires their old "Default" premade voices (Rachel, Sarah, Matilda, Adam…)
 * on 31 Dec 2026, and they only work for accounts created before March 2026. A new key
 * pointed at one of those can come back rejected, which sounds exactly like "ElevenLabs
 * doesn't work". So the defaults here are **Infinity** voices: ElevenLabs' permanent,
 * licensed library with an infinite notice period.
 */
class ElevenLabsTtsClient(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private var player: MediaPlayer? = null

    private val settings = SettingsManager(context)

    /** Human-readable reason the last attempt failed, for Settings UI and logs. */
    var lastError: String? = null
        private set

    val isConfigured: Boolean
        get() = apiKey.isNotEmpty()

    /** The voice that will be tried first right now (for display in Settings). */
    val activeVoiceId: String
        get() = voiceCandidates().firstOrNull().orEmpty()

    private val apiKey: String
        get() = settings.getElevenLabsApiKey().trim().ifEmpty { BuildConfig.ELEVENLABS_API_KEY.trim() }

    private val preferFemale: Boolean
        get() = settings.getVoiceType().equals("female", ignoreCase = true)

    /**
     * Voices to try, in order:
     * 1. A voice ID typed in Settings (or ELEVENLABS_VOICE_ID in local.properties)
     * 2. The gender default from Settings → voice type
     * 3. The rest of the library female()/male() chain, in case one is retired
     *
     * A voice ID that the account cannot use answers 400/404, so we move down the list
     * instead of going silent — the same mistake that kept Gemini 404-ing for a week.
     */
    private fun voiceCandidates(): List<String> {
        val explicit = settings.getElevenLabsVoiceId().trim()
            .ifEmpty { BuildConfig.ELEVENLABS_VOICE_ID.trim() }
        val primary = if (preferFemale) FEMALE_VOICE_ID else MALE_VOICE_ID
        val chain = if (preferFemale) FEMALE_FALLBACKS else MALE_FALLBACKS
        return (listOf(explicit, primary) + chain)
            .filter { it.isNotBlank() }
            .distinct()
    }

    /**
     * Synthesize [text] and play it. Returns true if audio started.
     * Call from a background coroutine.
     */
    suspend fun speak(text: String): Boolean = withContext(Dispatchers.IO) {
        lastError = null

        if (!isConfigured) {
            lastError = "ElevenLabs API key missing"
            return@withContext false
        }
        if (text.isBlank()) return@withContext false

        val cleaned = cleanForSpeech(text)
        if (cleaned.isEmpty()) return@withContext false
        val clipped = if (cleaned.length > MAX_CHARS) cleaned.take(MAX_CHARS) else cleaned

        for (voice in voiceCandidates()) {
            when (val attempt = synthesize(voice, clipped)) {
                is Synth.Ok -> {
                    withContext(Dispatchers.Main) { playFile(attempt.file) }
                    return@withContext true
                }
                is Synth.VoiceRejected -> {
                    // This ID is unknown / retired / not shared with the key — next one.
                    lastError = "Voice $voice unavailable (${attempt.reason})"
                    continue
                }
                is Synth.Fatal -> {
                    lastError = attempt.reason
                    return@withContext false
                }
            }
        }

        lastError = lastError ?: "No usable ElevenLabs voice for this account"
        false
    }

    private fun synthesize(voiceId: String, text: String): Synth = try {
        val bodyJson = JSONObject().apply {
            put("text", text)
            put("model_id", MODEL_ID)
            // Flash v2.5 skips number/date/currency normalisation to save latency, which
            // makes times and prices read badly. "on" fixes that.
            put("apply_text_normalization", "on")
            put("voice_settings", JSONObject().apply {
                put("stability", 0.40)
                put("similarity_boost", 0.85)
                put("style", 0.30)
                put("use_speaker_boost", true)
            })
        }

        val request = Request.Builder()
            .url("$BASE_URL/text-to-speech/$voiceId")
            .addHeader("xi-api-key", apiKey)
            .addHeader("Accept", "audio/mpeg")
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) {
                    return Synth.Fatal("ElevenLabs returned empty audio")
                }
                // One cache file per voice: switching female/male never plays a stale clip.
                val cache = File(context.cacheDir, "jarvis_tts_el_${voiceId.take(12)}.mp3")
                cache.writeBytes(bytes)
                return Synth.Ok(cache)
            }

            val err = response.body?.string().orEmpty().take(300)
            Log.e(TAG, "ElevenLabs HTTP ${response.code} voice=$voiceId: $err")

            when (response.code) {
                401 -> Synth.Fatal("ElevenLabs key rejected (401) — re-check it in Settings")
                403 -> Synth.Fatal("ElevenLabs access denied (403) — key lacks text-to-speech permission")
                429 -> Synth.Fatal("ElevenLabs free-tier quota reached (429)")
                400, 404, 422 -> Synth.VoiceRejected("HTTP ${response.code}")
                in 500..599 -> Synth.Fatal("ElevenLabs server error (${response.code})")
                else -> Synth.Fatal("ElevenLabs HTTP ${response.code}")
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "ElevenLabs speak failed: ${e.message}", e)
        Synth.Fatal("ElevenLabs unreachable: ${e.message ?: "network error"}")
    }

    /** Strips the markdown/punctuation that makes speech sound robotic. */
    private fun cleanForSpeech(text: String): String = text
        .replace("**", "")
        .replace("__", "")
        .replace("`", "")
        .replace("...", ", ")
        .replace(" — ", ", ")
        .replace(" – ", ", ")
        .replace("\n", " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun playFile(file: File) {
        stop()
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    try {
                        it.release()
                    } catch (_: Exception) {
                    }
                    if (player === it) player = null
                }
                setOnErrorListener { mp, _, _ ->
                    try {
                        mp.release()
                    } catch (_: Exception) {
                    }
                    if (player === mp) player = null
                    true
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "MediaPlayer failed: ${e.message}")
            player = null
        }
    }

    fun stop() {
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
    }

    private sealed class Synth {
        data class Ok(val file: File) : Synth()
        data class VoiceRejected(val reason: String) : Synth()
        data class Fatal(val reason: String) : Synth()
    }

    companion object {
        private const val TAG = "ElevenLabsTTS"
        private const val BASE_URL = "https://api.elevenlabs.io/v1"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MAX_CHARS = 2500

        /**
         * eleven_flash_v2_5 is ElevenLabs' own recommendation for live voice calls
         * (~100 ms first audio, 32 languages including Hindi, half the price of
         * multilingual v2). Swap to "eleven_multilingual_v2" for maximum lifelike
         * quality at higher latency, or "eleven_v4_turbo" for the most expressive voice.
         */
        private const val MODEL_ID = "eleven_flash_v2_5"

        /** Talia — Warm Soft Guide. Friendly, reassuring, natural for Hinglish. */
        const val FEMALE_VOICE_ID = "OZ0L6eISlOejga3XjDFt"

        /** Eldrin — Crisp British Baritone. Keeps the classic Jarvis feel. */
        const val MALE_VOICE_ID = "6WwXjDDEMyNmFG95zycZ"

        /** Infinity female voices, best-for-assistant first. */
        private val FEMALE_FALLBACKS = listOf(
            "OZ0L6eISlOejga3XjDFt", // Talia   — warm, soft, reassuring
            "QtY3JBOUKEB5xzrRfOKc", // Maisie  — friendly casual neighbour
            "BFd5oBc2DDna33pSi4Gf", // Alicia  — polished global anchor
            "21m00Tcm4TlvDq8ikWAM"  // Rachel  — legacy default, pre-March-2026 accounts only
        )

        /** Infinity male voices, best-for-assistant first. */
        private val MALE_FALLBACKS = listOf(
            "6WwXjDDEMyNmFG95zycZ", // Eldrin  — crisp British baritone
            "gOupLcAkjEnguROwi4oS", // Darian  — warm grounded storyteller
            "pNInz6obpgDQGcFmaJgB"  // Adam    — legacy default, pre-March-2026 accounts only
        )
    }
}
