package com.jarvis.assistant.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class BrainRouteDeciderTest {
    @Test
    fun directDeviceCommandsStayOfflineFirst() {
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Open YouTube"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Turn on Wi-Fi"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("WhatsApp kholo"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Bhejo message Rahul ko"))
    }

    @Test
    fun naturalHindiAndHinglishCallsStayOfflineFirst() {
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Rahul ko call karo"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("phone lagao Rahul ko"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Rahul se baat karwao"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Can you call Rahul"))
    }

    @Test
    fun explicitWebSearchCommandsStayOfflineFirstForExecution() {
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Google search latest Android news"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("AI search latest Gemini model"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("AI se search karo Android 16"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Search for weather forecast"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Search the web for Kotlin coroutines"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Look up Gemini model status"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Google par Android 16 search karo"))
    }

    @Test
    fun reasoningAndKnowledgeWorkPreferAi() {
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Explain why my phone battery drains quickly"))
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Compare DeepSeek and Gemini"))
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Is error ka reason samjhao"))
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Translate this paragraph into Marathi"))
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Give me an analysis of this implementation"))
    }

    @Test
    fun localQuickQuestionsRemainOfflineFirst() {
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("What time is it"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Battery status"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Tell me a joke"))
    }

    @Test
    fun wakeWordDoesNotChangeRoute() {
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide("Hey Jarvis, explain this error"))
        assertEquals(BrainRouteDecider.Route.OFFLINE_FIRST, BrainRouteDecider.decide("Jarvis, open Maps"))
    }

    @Test
    fun longSubstantiveQuestionPrefersAi() {
        val question = "I have a long situation and need a detailed analysis of the options. " +
            "Please consider the trade-offs, likely failure cases, and practical next steps. " +
            "Which approach is safer for this project?"
        assertEquals(BrainRouteDecider.Route.AI_FIRST, BrainRouteDecider.decide(question))
    }
}
