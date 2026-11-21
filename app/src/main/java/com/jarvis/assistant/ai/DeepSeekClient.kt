package com.jarvis.assistant.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * DeepSeek online brain. API keys are supplied at runtime from encrypted storage;
 * no key is embedded in BuildConfig, source control, or logs.
 */
class DeepSeekClient(
    private val apiKeyProvider: () -> String?,
    private val baseUrl: String = "https://api.deepseek.com",
    private val model: String = "deepseek-flash"
) {
    data class Result(val ok: Boolean, val text: String = "", val error: String? = null)

    suspend fun chat(
        userMessage: String,
        history: List<Pair<String, String>> = emptyList(),
        memoryContext: String = "",
        emotionalGuidance: String = ""
    ): Result = withContext(Dispatchers.IO) {
        if (userMessage.isBlank()) return@withContext Result(false, error = "Empty message")
        val key = apiKeyProvider()?.trim().orEmpty()
        if (key.isBlank()) return@withContext Result(false, error = "DeepSeek API key missing. Add it in Jarvis Settings.")

        val system = buildString {
            append(JarvisLlmClient.SYSTEM_PROMPT)
            if (memoryContext.isNotBlank()) {
                append("\n\nRelevant user memory (use only when helpful; never invent facts):\n")
                append(memoryContext.take(3000))
            }
            if (emotionalGuidance.isNotBlank()) {
                append("\n\nConversational care guidance:\n")
                append(emotionalGuidance.take(600))
            }
            append("\n\nFor device actions, return a structured plan only when the caller explicitly requests planning. Never claim an action succeeded unless Android reports it.")
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
        history.takeLast(8).forEach { (role, content) ->
            if (content.isNotBlank()) messages.put(
                JSONObject().put("role", if (role == "assistant") "assistant" else "user")
                    .put("content", content.take(1200))
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", userMessage.take(8000)))
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.35)
            .put("max_tokens", 700)
            .put("stream", false)

        var connection: HttpURLConnection? = null
        try {
            connection = (URL("${baseUrl.trimEnd('/')}/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val detail = try {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                        ?: JSONObject(raw).optString("message")
                } catch (_: Exception) { raw }
                return@withContext Result(false, error = "DeepSeek HTTP $status: ${detail.take(220)}")
            }
            val content = JSONObject(raw).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty().trim()
            if (content.isBlank()) Result(false, error = "DeepSeek returned an empty response.")
            else Result(true, content)
        } catch (e: Exception) {
            Result(false, error = "DeepSeek request failed: ${e.message ?: "network error"}")
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val DEFAULT_MODEL = "deepseek-flash"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 18_000
    }
}
