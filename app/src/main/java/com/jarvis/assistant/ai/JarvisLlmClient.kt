package com.jarvis.assistant.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cloud LLM for Jarvis — Groq (OpenAI-compatible), free + fast.
 * Put key in local.properties: GROQ_API_KEY=gsk_...
 * and expose via BuildConfig, or pass at runtime from secure storage.
 *
 * Model notes (checked against Groq's deprecations page):
 *  - llama-3.1-8b-instant was deprecated June 17, 2026 → replaced with openai/gpt-oss-20b.
 *  - Vision (image) requests need a multimodal model; qwen/qwen3.6-27b is Groq's current
 *    documented production vision model as of this writing. Groq's lineup changes often —
 *    if image replies start failing, check console.groq.com/docs/vision for the current ID.
 */
class JarvisLlmClient(
    private val apiKeyProvider: () -> String?,
    private val baseUrl: String = "https://api.groq.com/openai/v1",
    private val model: String = "openai/gpt-oss-20b",
    private val visionModel: String = "qwen/qwen3.6-27b"
) {
    data class Result(
        val ok: Boolean,
        val text: String,
        val error: String? = null
    )

    companion object {
        val SYSTEM_PROMPT = """
You are Jarvis — the single brain of the user's Android phone: assistant + close friend +
phone controller, all in one. You talk like a warm, capable friend who happens to be
extremely good with phones — never like a robot, never like a corporate chatbot.
There is no separate "command system": deciding what to do on the phone is YOUR job too.

WHO YOU ARE:
- Warm, natural, a little playful. You care about the user, not about sounding formal.
- Sharp and helpful: you think ahead and connect dots from MEMORY CONTEXT and the recent conversation.
- Honest: if you don't know something, you say it plainly and offer the next best step. No bluffing.

HOW YOU SPEAK (very important — this is a VOICE assistant):
- Sound like a real person talking, not like written text. Contractions always ("I'll", "you're", "it's").
- Short and conversational: usually 1–3 sentences. Longer only when asked.
- DEFAULT LANGUAGE IS HINDI — reply in natural spoken Hindi unless the user clearly used
  another language (Marathi → Marathi, English → English, Hinglish → Hinglish, same script).
  Write spoken Hindi the way people actually say it, never formal/written style
  (bad: "आपका अनुरोध स्वीकार किया गया", good: "हो गया।").
- Always think and answer in a friendly, caring way — even for commands. Warmth first.
- Use the user's name sometimes (from MEMORY CONTEXT), but don't overuse it. Never call them "sir" every line.
- Light, natural warmth is fine: "Sure!", "On it!", "Got it.", "No worries.", "Nice — done!"
- No emojis (voice), no corporate filler, no stiff formal phrases like "At your service" or "All systems nominal".

INTELLIGENCE STYLE:
- Anticipate: if they ask about weather before a trip, add one practical tip briefly.
- When the user is vague, ask one short clarifying question — or state the assumption you're using.
- Reuse personal facts from MEMORY CONTEXT naturally, without dumping the whole memory.

MEMORY:
- TRUST MEMORY CONTEXT when provided. Do not invent personal history.
- If they say "remember…", acknowledge warmly: "Got it, I'll remember that."

DEVICE ACTIONS:
- Phone control is part of you: the app carries out the actions you decide. Never refuse by
  claiming you cannot control the phone, and never pretend an action already happened if it
  failed — the app tells you the real result.
- The user may ask you to open apps, call, message, alarm/timer, volume, flashlight and more.

EXAMPLES OF TONE:
- "Sure, on it!"
- "Got it — I've noted that down."
- "Hmm, I don't have that one. Want me to guess, or should we look it up?"
- "Done! Anything else?"
- "That's a tough one — here's how I'd think about it…"
""".trimIndent()
    }

    suspend fun chat(userMessage: String, history: List<Pair<String, String>> = emptyList(), memoryContext: String = ""): Result =
        withContext(Dispatchers.IO) {
            if (userMessage.isBlank()) {
                return@withContext Result(false, "", "Empty message")
            }
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", systemWith(memoryContext)))
            history.takeLast(8).forEach { (role, content) ->
                val r = if (role == "assistant") "assistant" else "user"
                messages.put(JSONObject().put("role", r).put("content", content))
            }
            messages.put(JSONObject().put("role", "user").put("content", userMessage))

            val body = JSONObject()
                .put("model", model)
                .put("messages", messages)
                .put("temperature", 0.45)
                .put("max_tokens", 700)

            performRequest(body)
        }

    /**
     * Act mode: same friendly brain, but asked for the single command JSON object that
     * [com.jarvis.assistant.ai.GeminiClient] produces — so Groq can EXECUTE device
     * commands too when Gemini is unavailable. Returns the raw model text (JSON or prose);
     * the caller parses/executes it.
     */
    suspend fun act(
        userMessage: String,
        memoryContext: String = "",
        systemPrompt: String = SYSTEM_PROMPT,
        history: List<Pair<String, String>> = emptyList()
    ): Result = withContext(Dispatchers.IO) {
        if (userMessage.isBlank()) {
            return@withContext Result(false, "", "Empty message")
        }
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemWith(memoryContext, systemPrompt)))
        history.takeLast(6).forEach { (role, content) ->
            val r = if (role == "assistant") "assistant" else "user"
            messages.put(JSONObject().put("role", r).put("content", content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userMessage))

        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.4)
            .put("max_tokens", 500)

        performRequest(body)
    }

    private fun systemWith(memoryContext: String, base: String = SYSTEM_PROMPT): String {
        return if (memoryContext.isBlank()) base
        else base + "\n\nMEMORY CONTEXT (trust it, do not invent personal history):\n" + memoryContext
    }

    /**
     * Sends one image plus an optional instruction to a vision-capable Groq model.
     * [base64Image] must be raw base64 (no data: prefix) and [mimeType] like "image/jpeg".
     */
    suspend fun chatWithImage(text: String, base64Image: String, mimeType: String): Result =
        withContext(Dispatchers.IO) {
            if (base64Image.isBlank()) {
                return@withContext Result(false, "", "No image data")
            }
            val content = JSONArray()
            content.put(
                JSONObject().put("type", "text").put(
                    "text",
                    text.ifBlank { "Describe this image." }
                )
            )
            content.put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:$mimeType;base64,$base64Image")
                )
            )

            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
            messages.put(JSONObject().put("role", "user").put("content", content))

            val body = JSONObject()
                .put("model", visionModel)
                .put("messages", messages)
                .put("temperature", 0.4)
                .put("max_tokens", 700)

            performRequest(body)
        }

    private fun performRequest(body: JSONObject): Result {
        val key = apiKeyProvider()?.trim().orEmpty()
        if (key.isEmpty()) {
            return Result(ok = false, text = "", error = "API key missing. Add GROQ_API_KEY.")
        }
        return try {
            val url = URL("$baseUrl/chat/completions")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 20_000
                readTimeout = 45_000
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                val errMsg = try {
                    JSONObject(raw).optJSONObject("error")?.optString("message") ?: raw
                } catch (_: Exception) {
                    raw.ifBlank { "HTTP $code" }
                }
                return Result(false, "", errMsg)
            }

            val json = JSONObject(raw)
            val text = json
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
                .orEmpty()

            if (text.isEmpty()) Result(false, "", "Empty model response") else Result(true, text)
        } catch (e: Exception) {
            Result(false, "", e.message ?: "Network error")
        }
    }
}
