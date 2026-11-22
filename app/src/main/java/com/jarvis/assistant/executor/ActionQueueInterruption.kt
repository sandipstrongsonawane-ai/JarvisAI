package com.jarvis.assistant.executor

/** Explicit voice cues accepted while a multi-action queue is running. */
sealed class ActionQueueInterruption {
    object Cancel : ActionQueueInterruption()
    data class Correct(val command: String) : ActionQueueInterruption()
}

object ActionQueueInterruptionParser {
    private val cancelPhrases = setOf(
        "stop", "cancel", "cancel karo", "stop karo", "bas", "rehne do",
        "never mind", "nevermind", "abort", "stop the sequence", "cancel the sequence"
    )
    private val correctionPrefixes = listOf(
        "actually, ", "actually ", "correction, ", "correction ", "change that ", "instead ", "no, ",
        "nahi, ", "nahi ", "nahin, ", "nahin ", "jarvis "
    )

    fun parse(raw: String): ActionQueueInterruption? {
        var speech = raw.trim().replace(Regex("\\s+"), " ")
        if (speech.isBlank()) return null
        val normalized = speech.lowercase().trimEnd('.', '!', '?')
        if (normalized in cancelPhrases) return ActionQueueInterruption.Cancel
        if (normalized.startsWith("stop ") || normalized.startsWith("cancel ")) {
            return ActionQueueInterruption.Cancel
        }

        var corrected = speech
        val prefix = correctionPrefixes.firstOrNull { normalized.startsWith(it) }
        if (prefix != null) corrected = corrected.substring(prefix.length).trim()
        else if (normalized.endsWith(" instead")) {
            corrected = corrected.dropLast(" instead".length).trim()
        } else {
            return null
        }
        if (corrected.isBlank()) return null
        val correctedLower = corrected.lowercase().trimEnd('.', '!', '?')
        if (correctedLower in cancelPhrases || correctedLower.startsWith("stop ") ||
            correctedLower.startsWith("cancel ")) return ActionQueueInterruption.Cancel
        return ActionQueueInterruption.Correct(corrected)
    }
}
