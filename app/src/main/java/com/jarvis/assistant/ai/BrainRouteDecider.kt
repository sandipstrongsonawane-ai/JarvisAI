package com.jarvis.assistant.ai

/**
 * Chooses the first brain without executing anything.
 * Deterministic device actions stay offline-first; clear reasoning/writing tasks
 * may use a configured AI provider first and fall back to OfflineBrain on failure.
 */
object BrainRouteDecider {
    enum class Route { OFFLINE_FIRST, AI_FIRST }

    private val directCommandStart = Regex(
        """^(?:please\s+)?(?:open|launch|start|close|quit|call|dial|send|message|text|play|pause|resume|stop|set|turn\s+on|turn\s+off|switch|enable|disable|increase|decrease|take|capture|screenshot|navigate|directions|lock|unlock|remind\s+me)\b""",
        RegexOption.IGNORE_CASE
    )

    private val directHindiCommandStart = Regex(
        """^(?:kholo|khol|chalu\s+karo|band\s+karo|call\s+karo|bhejo|message\s+karo|bajao|lagao|on\s+karo|off\s+karo|dikhao|screenshot\s+lo)\b""",
        RegexOption.IGNORE_CASE
    )

    private val directSearchStart = Regex(
        """^(?:please\s+)?(?:google(?:\s+search)?|ai\s+search|search(?:\s+(?:for|the\s+web|online))?|web\s+search|look\s+up)\b""",
        RegexOption.IGNORE_CASE
    )

    private val directHindiSearch = Regex(
        """^(?:google\s+par|google\s+pe|ai\s+se|internet\s+par|online)\s+.+?(?:\s+search\s+karo|\s+dhundo|\s+dekho)?$""",
        RegexOption.IGNORE_CASE
    )

    private val reasoningSignals = listOf(
        "explain", "compare", "summarize", "summary", "research", "analysis", "analyze", "analyse",
        "why ", "how does ", "how do ", "what if ", "pros and cons", "difference between",
        "write ", "draft ", "rewrite ", "translate ", "debug ", "review ", "brainstorm",
        "step by step", "in detail", "samjhao", "samjha do", "kyu ", "kyun ",
        "kaise kaam", "antar batao", "tulna karo", "vishleshan", "detail mein",
        "plan banao"
    )

    private val naturalCallAction = Regex(
        """^(?:(?:hey\s+jarvis|jarvis)[,: ]*)?(?:(?:please|zara)\s+)?(?:call|dial|ring|phone)\s+(?:(?:karo|kro|kar\s+do|lagao|laga\s+do|milao)\s+.+?\s+ko|(?:to\s+)?[a-z0-9][a-z0-9 .'-]{0,58})$|^[a-z0-9][a-z0-9 .'-]{0,58}\s+ko\s+(?:call|phone)(?:\s+(?:karo|kro|kar\s+do|karna|karna\s+hai|lagao|laga\s+do|milao))?$|^[a-z0-9][a-z0-9 .'-]{0,58}\s+se\s+baat\s+karwao$""",
        RegexOption.IGNORE_CASE
    )

    fun decide(rawText: String): Route {
        val normalized = rawText.trim().lowercase()
            .replace(Regex("^(?:hey\\s+)?jarvis[,: ]+"), "")
        if (normalized.isBlank()) return Route.OFFLINE_FIRST

        // Explicit commands and multi-action phrases are handled by local executors/planner.
        if (directCommandStart.containsMatchIn(normalized) ||
            directHindiCommandStart.containsMatchIn(normalized) ||
            directSearchStart.containsMatchIn(normalized) ||
            directHindiSearch.matches(normalized) ||
            naturalCallAction.matches(normalized)
        ) return Route.OFFLINE_FIRST

        if (reasoningSignals.any { normalized.contains(it) }) return Route.AI_FIRST

        // Long, substantive questions are more likely to need synthesis than a local command.
        if (normalized.length >= 240 && normalized.contains("?")) return Route.AI_FIRST

        return Route.OFFLINE_FIRST
    }
}
