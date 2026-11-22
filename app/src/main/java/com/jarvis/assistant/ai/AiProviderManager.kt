package com.jarvis.assistant.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Provider-neutral chat contract. Implementations must never log credentials. */
interface JarvisAiProvider {
    val id: String
    val displayName: String
    suspend fun complete(prompt: String, history: List<Pair<String, String>> = emptyList()): ProviderReply
}

data class ProviderReply(val ok: Boolean, val text: String = "", val error: String? = null)

/** Adapter for any OpenAI Chat Completions-compatible endpoint. */
class OpenAiCompatibleProvider(
    override val id: String,
    override val displayName: String,
    private val apiKey: () -> String?,
    private val baseUrl: () -> String,
    private val model: () -> String,
    private val timeoutMs: Int = 15_000
) : JarvisAiProvider {
    override suspend fun complete(prompt: String, history: List<Pair<String, String>>): ProviderReply =
        withContext(Dispatchers.IO) {
            val key = apiKey()?.trim().orEmpty()
            val endpoint = baseUrl().trim().trimEnd('/')
            val selectedModel = model().trim()
            if (key.isBlank()) return@withContext ProviderReply(false, error = "$displayName API key missing")
            if (!(endpoint.startsWith("https://") || endpoint.startsWith("http://10.0.2.2") || endpoint.startsWith("http://127.0.0.1")) ||
                selectedModel.isBlank() || selectedModel.length > 120) {
                return@withContext ProviderReply(false, error = "Invalid $displayName endpoint or model")
            }
            var connection: HttpURLConnection? = null
            try {
                val messages = JSONArray().put(JSONObject().put("role", "system").put("content", JarvisLlmClient.SYSTEM_PROMPT))
                history.takeLast(8).forEach { (role, content) ->
                    if (content.isNotBlank()) messages.put(JSONObject().put("role", if (role == "assistant") "assistant" else "user").put("content", content.take(1200)))
                }
                messages.put(JSONObject().put("role", "user").put("content", prompt.take(8000)))
                val body = JSONObject().put("model", selectedModel).put("messages", messages)
                    .put("temperature", 0.35).put("max_tokens", 700).put("stream", false)
                connection = (URL("$endpoint/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = timeoutMs.coerceIn(2_000, 30_000)
                    readTimeout = timeoutMs.coerceIn(2_000, 30_000)
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                }
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (status !in 200..299) return@withContext ProviderReply(false, error = "$displayName HTTP $status")
                val text = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                if (text.isBlank()) ProviderReply(false, error = "$displayName returned an empty response")
                else ProviderReply(true, text)
            } catch (_: Exception) {
                ProviderReply(false, error = "$displayName request failed")
            } finally {
                connection?.disconnect()
            }
        }
}

/** Registry keeps routing independent of any vendor. Register any compatible provider at runtime. */
class AiProviderRegistry {
    private val providers = linkedMapOf<String, JarvisAiProvider>()
    fun register(provider: JarvisAiProvider) {
        require(provider.id.matches(Regex("[a-zA-Z0-9_.-]{1,64}"))) { "Invalid provider id" }
        providers[provider.id] = provider
    }
    fun get(id: String): JarvisAiProvider? = providers[id]
    fun all(): List<JarvisAiProvider> = providers.values.toList()
    fun remove(id: String) { providers.remove(id) }
}

/** Tries enabled providers in caller-selected priority order; offline brain remains separate. */
class AiProviderManager(private val registry: AiProviderRegistry) {
    suspend fun complete(prompt: String, priority: List<String>, history: List<Pair<String, String>> = emptyList()): ProviderReply {
        var lastError = "No enabled AI provider is configured"
        for (id in priority.distinct()) {
            val provider = registry.get(id) ?: continue
            val reply = provider.complete(prompt, history)
            if (reply.ok && reply.text.isNotBlank()) return reply
            lastError = reply.error ?: "$id unavailable"
        }
        return ProviderReply(false, error = lastError)
    }
}

/** Bridges existing vendor SDK/client implementations into the provider-neutral registry. */
class FunctionalAiProvider(
    override val id: String,
    override val displayName: String,
    private val handler: suspend (String, List<Pair<String, String>>) -> ProviderReply
) : JarvisAiProvider {
    override suspend fun complete(prompt: String, history: List<Pair<String, String>>): ProviderReply =
        handler(prompt, history)
}
