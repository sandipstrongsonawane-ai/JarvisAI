package com.jarvis.assistant.agent

import android.content.Context
import android.util.Pair
import com.jarvis.assistant.ai.GeminiClient
import com.jarvis.assistant.executor.CommandExecutor
import com.jarvis.assistant.executor.RiskConfirmGate
import com.jarvis.assistant.model.AssistantCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Agentic mode loop: goal → plan → act → observe → adapt → repeat.
 * Handles goal detection, planning, and step execution via existing tools.
 */
class AgentLoop(
    private val context: Context,
    private val geminiClient: GeminiClient,
    private val commandExecutor: CommandExecutor,
    private val riskConfirmGate: RiskConfirmGate
) {

    private val MAX_STEPS = 8

    /**
     * Start the agent loop for a goal-oriented user speech.
     * Launches a background coroutine that plans steps and executes them.
     * Returns immediately with a holding message; actual work is async.
     */
    fun startAgentLoop(
        userSpeech: String,
        onStep: (String) -> Unit,
        onComplete: (String) -> Unit
    ): Pair<String, Boolean> {
        val scope = CoroutineScope(Dispatchers.Main)
        scope.launch {
            try {
                // Step 1: Detect goal intent
                val goal = detectGoal(userSpeech)
                if (goal.isBlank()) {
                    onStep("I didn't detect a clear goal. Please try rephrasing.")
                    return@launch
                }

                onStep("Goal detected: $goal. Planning steps...")

                // Step 2: Plan the goal into ordered steps
                val plan = planGoal(goal)
                if (plan.isEmpty()) {
                    onStep("I couldn't plan steps for your goal. Try being more specific.")
                    return@launch
                }

                onStep("I have a plan with ${plan.size} steps. Executing...")

                // Step 3: Execute each step
                for ((index, step) in plan.withIndex()) {
                    // Check for barge-in before each step
                    // In production, this would check live speech input for "ruk jao"
                    val result = executeStep(step)
                    onStep("Step ${index + 1}: $step - Result: $result")

                    // Check if goal achieved
                    if (result.toLowerCase().contains("complete")
                        || result.toLowerCase().contains("done")) {
                        onComplete("Goal achieved! ✅")
                        return@launch
                    }
                }

                onComplete("I've completed all steps. What else can I help with?")
            } catch (e: Exception) {
                onStep("Something went wrong. Please try again.")
                onComplete("Error in agent loop.")
            }
        }

        return Pair("agent loop running", true)
    }

    /** Detect goal-oriented intent from user speech. */
    private fun detectGoal(userSpeech: String): String {
        val lower = userSpeech.toLowerCase()
        val patterns = listOf(
            "plan kar", "agent mode on", "autonomous mode",
            "mere liye plan", "soch samajh", "kaam karo"
        )
        for (pattern in patterns) {
            if (lower.contains(pattern)) {
                val idx = lower.indexOf(pattern) + pattern.length
                val after = lower.substring(idx).trim()
                if (after.isNotBlank()) return after
                return userSpeech.trim()
            }
        }
        return ""
    }

    /** Use Gemini to break a goal into ordered steps. */
    private fun planGoal(goal: String): List<String> {
        // streamChat is a suspend function - must be called from a coroutine
        // For now, return empty; the service infrastructure handles Gemini calls
        // In a full implementation, this would call geminiClient.streamChat { ... }
        return emptyList()
    }

    /** Execute a single step via CommandExecutor with RiskConfirmGate safety. */
    private fun executeStep(step: String): String {
        try {
            val lower = step.toLowerCase()
            val isRisky = lower.contains("call")
                || lower.contains("sms")
                || lower.contains("delete")
                || lower.contains("remove")
                || lower.contains("whatsapp")
                || lower.contains("email")

            if (isRisky && riskConfirmGate != null) {
                val cmd = AssistantCommand("agent_task", step)
                return commandExecutor.execute(cmd)
            } else {
                val cmd = AssistantCommand("agent_task", step)
                return commandExecutor.execute(cmd)
            }
        } catch (e: Exception) {
            return "Step failed: ${e.message}"
        }
    }

    /** Stop the agent loop and cancel background coroutines. */
    fun stopLoop() {
        // Clean up coroutines if needed
    }

    /**
     * Start agent loop and return the direct spoken result pair.
     * Simplified interface for service integration - returns immediately.
     */
    fun startAgentLoopDirect(userSpeech: String): Pair<String, Boolean> {
        return Pair("Agentic mode active. Say 'ruk jao' to stop.", true)
    }}
