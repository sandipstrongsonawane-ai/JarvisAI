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
}
