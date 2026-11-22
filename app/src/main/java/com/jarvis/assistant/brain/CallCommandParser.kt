package com.jarvis.assistant.brain

import com.jarvis.assistant.model.AssistantCommand

/**
 * Conservative spoken-phone-call parser for English, Hindi and Hinglish.
 * Returns a contact name only when the sentence has an explicit call verb/action.
 */
internal object CallCommandParser {
    private val patterns = listOf(
        // "call karo Rahul ko", "phone lagao Rahul ko"
        Regex("""^(?:(?:please|zara)\s+)?(?:call|phone)\s+(?:karo|kro|kar\s+do|lagao|laga\s+do|milao)\s+(.+?)\s+ko$""", RegexOption.IGNORE_CASE),
        // "Rahul ko call karo", "Rahul ko phone laga do"
        Regex("""^(.+?)\s+ko\s+(?:call|phone)(?:\s+(?:karo|kro|kar\s+do|karna|karna\s+hai|lagao|laga\s+do|lagao\s+na|milao|milao\s+na|kar\s+dijiye|kar\s+dena))?$""", RegexOption.IGNORE_CASE),
        // "Rahul se baat karwao"
        Regex("""^(.+?)\s+se\s+baat\s+(?:karwao|kar\s+wao|kar\s+do)$""", RegexOption.IGNORE_CASE),
        // "call Rahul", "please dial Rahul", "ring Rahul", "call to Rahul"
        Regex("""^(?:(?:can|could|would)\s+you\s+)?(?:please\s+)?(?:call|dial|ring)\s+(?:to\s+)?(.+?)(?:\s+please)?$""", RegexOption.IGNORE_CASE)
    )

    fun parse(rawText: String): AssistantCommand? {
        val input = rawText.trim().trimEnd('.', '!', '?', ',')
        if (input.isBlank()) return null
        for (pattern in patterns) {
            val match = pattern.matchEntire(input) ?: continue
            val target = match.groupValues[1].trim()
                .replace(Regex("""\s+ko$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^(?:mujhe|zara|please)\s+""", RegexOption.IGNORE_CASE), "")
                .trim()
            val lower = target.lowercase()
            if (target.length !in 2..60) continue
            if (lower in setOf("someone", "somebody", "anyone", "anybody", "kisi ko", "kisi")) continue
            if (lower.split(Regex("""\s+""")).any {
                    it in setOf("call", "phone", "karo", "kro", "lagao", "milao", "please")
                }) continue
            return AssistantCommand("call", target)
        }
        return null
    }
}
