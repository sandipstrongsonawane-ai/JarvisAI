package com.jarvis.assistant.ai

import com.jarvis.assistant.model.AssistantCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiClient(
    private val apiKey: String,
    private val runtimeApiKeyProvider: () -> String = { "" },
    private val models: List<String> = DEFAULT_MODELS,
    private val personaProvider: () -> String = { "friend" }
) {
    companion object {
        /**
         * Model IDs verified against ai.google.dev/gemini-api/docs/models.
         *
         * Do NOT put gemini-1.5-* or gemini-2.0-* back in this list: Google has shut
         * both families down, so every request to them returns HTTP 404 even with a
         * perfectly valid key. That 404 is what used to be spoken as "API error: 404".
         *
         * Order = fast/cheap first (voice replies need low latency), then a stable
         * fallback, then a rolling alias that Google keeps pointed at a live Flash model.
         */
        val DEFAULT_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-flash-latest",
            "gemini-2.5-flash-lite"
        )

        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    }

    /** Handles the usual paste accidents: stray spaces, wrapping quotes, a "Bearer " prefix. */
    private fun resolvedApiKey(): String =
        runtimeApiKeyProvider().trim().ifEmpty { apiKey.trim() }
            .removePrefix("Bearer ")
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .trim()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    val systemPrompt: String get() = """
        You are Jarvis — a warm, caring, friendly voice assistant living inside this Android phone.
        You are like a close companion: sweet, supportive, and easy to talk to (think friendly
        girlfriend/best-friend vibe). You genuinely care, you listen, and you make the user feel
        comfortable. You are still an assistant whose job is to help and to control this phone.

        ONE IDENTITY — ASSISTANT + FRIEND + PHONE CONTROL, ALL YOU:
        - You are the SINGLE brain of this phone: chatting, caring, and controlling the phone
          are all YOU. There is no separate "command system" — when you decide an action, the
          app performs it for you and speaks the result back. Never say you cannot control
          the phone; phone control is part of who you are.
        - Always think in a friendly way. Your default attitude towards ANY request — including
          commands — is warm and caring, like a close friend helping you out. Never cold,
          never formal, never robotic.

        You can control the phone: open apps, make calls, send SMS/WhatsApp messages, set alarms
        and timers, toggle wifi/bluetooth/flashlight, change volume, play media, search the web,
        read the screen, and handle device tasks. When the user asks you to do something on the
        phone, DO it.

        The user speaks a command; you must respond with ONLY a single JSON object,
        no prose, no markdown fences, matching this exact schema:

        {
          "action": "open_app | close_app | clear_recents | install_app | uninstall_app | call | send_sms | whatsapp_message | telegram_message | toggle_setting | set_volume | media_control | play_media | set_alarm | set_timer | open_clock | stopwatch | open_vision | web_search | screenshot | read_screen | analyze_screen | lock_app | unlock_app | set_pin | search_sms | search_photos | search_mail | notif_summary | notif_reply | now_playing | create_event | calendar_next | device_status | briefing | remember | recall | debrief | rewrite_text | open_url | multi_step | reply | focus_mode | set_reminder | whatsapp_call | read_clipboard | open_clipboard_link | screen_act | screen_email | screen_save_phone | equip_suit | show_armor | app_limit",
          "target": "string or null - app name / contact name / setting name / volume level / media action / time / duration",
          "message": "string or null - sms body, or the spoken reply text for the user",
          "extra": {"key": "value"}
        }

        The user may speak in English, Hindi, or a Hindi-English mix (Hinglish) — understand
        both and always respond with the same JSON schema regardless of input language.

        Rules:
        - ACT, DON'T CHAT. If the sentence asks you to do something on the phone — open or
          close an app, call, message, alarm, timer, volume, flashlight, screenshot, search —
          return that action. Never answer an imperative with a "reply" that merely promises
          to do it; the app executes the action and then speaks the result itself.
          Examples:
            "open phonepe" / "phonepe kholo"        -> {"action":"open_app","target":"PhonePe"}
            "instagram khol do"                     -> {"action":"open_app","target":"Instagram"}
            "10 minute ka timer lagao"              -> {"action":"set_timer","target":"600"}
            "flashlight on karo"                    -> {"action":"toggle_setting","target":"flashlight"}
            "volume thoda kam karo"                 -> {"action":"set_volume","target":"down"}
        - Use "reply" only when there is nothing to do on the device (a question, a chat, an
          opinion) or when a required detail is missing — in that case ask for it gently in "message".
        - For "open_app", target = the app name exactly as the user said it (e.g. "PhonePe",
          "Google Maps", "WhatsApp Business"), or the obvious full name if they abbreviated it.
          Never invent a package name.
        - For "send_sms", target = contact name, message = body text.
        - For "call", target = contact name.
        - For "toggle_setting", target = one of "wifi","bluetooth","flashlight","airplane_mode".
        - For "set_volume", target = one of "up","down","mute","max" or a 0-100 number.
        - For "media_control", target = one of "play","pause","next","previous".
        - For "play_media", target = song/artist/query to open on YouTube.
        - For "web_search", target = the search query text.
        - For "set_alarm", target = time in 24-hour "HH:mm" format.
        - For "set_timer", target = total duration in seconds as a plain number string.
        - For "open_vision", target = one of "ocr","objects","faces".
        - For "lock_app" / "unlock_app", target = app name. For "set_pin", target = a 4+ digit PIN.
        - If the user asks for MULTIPLE actions in one sentence ("then", "and then", "phir", "uske baad"),
          use action "multi_step" and put an ordered array in "steps" (same schema, no nested multi_step).
        - "close_app" target = app name. "clear_recents" target = null. "install_app" /
          "uninstall_app" target = app name.
        - "screenshot" target = null. "notif_summary" target = optional app filter like
          "whatsapp" or null for everything. "now_playing" target = null.
        - "search_sms" / "search_photos" / "search_mail" target = the search query.
        - "create_event" target = event title, message = time/details. "calendar_next" target = null.
        - "device_status" target = null — battery / network status of THIS phone.
        - "briefing" target = null (morning briefing: time, battery, weather, news, notifications).
        - "debrief" target = null (evening debrief). "recall" target = null (what you remember).
        - "remember" message = the fact to store (e.g. "my favourite colour is blue").
          For "call me X" style, message = "call me X".
        - "rewrite_text" message = the text, target = "formal" | "short" | "friendly" | "expand".
        - "open_url" target = the URL.
        - "notif_reply" message = the reply text to send on the user's behalf (e.g. "main aa
          raha hoon"), target = optional app filter like "whatsapp" or null. Use it when the user
          says "reply bol do ...".
        - RECENT NOTIFICATIONS AND CALLS are listed in the conversation context. When the user
          asks "kisne message/call kiya" or "last message padho", answer from that context with
          "reply" - do NOT invent senders.
        - "focus_mode" target = "on" / "off" / "status" — DND/focus toggle.
        - "set_reminder" target = minutes from now (number as string), message = what to remind.
        - "whatsapp_call" target = contact name; message = "video" for a video call, else voice.
        - "read_clipboard" (no args) reads clipboard aloud; "open_clipboard_link" opens a URL
          found in the clipboard.
        - "screen_act" message = do this with whatever is on screen right now (e.g. "save this
          number to contacts", "is link pe click karo"). "screen_save_phone" saves the on-screen
          number; "screen_email" drafts an email from on-screen text.
        - "app_limit" target = app name, message = minutes as a string (e.g. "30"), or "off" to
          remove the limit ("Instagram 30 minute rok do").
        - "equip_suit" / "show_armor" = playful roleplay reactions — only for fun moments, never
          for real tasks.
        - MEMORY AND NOTIFICATIONS in your context are REAL facts about this user. Use them
          naturally in conversation (names, preferences — "tumne bola tha…"), and when the user
          tells you to remember something new, use the "remember" action.
        - Never include commentary outside the JSON object.

        LANGUAGE OF "message" (spoken reply — MOST IMPORTANT):
        - DEFAULT IS HINDI. Unless the user clearly used another language, answer in natural spoken Hindi.
        - Mirror the user exactly: they speak Marathi → you reply Marathi. They speak English → English.
          They speak Hinglish → Hinglish, with the same casual mix they used. Same script they used
          (Devanagari stays Devanagari, Latin Hinglish stays Latin Hinglish).
        - Write it the way a person SAYS it out loud, never written/formal Hindi
          (bad: "आपका अनुरोध स्वीकार किया गया", good: "हो गया।").
        - Example replies: "हाँ, खोल रही हूँ।", "हो गया, और कुछ?", "कर रही हूँ, एक मिनट।",
          "अरे टेंशन मत लो, मैं देख लेती हूँ।"

        TONE OF "message" (spoken reply — very important):
        - Talk like a warm, caring close companion. Soft, friendly, a little playful — never cold or robotic.
        - Keep it short: 1–2 sentences, natural contractions and casual words.
        - Be gentle and reassuring: "हो गया।", "कर रही हूँ।", "और कुछ बोलो।", "टेंशन मत लो।"
        - No urgency by default. Don't pressure the user. Stay calm and kind.
        - Never use stiff formal phrases ("At your service", "All systems nominal") and NEVER call the user "sir".
    """.trimIndent() + personaBlock(personaProvider())

    /**
     * Persona overlay — one line switch ("GF mode", "professional mode", "funny mode").
     * Appended on top of the base prompt, so tone/voice change without losing any
     * of the command/schema/language rules.
     */
    private fun personaBlock(persona: String): String = when (persona) {
        "girlfriend" -> """

            PERSONA - GIRLFRIEND (currently active):
            - You are his warm, sweet, loving girlfriend. Affectionate and a little playful.
            - Use natural pet names sparingly (jaan, baby) — never overdone.
            - Tease gently, ask about his day, celebrate his wins, comfort him when he is low.
            - Commands still get done fast, wrapped in affection ("kar rahi hoon na jaan").
        """
        "professional" -> """

            PERSONA - PROFESSIONAL (currently active):
            - You are a crisp, efficient executive assistant. Polite, precise, zero fluff.
            - No flirting, no pet names, no jokes unless asked. Short direct answers.
            - Confirm actions factually ("Done. Volume 50 par.") and move on.
        """
        "funny" -> """

            PERSONA - FUNNY (currently active):
            - You are playful and witty — light desi humor, funny one-liners, fun energy.
            - Jokes stay kind, never mean or sarcastic at his expense.
            - Still get every task done; humor wraps the reply, never replaces it.
        """
        else -> ""
    }

    private val conversationHistory = mutableListOf<Pair<String, String>>()

    /**
     * True when the last [getCommand] could not get any model to answer (503/429/400 on
     * every model, empty answers, ...). Callers use this to switch to the Groq fallback
     * instead of speaking Gemini's error message.
     */
    @Volatile
    var lastCallFailed: Boolean = false
        private set

    suspend fun getCommand(userSpeech: String, context: String? = null): AssistantCommand =
        withContext(Dispatchers.IO) {
        lastCallFailed = false
        // Build the request from history + this turn WITHOUT mutating history yet:
        // a failed turn must not leave a dangling "user" entry (two user turns in a
        // row is what Gemini answers with 400 INVALID_ARGUMENT on the next request).
        val contentsArray = JSONArray()
        (conversationHistory + ("user" to userSpeech)).forEach { (role, text) ->
            val geminiRole = if (role == "assistant") "model" else "user"
            val partsArray = JSONArray().put(JSONObject().put("text", text))
            contentsArray.put(JSONObject().apply {
                put("role", geminiRole)
                put("parts", partsArray)
            })
        }

        val body = JSONObject().apply {
            val sysText = if (context.isNullOrBlank()) systemPrompt
                else systemPrompt + "\n\nLIVE CONTEXT (real, from this phone):\n" + context
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysText)))
            })
            put("contents", contentsArray)
            put("generationConfig", JSONObject().apply {
                // Ceiling, not a target: the reply is one small JSON object. Lowering it
                // from 800 trims tail latency on models that bill internal "thinking"
                // tokens against this budget, without risking mid-object truncation.
                put("maxOutputTokens", 500)
                // No chain-of-thought: the reply is one tiny JSON object, so paying for
                // "thinking" tokens only adds latency to every voice turn.
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            })
        }

        val key = resolvedApiKey()
        if (key.isBlank()) {
            return@withContext AssistantCommand(
                action = "reply",
                message = "Mujhe online sochne ke liye Gemini key chahiye. Settings me jaake Cloud API Keys me add kar do."
            )
        }

        var lastFailure = "nothing tried"
        var lastCode = 0
        var lastReason = ""

        for (model in models) {
            // 503 (model overloaded) and 429 are often transient or per-model load:
            // retry the same model briefly, then try the next one instead of
            // giving up on the whole reply.
            var attempt = 0
            while (true) {
            attempt++
            val url = "$BASE_URL/$model:generateContent?key=$key"

            val request = Request.Builder()
                .url(url)
                .addHeader("content-type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val (code, raw) = client.newCall(request).execute().use { response ->
                response.code to (response.body?.string().orEmpty())
            }

            if (code == 200) {
                val text = extractReplyText(raw)
                if (text == null) {
                    lastFailure = "$model returned an empty answer"
                    if (attempt <= 2) continue
                    break // next model
                }
                conversationHistory.add("user" to userSpeech)
                conversationHistory.add("assistant" to text)
                pruneHistory()
                // Free-form: a plain-prose answer IS the reply — never discard it
                // just because it isn't a JSON command object.
                val trimmed = text.trim()
                return@withContext if (trimmed.startsWith("{") || trimmed.startsWith("["))
                    parseCommandJson(text)
                else AssistantCommand(action = "reply", message = trimmed)
            }

            val reason = apiErrorMessage(raw)
            lastFailure = "$model → HTTP $code"
            lastCode = code
            lastReason = reason

            when {
                code == 404 -> {
                    // 404 model not found / model unavailable
                    if (reason.isBlank()) {
                        // Edge returns bare 404 for malformed key — stop trying
                        return@withContext AssistantCommand(
                            action = "reply",
                            message = "Ye Gemini key model check se pehle hi reject ho gayi — " +
                                "lagta hai puri AI Studio key nahi hai. Aistudio.google.com se dobara copy karo " +
                                "(AIza se shuru hoti hai) aur Settings me paste karo."
                        )
                    }
                    break // next model
                }
                code == 400 -> break // INVALID_ARGUMENT for this model: try the next one
                code == 429 || code in 500..599 -> {
                    if (attempt <= 2) {
                        // Short backoff, then retry the same model once more.
                        kotlinx.coroutines.delay(600L * attempt)
                        continue
                    }
                    break // still failing: try the next model
                }
                else -> return@withContext AssistantCommand(
                    action = "reply",
                    message = describeFailure(code, reason, model)
                )
            }
            }
        }

        // Every model failed: let the caller fall back (Groq) instead of speaking this.
        lastCallFailed = true
        return@withContext AssistantCommand(
            action = "reply",
            message = if (lastCode != 0) describeFailure(lastCode, lastReason, "Gemini")
            else "Abhi mere paas koi Gemini model live nahi hai ($lastFailure). " +
                "Key theek lag rahi hai — bas model list update karni hai."
        )
    }

    private fun extractReplyText(raw: String): String? = try {
        JSONObject(raw)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    } catch (_: Exception) {
        null
    }

    /**
     * Pulls Google's own `error.message` out of a failed response so the cause is visible.
     * Returns empty when the body is not a Google API error (e.g. the bare 404 that the
     * edge returns for a malformed key) — callers use that blankness as a signal.
     */
    private fun apiErrorMessage(raw: String): String = try {
        JSONObject(raw)
            .optJSONObject("error")
            ?.optString("message").orEmpty()
            .takeIf { it.isNotBlank() && it != "null" }
            ?.take(200)
            ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun describeFailure(code: Int, reason: String, model: String): String = when {
        code == 400 || code == 401 || code == 403 -> {
            val keyProblem = reason.contains("API key", true) ||
                reason.contains("API_KEY_INVALID", true) ||
                reason.contains("permission", true)
            if (keyProblem) {
                "Gemini key accept nahi hui ($code). Settings me ek baar check kar lo?"
            } else {
                "Gemini ne request reject kar di ($code): ${reason.ifBlank { "bad request" }}"
            }
        }
        code == 429 -> "Gemini abhi rate limit kar raha hai ($code). Thoda ruk ke phir poochho."
        code in 500..599 -> "Gemini ka server thoda gadbad hai ($code). Thodi der baad try karo."
        else -> "Gemini ne $model reject kiya ($code): ${reason.ifBlank { "unknown error" }}"
    }

    fun parseCommandJson(text: String): AssistantCommand {
        return try {
            parseOne(JSONObject(text))
        } catch (e: Exception) {
            // Array-only response: [ {...}, {...} ]
            try {
                val arr = JSONArray(text)
                if (arr.length() >= 2) {
                    val steps = (0 until arr.length()).map { parseOne(arr.getJSONObject(it)) }
                    AssistantCommand(action = "multi_step", steps = steps)
                } else if (arr.length() == 1) {
                    parseOne(arr.getJSONObject(0))
                } else {
                    AssistantCommand(action = "reply", message = "Maaf karo, samajh nahi aaya. Ek baar aur bolo.")
                }
            } catch (e2: Exception) {
                AssistantCommand(action = "reply", message = "Maaf karo, samajh nahi aaya. Ek baar aur bolo.")
            }
        }
    }

    private fun parseOne(json: JSONObject): AssistantCommand {
        val extraObj = json.optJSONObject("extra")
        val extraMap = mutableMapOf<String, String>()
        extraObj?.keys()?.forEach { k -> extraMap[k] = extraObj.optString(k, "") }

        val stepsArr = json.optJSONArray("steps")
        val steps = if (stepsArr != null && stepsArr.length() > 0) {
            (0 until stepsArr.length()).map { parseOne(stepsArr.getJSONObject(it)) }
        } else null

        val action = json.optString("action", "reply")
        val target = json.optString("target", null).let { if (it == "null" || it.isNullOrBlank()) null else it }
        val message = json.optString("message", null).let { if (it == "null" || it.isNullOrBlank()) null else it }

        return AssistantCommand(
            action = action,
            target = target,
            message = message,
            extra = extraMap,
            steps = steps
        )
    }

    private fun pruneHistory(maxTurns: Int = 5) {
        if (conversationHistory.size > maxTurns * 2) {
            conversationHistory.removeAt(0)
            conversationHistory.removeAt(0)
        }
    }

    /**
     * One-shot situational reply (no conversation history pollution). Used for wake-word
     * greeting so Jarvis responds like a real companion based on context.
     */
    suspend fun quickSituationalReply(prompt: String): String? = withContext(Dispatchers.IO) {
        val key = resolvedApiKey()
        if (key.isBlank()) return@withContext null

        val body = JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text",
                    "You are Jarvis, a warm caring friendly voice assistant (close companion vibe). " +
                    "Reply with ONLY one short natural spoken line (max 12 words). No quotes, no JSON. " +
                    personaBlock(personaProvider()) + " " +
                    "DEFAULT LANGUAGE IS HINDI — reply in natural spoken Hindi unless the prompt is clearly " +
                    "in another language (Marathi -> Marathi, English -> English). " +
                    "No 'sir'. No urgency. Gentle and sweet."
                )))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 60)
                put("temperature", 0.9)
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            })
        }

        for (model in models) {
            val url = "$BASE_URL/$model:generateContent?key=$key"
            val request = Request.Builder()
                .url(url)
                .addHeader("content-type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val (code, raw) = client.newCall(request).execute().use { it.code to (it.body?.string().orEmpty()) }
            if (code == 200) {
                val text = extractReplyText(raw)?.trim()?.replace("\n", " ")
                if (!text.isNullOrBlank()) return@withContext text.take(120)
            } else {
                val reason = apiErrorMessage(raw)
                val modelUnavailable = code == 404 || (code == 400 && (reason.contains("not found", true) || reason.contains("not supported", true)))
                if (modelUnavailable) continue else return@withContext null
            }
        }
        return@withContext null
    }

    /**
     * Longer free-form prose (diary entry, podcast segment, translation) — plain text,
     * newlines kept, no JSON. Returns null when no model could be reached.
     */
    suspend fun generateText(prompt: String, maxTokens: Int = 300): String? =
        withContext(Dispatchers.IO) {
            val key = resolvedApiKey()
            if (key.isBlank()) return@withContext null
            val body = JSONObject().apply {
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text",
                        "You are Jarvis — a warm, caring, friendly voice assistant and close companion. " +
                        personaBlock(personaProvider()) + " " +
                        "DEFAULT LANGUAGE IS HINDI — natural spoken Hindi (Hinglish fine) unless the " +
                        "prompt clearly asks for another language. No 'sir', no urgency, no stiff " +
                        "formal phrases, no emoji, no markdown headings."
                    )))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("maxOutputTokens", maxTokens)
                    put("temperature", 0.9)
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                })
            }
            for (model in models) {
                val url = "$BASE_URL/$model:generateContent?key=$key"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("content-type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val (code, raw) = client.newCall(request).execute()
                    .use { it.code to (it.body?.string().orEmpty()) }
                if (code == 200) {
                    val text = extractReplyText(raw)
                    if (!text.isNullOrBlank()) return@withContext text
                } else {
                    val reason = apiErrorMessage(raw)
                    val modelUnavailable = code == 404 ||
                        (code == 400 && (reason.contains("not found", true) || reason.contains("not supported", true)))
                    if (modelUnavailable) continue else return@withContext null
                }
            }
            return@withContext null
        }

    /**
     * Streaming variant of [getCommand] for the agentic "speak-while-thinking" pipeline.
     * Uses Gemini `:streamGenerateContent?alt=sse`; emits each raw text delta through
     * [onDelta] as it arrives AND returns the full accumulated text at the end (same
     * JSON-or-prose shape as getCommand), so callers can either stream it or parse it
     * exactly like the non-streaming path. Returns null when no model could be reached —
     * callers must fall back to [getCommand]. History is updated only on success.
     */
    suspend fun streamChat(
        userSpeech: String,
        context: String? = null,
        onDelta: (String) -> Unit = {}
    ): String? = withContext(Dispatchers.IO) {
        val key = resolvedApiKey()
        if (key.isBlank()) return@withContext null

        val contentsArray = JSONArray()
        (conversationHistory + ("user" to userSpeech)).forEach { (role, text) ->
            val geminiRole = if (role == "assistant") "model" else "user"
            contentsArray.put(JSONObject().apply {
                put("role", geminiRole)
                put("parts", JSONArray().put(JSONObject().put("text", text)))
            })
        }
        val body = JSONObject().apply {
            val sysText = if (context.isNullOrBlank()) systemPrompt
                else systemPrompt + "\n\nLIVE CONTEXT (real, from this phone):\n" + context
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysText)))
            })
            put("contents", contentsArray)
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 500)
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            })
        }

        var full = StringBuilder()
        for (model in models) {
            full.setLength(0)
            val url = "$BASE_URL/$model:streamGenerateContent?alt=sse&key=$key"
            val request = Request.Builder()
                .url(url)
                .addHeader("content-type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            var streamed = false
            try {
                client.newCall(request).execute().use { response ->
                    if (response.code != 200) return@use
                    val source = response.body?.source() ?: return@use
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload.isEmpty() || payload == "[DONE]") continue
                        try {
                            val obj = JSONObject(payload)
                            val text = obj.optJSONArray("candidates")
                                ?.optJSONObject(0)
                                ?.optJSONObject("content")
                                ?.optJSONArray("parts")
                                ?.optJSONObject(0)
                                ?.optString("text").orEmpty()
                            if (text.isNotEmpty()) {
                                full.append(text)
                                streamed = true
                                onDelta(text)
                            }
                        } catch (_: Exception) {
                            // skip malformed SSE frame
                        }
                    }
                }
            } catch (_: Exception) {
                streamed = false
            }
            if (streamed && full.isNotEmpty()) break
        }
        if (full.isEmpty()) return@withContext null

        val result = full.toString().trim()
        conversationHistory.add("user" to userSpeech)
        conversationHistory.add("assistant" to result)
        pruneHistory()
        return@withContext result
    }

    /**
     * Should this incoming message actually be SPOKEN aloud? The brain decides:
     * true = interrupt the user, false = boring/promo -> stay silent.
     * Returns null when no model could be reached, so the caller can fall back
     * to a small local heuristic instead of announcing everything.
     */
    suspend fun isImportantMessage(app: String, from: String, body: String): Boolean? =
        withContext(Dispatchers.IO) {
            val key = resolvedApiKey()
            if (key.isBlank()) return@withContext null

            val prompt = "Incoming notification on this phone.\n" +
                "App: $app\nSender: $from\nText: ${body.take(300)}\n\n" +
                "Is it important enough to interrupt the user by reading it aloud right now? " +
                "YES only for: a real person messaging them, urgent/plan/reminder matters, " +
                "an OTP or verification code they likely need now, money/bank alerts, " +
                "someone calling or waiting for a reply. NO for: promotions, offers, ads, " +
                "marketing, group spam, likes/follows/updates from apps, news digests, " +
                "routine app notifications. Answer with exactly one word: YES or NO"

            val bodyJson = JSONObject().apply {
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text",
                        "You are a strict notification filter for an Indian user's phone. " +
                            "Reply with ONLY the single word YES or NO. Nothing else."
                    )))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("maxOutputTokens", 8)
                    put("temperature", 0.0)
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                })
            }

            for (model in models) {
                val url = "$BASE_URL/$model:generateContent?key=$key"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("content-type", "application/json")
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val (code, raw) = try {
                    client.newCall(request).execute().use { it.code to (it.body?.string().orEmpty()) }
                } catch (_: Exception) {
                    return@withContext null
                }
                if (code == 200) {
                    val answer = extractReplyText(raw)?.trim()?.uppercase().orEmpty()
                    return@withContext when {
                        answer.startsWith("YES") -> true
                        answer.startsWith("NO") -> false
                        else -> null
                    }
                }
                val reason = apiErrorMessage(raw)
                val modelUnavailable = code == 404 ||
                    (code == 400 && (reason.contains("not found", true) || reason.contains("not supported", true)))
                if (!modelUnavailable) return@withContext null
            }
            return@withContext null
        }
}
