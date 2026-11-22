package com.jarvis.assistant.ai

import com.jarvis.assistant.model.ActionType
import com.jarvis.assistant.model.AssistantCommand
import org.json.JSONObject

/**
 * Accepts only a complete, explicit action envelope from an AI provider.
 * Ordinary prose is deliberately left untouched; malformed/unsupported envelopes fail closed.
 */
object AiActionResponseParser {
    sealed interface Result {
        data object NotStructured : Result
        data class Invalid(val reason: String) : Result
        data class Valid(val command: AssistantCommand) : Result
    }

    private val allowedKeys = setOf("action", "target", "message")
    private const val MAX_RESPONSE_CHARS = 12_000
    private const val MAX_ARGUMENT_CHARS = 500

    fun parse(raw: String): Result {
        val text = raw.trim()
        if (text.isBlank() || text.length > MAX_RESPONSE_CHARS) return Result.NotStructured
        val jsonText = when {
            text.startsWith("{") -> text
            text.startsWith("```") -> {
                val match = Regex("(?is)^\x60\x60\x60(?:json)?\\s*(\\{.*\\})\\s*\x60\x60\x60$").matchEntire(text)
                    ?: return Result.Invalid("Malformed fenced action response")
                match.groupValues[1]
            }
            else -> return Result.NotStructured
        }

        val json = try {
            JSONObject(jsonText)
        } catch (_: Exception) {
            return Result.Invalid("Malformed action JSON")
        }
        val keys = json.keys().asSequence().toSet()
        if (keys.isEmpty() || "action" !in keys || !allowedKeys.containsAll(keys)) {
            return Result.Invalid("Unexpected action response fields")
        }

        val action = json.optString("action").trim().lowercase()
        val type = ActionType.fromKey(action)
        if (type == ActionType.UNKNOWN) return Result.Invalid("Unsupported action")
        if (type == ActionType.MULTI_STEP) {
            return Result.Invalid("Multi-step actions must use the validated planner")
        }

        val target = json.optString("target").trim().takeUnless { it.isBlank() || it == "null" }
        val message = json.optString("message").trim().takeUnless { it.isBlank() || it == "null" }
        if ((target?.length ?: 0) > MAX_ARGUMENT_CHARS ||
            (message?.length ?: 0) > MAX_ARGUMENT_CHARS
        ) {
            return Result.Invalid("Action argument is too long")
        }
        if (type == ActionType.REPLY && message.isNullOrBlank()) {
            return Result.Invalid("Reply action is missing its message")
        }

        return Result.Valid(AssistantCommand(action = action, target = target, message = message))
    }
}
