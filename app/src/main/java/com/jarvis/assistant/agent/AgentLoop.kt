package com.jarvis.assistant.agent

import android.content.Context
import android.util.Log
import com.jarvis.assistant.ai.GeminiClient
import com.jarvis.assistant.executor.CommandExecutor
import com.jarvis.assistant.executor.RiskConfirmGate
import com.jarvis.assistant.model.AssistantCommand
import java.util.Locale

/**
 * Agentic mode: handles explicit "agent mode" requests without hijacking normal
 * conversation. Keeps the mode available, but answers through the real brain.
 */
class AgentLoop(
    private val context: Context,
    private val geminiClient: GeminiClient,
    private val commandExecutor: CommandExecutor,
    private val riskConfirmGate: RiskConfirmGate
) {

    companion object {
        private const val TAG = "AgentLoop"
    }

    /**
     * Explicit agent request. We keep agent mode alive, but never return a dead stub.
     * Strategy: ask cloud brain for a concrete actionable reply; if offline, answer locally.
     */
    suspend fun startAgentLoopDirect(
        userSpeech: String,
        cloudReply: suspend (String) -> Pair<String, Boolean>?,
        offlineReply: suspend () -> String?
    ): Pair<String, Boolean> {
        val cleanedGoal = stripTrigger(userSpeech)
        val prompt = if (cleanedGoal.isBlank()) {
            "Agent mode is on. Ask the user what goal to do next. Reply briefly in Hinglish."
        } else {
            "Agent mode request. Goal: $cleanedGoal. " +
                "Give a short practical plan and the immediate next action. " +
                "Do not mention internal errors. Reply in the user's language/Hinglish."
        }

        return try {
            val cloud = cloudReply(prompt)
            if (cloud != null && cloud.first.isNotBlank()) {
                cloud
            } else {
                val local = offlineReply()
                when {
                    !cleanedGoal.isBlank() && !local.isNullOrBlank() ->
                        "Agent mode on. Goal samajh liya: $cleanedGoal. $local" to false
                    !cleanedGoal.isBlank() ->
                        "Agent mode on. Goal samajh liya: $cleanedGoal. Internet aaye to main isko step by step kar dungi." to false
                    !local.isNullOrBlank() ->
                        "Agent mode on. Batao kya goal hai, main step by step kar dungi. $local" to false
                    else ->
                        "Agent mode on. Batao kya goal hai, main step by step kar dungi." to false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "agent loop fallback: ${e.message}")
            "Agent mode on hai, par abhi reply me dikkat aayi. Thoda sa phir bolo." to false
        }
    }

    fun stopLoop() {
        // No background worker yet; reserved for future multi-step execution.
    }

    private fun stripTrigger(userSpeech: String): String {
        var out = userSpeech.trim()
        val triggers = listOf(
            "jarvis agent mode",
            "autonomous mode on",
            "autonomous mode chalu",
            "agent mode on",
            "agent mode chalu",
            "agent mode",
            "autonomous mode"
        )
        val lower = out.lowercase(Locale.getDefault())
        for (t in triggers) {
            if (lower.startsWith(t)) {
                out = out.substring(minOf(out.length, t.length)).trim().trimStart(':', '-', ',', ' ')
                break
            }
            if (lower.contains(t)) {
                out = out.replace(t, "", ignoreCase = true).trim().trimStart(':', '-', ',', ' ')
                break
            }
        }
        return out
    }
}
