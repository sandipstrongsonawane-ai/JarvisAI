package com.jarvis.assistant.executor

import com.jarvis.assistant.ai.DeepSeekClient
import com.jarvis.assistant.ai.ProviderReply
import com.jarvis.assistant.model.ActionType
import com.jarvis.assistant.model.AssistantCommand
import org.json.JSONObject

/** Validates a complete local-AI action plan before any device action is executed. */
class MultiActionPlanner(
    private val requestPlan: suspend (String) -> ProviderReply
) {
    constructor(deepSeek: DeepSeekClient) : this({ prompt ->
        val result = deepSeek.chat(prompt)
        ProviderReply(result.ok, result.text, result.error)
    })
    data class PlanResult(val ok: Boolean, val steps: List<AssistantCommand> = emptyList(), val error: String? = null)

    suspend fun plan(speech: String): PlanResult {
        if (!looksLikeMultiActionRequest(speech)) return PlanResult(false, error = "Not a multi-action request.")
        val prompt = """
Convert the user's request into an ordered phone-action plan.
Return ONLY JSON: {"steps":[{"action":"open_app","target":"YouTube","message":null}]}
Rules:
- Return 2 to 5 steps in exact requested order. For 'YouTube kholkar SRK song lagao', use open_app YouTube, play_media with the exact SRK search phrase and message 'youtube', then read_screen. For 'WhatsApp kholo aur Rahul ko search karo', use open_app WhatsApp, screen_act target 'search' with message 'Rahul', then read_screen. For a request to search a contact in an already-open app, use the same screen_act then read_screen.
- Allowed actions only: open_app, toggle_setting, set_volume, media_control, set_timer,
  set_alarm, web_search, play_media, open_clock, focus_mode, open_url, read_screen,
  screenshot, analyze_screen, open_vision, screen_act, briefing, recall, debrief.
- If any requested action is unsupported, ambiguous, or missing required details, return {"steps":[]}.
- Never invent or silently omit an action. No nested steps, extra fields, Markdown or commentary.
- open_app target is exact app name; web_search target is query; open_url target is complete URL.
- play_media target is media query and message may be app hint.
- set_timer/set_alarm target contains the duration/time explicitly requested.
User request: ${speech.take(MAX_REQUEST_CHARS)}
""".trimIndent()
        val response = try {
            requestPlan(prompt)
        } catch (_: Exception) {
            ProviderReply(false, error = "AI planner request failed.")
        }
        if (!response.ok) return PlanResult(false, error = response.error ?: "No configured AI provider could build the plan.")
        return parsePlan(response.text)
    }

    fun parsePlan(raw: String): PlanResult {
        val jsonText = extractJson(raw) ?: return PlanResult(false, error = "Planner did not return JSON.")
        val root = try { JSONObject(jsonText) } catch (_: Exception) {
            return PlanResult(false, error = "Planner returned malformed JSON.")
        }
        val rootKeys = root.keys().asSequence().toSet()
        if (rootKeys != setOf("steps")) return PlanResult(false, error = "Unexpected planner response fields.")
        val array = root.optJSONArray("steps") ?: return PlanResult(false, error = "Missing steps array.")
        if (array.length() !in MIN_STEPS..MAX_STEPS) return PlanResult(false, error = "Planner must return 2 to 5 actions.")

        val allowed = setOf(
            ActionType.OPEN_APP.key, ActionType.TOGGLE_SETTING.key, ActionType.SET_VOLUME.key,
            ActionType.MEDIA_CONTROL.key, ActionType.SET_TIMER.key, ActionType.SET_ALARM.key,
            ActionType.WEB_SEARCH.key, ActionType.PLAY_MEDIA.key, ActionType.OPEN_CLOCK.key,
            ActionType.FOCUS_MODE.key, ActionType.OPEN_URL.key, ActionType.READ_SCREEN.key,
            ActionType.SCREENSHOT.key, ActionType.ANALYZE_SCREEN.key, ActionType.OPEN_VISION.key, ActionType.SCREEN_ACT.key,
            ActionType.BRIEFING.key, ActionType.RECALL.key, ActionType.DEBRIEF.key
        )
        val requiresTarget = setOf(
            ActionType.OPEN_APP.key, ActionType.TOGGLE_SETTING.key, ActionType.SET_VOLUME.key,
            ActionType.MEDIA_CONTROL.key, ActionType.SET_TIMER.key, ActionType.SET_ALARM.key,
            ActionType.WEB_SEARCH.key, ActionType.PLAY_MEDIA.key, ActionType.OPEN_CLOCK.key,
            ActionType.FOCUS_MODE.key, ActionType.OPEN_URL.key, ActionType.OPEN_VISION.key, ActionType.SCREEN_ACT.key
        )
        val steps = mutableListOf<AssistantCommand>()
        for (index in 0 until array.length()) {
            val item = try { array.getJSONObject(index) } catch (_: Exception) {
                return PlanResult(false, error = "Action ${index + 1} is not an object.")
            }
            val itemKeys = item.keys().asSequence().toSet()
            if (!itemKeys.all { it == "action" || it == "target" || it == "message" }) {
                return PlanResult(false, error = "Action ${index + 1} contains unexpected fields.")
            }
            val action = item.optString("action").trim().lowercase()
            val target = item.optString("target").trim().takeUnless { it.isBlank() || it == "null" }
            val message = item.optString("message").trim().takeUnless { it.isBlank() || it == "null" }
            if ((target?.length ?: 0) > MAX_ARGUMENT_CHARS || (message?.length ?: 0) > MAX_ARGUMENT_CHARS) {
                return PlanResult(false, error = "Action ${index + 1} argument is too long.")
            }
            if (action !in allowed) return PlanResult(false, error = "Action ${index + 1} is not allowed: $action")
            if (action in requiresTarget && target.isNullOrBlank()) return PlanResult(false, error = "Action ${index + 1} is missing its target.")
            if (action == ActionType.OPEN_URL.key && target?.startsWith("https://", true) != true &&
                target?.startsWith("http://", true) != true) {
                return PlanResult(false, error = "Action ${index + 1} must use an HTTP or HTTPS URL.")
            }
            steps += AssistantCommand(action = action, target = target, message = message)
        }
        return PlanResult(true, steps = steps)
    }

    fun looksLikeMultiActionRequest(speech: String): Boolean {
        val lower = speech.lowercase()
        val connector = listOf(" and then ", " then ", " after that ", " and ", " phir ", " uske baad ", " aur phir ", " aur ", " kholkar ", " khol ke ", " खोलकर ", " खोल के ")
            .any { lower.contains(it) }
        if (!connector) return false
        val verbs = listOf("open", "launch", "start", "turn", "switch", "set", "increase", "decrease",
            "play", "search", "show", "read", "screenshot", "check", "kholo", "kholkar", "khol ke", "chalu", "band",
            "on karo", "off karo", "bajao", "dikhao", "lagao")
        return verbs.sumOf { verb -> Regex(Regex.escape(verb)).findAll(lower).count() } >= 2
    }

    private fun extractJson(raw: String): String? {
        val trimmed = raw.trim()
        val fence = 96.toChar().toString().repeat(3)
        val fencedPattern = "(?s)" + Regex.escape(fence) + "(?:json)?\\s*(\\{.*?\\})\\s*" + Regex.escape(fence)
        val fenced = Regex(fencedPattern, RegexOption.IGNORE_CASE)
            .find(trimmed)?.groupValues?.get(1)
        if (fenced != null) return fenced
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        return if (start >= 0 && end > start) trimmed.substring(start, end + 1) else null
    }

    companion object {
        const val MAX_STEPS = 5
        private const val MIN_STEPS = 2
        private const val MAX_REQUEST_CHARS = 1200
        private const val MAX_ARGUMENT_CHARS = 300
    }
}
