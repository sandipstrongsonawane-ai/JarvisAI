package com.jarvis.assistant.voice

import android.util.Log
import com.jarvis.assistant.util.SettingsManager
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Deepgram ASR Client — High-quality speech recognition.
 * 
 * API: https://api.deepgram.com/v1/listen
 * Free tier: Available
 * 
 * Setup:
 * 1. Get API key from https://deepgram.com
 * 2. Add to local.properties: DEEPGRAM_API_KEY=...
 * 
 * Benefits over Android SpeechRecognizer:
 * - Better accuracy (especially for Hindi/Hinglish)
 * - Faster recognition
 * - More reliable
 * - Better noise handling
 */
class DeepgramAsrClient {
    
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    companion object {
        private const val TAG = "DeepgramASR"
        private const val BASE_URL = "https://api.deepgram.com/v1"
    }
    
    /**
     * Transcribe audio bytes to text.
     * 
     * @param audioBytes Audio data (WAV, MP3, etc.)
     * @param apiKey Deepgram API key
     * @param language Language code (en, hi, en-in, hi-in, etc.)
     * @param onComplete Callback with transcribed text
     * @param onError Callback on error
     */
    fun transcribe(
        audioBytes: ByteArray,
        apiKey: String,
        language: String = "en-in",
        onComplete: (String) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        scope.launch {
            try {
                val text = transcribeSync(audioBytes, apiKey, language)
                withContext(Dispatchers.Main) {
                    onComplete(text)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Transcription error: ${e.message}")
                withContext(Dispatchers.Main) {
                    onError?.invoke(e.message ?: "Transcription failed")
                }
            }
        }
    }
    
    /**
     * Synchronous transcription.
     */
    private suspend fun transcribeSync(
        audioBytes: ByteArray,
        apiKey: String,
        language: String
    ): String = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/listen"
        
        val params = mutableMapOf(
            "model" to "nova-2", // Best model
            "language" to language,
            "smart_format" to "true",
            "punctuate" to "true",
            "interim_results" to "false"
        )
        
        val urlWithParams = buildString {
            append(url)
            append("?")
            append(params.entries.joinToString("&") { "${it.key}=${it.value}" })
        }
        
        val request = Request.Builder()
            .url(urlWithParams)
            .header("Authorization", "Token $apiKey")
            .header("Content-Type", "audio/wav")
            .post(audioBytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val error = response.body?.string() ?: "Unknown error"
                throw java.io.IOException("Deepgram API error: ${response.code} - $error")
            }
            
            val json = JSONObject(response.body?.string() ?: "")
            val results = json.optJSONObject("results")
            val channels = results?.optJSONArray("channels")
            val channel = channels?.optJSONObject(0)
            val alternatives = channel?.optJSONArray("alternatives")
            val alternative = alternatives?.optJSONObject(0)
            val transcript = alternative?.optString("transcript") ?: ""
            
            Log.i(TAG, "Transcribed: $transcript")
            transcript
        }
    }
    
    /**
     * Transcribe with custom settings.
     */
    suspend fun transcribeWithSettings(
        audioBytes: ByteArray,
        apiKey: String,
        language: String = "en-in",
        model: String = "nova-2",
        smartFormat: Boolean = true,
        punctuate: Boolean = true
    ): String = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/listen"
        
        val params = mutableMapOf(
            "model" to model,
            "language" to language,
            "smart_format" to smartFormat.toString(),
            "punctuate" to punctuate.toString(),
            "interim_results" to "false"
        )
        
        val urlWithParams = buildString {
            append(url)
            append("?")
            append(params.entries.joinToString("&") { "${it.key}=${it.value}" })
        }
        
        val request = Request.Builder()
            .url(urlWithParams)
            .header("Authorization", "Token $apiKey")
            .header("Content-Type", "audio/wav")
            .post(audioBytes.toRequestBody("audio/wav".toMediaType()))
            .build()
        
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val error = response.body?.string() ?: "Unknown error"
                throw java.io.IOException("Deepgram API error: ${response.code} - $error")
            }
            
            val json = JSONObject(response.body?.string() ?: "")
            val results = json.optJSONObject("results")
            val channels = results?.optJSONArray("channels")
            val channel = channels?.optJSONObject(0)
            val alternatives = channel?.optJSONArray("alternatives")
            val alternative = alternatives?.optJSONObject(0)
            alternative?.optString("transcript") ?: ""
        }
    }
    
    /**
     * Release resources.
     */
    fun release() {
        scope.cancel()
    }
}