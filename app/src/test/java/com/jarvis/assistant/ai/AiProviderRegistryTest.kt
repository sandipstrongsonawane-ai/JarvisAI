package com.jarvis.assistant.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AiProviderRegistryTest {
    @Test fun registersAndReplacesProviderById() {
        val registry = AiProviderRegistry()
        val first = FunctionalAiProvider("local-test", "First") { _, _ -> ProviderReply(true, "one") }
        val second = FunctionalAiProvider("local-test", "Second") { _, _ -> ProviderReply(true, "two") }
        registry.register(first)
        registry.register(second)
        assertEquals(1, registry.all().size)
        assertEquals("Second", registry.get("local-test")?.displayName)
    }

    @Test fun rejectsInvalidProviderIds() {
        val registry = AiProviderRegistry()
        try {
            registry.register(FunctionalAiProvider("bad id", "Bad") { _, _ -> ProviderReply(false) })
            throw AssertionError("invalid provider id accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun removesProvider() {
        val registry = AiProviderRegistry()
        registry.register(FunctionalAiProvider("custom", "Custom") { _, _ -> ProviderReply(true, "ok") })
        registry.remove("custom")
        assertNull(registry.get("custom"))
        assertNotNull(registry.all())
    }

    @Test
    fun providerManagerFallsThroughFailuresAndStopsOnFirstSuccess() = kotlinx.coroutines.runBlocking {
        val attempted = mutableListOf<String>()
        val registry = AiProviderRegistry().apply {
            register(FunctionalAiProvider("first", "First") { _, _ ->
                attempted += "first"
                ProviderReply(false, error = "first unavailable")
            })
            register(FunctionalAiProvider("second", "Second") { _, _ ->
                attempted += "second"
                ProviderReply(true, "answer")
            })
            register(FunctionalAiProvider("third", "Third") { _, _ ->
                attempted += "third"
                ProviderReply(true, "should not run")
            })
        }

        val reply = AiProviderManager(registry).complete("question", listOf("first", "second", "third", "second"))

        assertEquals(true, reply.ok)
        assertEquals("answer", reply.text)
        assertEquals(listOf("first", "second"), attempted)
    }

    @Test
    fun providerManagerReportsLastFailureWhenAllProvidersFail() = kotlinx.coroutines.runBlocking {
        val attempted = mutableListOf<String>()
        val registry = AiProviderRegistry().apply {
            register(FunctionalAiProvider("first", "First") { _, _ ->
                attempted += "first"
                ProviderReply(false, error = "first unavailable")
            })
            register(FunctionalAiProvider("second", "Second") { _, _ ->
                attempted += "second"
                ProviderReply(false, error = "second unavailable")
            })
        }

        val reply = AiProviderManager(registry).complete("question", listOf("first", "second"))

        assertEquals(false, reply.ok)
        assertEquals("second unavailable", reply.error)
        assertEquals(listOf("first", "second"), attempted)
    }
}
