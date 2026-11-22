package com.jarvis.assistant

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.ai.DeepSeekClient
import com.jarvis.assistant.executor.MultiActionPlanner
import com.jarvis.assistant.util.SettingsManager
import com.voicute.wakeword.AudioCapture
import com.voicute.wakeword.WakeWordEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JarvisRuntimeInstrumentedTest {

    @Test
    fun voicuteHeyJarvisModelLoadsAndCanBeRecreatedAfterClose() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = WakeWordEngine(context)
        try {
            assertTrue("Voicute model load failed: ${first.errorMessage}", first.isLoaded)
            assertEquals(1, first.modelCount)
            assertEquals("Hey Jarvis", first.wakeWordDisplay)
            assertTrue(first.audioSamplesNeeded > 0)
        } finally {
            first.close()
        }

        // A service can be recreated while the Android process remains alive.
        // Closing one engine must not shut down ONNX Runtime's shared environment.
        val second = WakeWordEngine(context)
        try {
            assertTrue("Voicute reload failed: ${second.errorMessage}", second.isLoaded)
            assertEquals("Hey Jarvis", second.wakeWordDisplay)
        } finally {
            second.close()
        }
    }

    @Test
    fun audioCaptureStopIsSafeAndIdempotentBeforeStart() {
        val capture = AudioCapture()
        capture.stop()
        capture.stop()
        assertFalse(capture.isAlive)
    }

    @Test
    fun voicuteStartupGuardCanBeRearmedForEachMicSession() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = WakeWordEngine(context)
        try {
            assertTrue("Voicute model load failed: ${engine.errorMessage}", engine.isLoaded)
            engine.resetStartupGuard()
            assertTrue("Cold-start guard was not rearmed", engine.isStartupGuardActive())
        } finally {
            engine.close()
        }
    }

    @Test
    fun launcherActivityOpensOnAndroidRuntime() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.window)
                assertTrue(activity.packageName == "com.jarvis.assistant")
            }
        }
    }

    @Test
    fun deepSeekKeyUsesEncryptedSettingsStore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = SettingsManager(context)
        val testKey = "instrumentation-test-deepseek-key"
        try {
            settings.setDeepSeekApiKey(testKey)
            assertEquals(testKey, settings.getDeepSeekApiKey())
            val encrypted = context.getSharedPreferences("jarvis_secure_api_keys", Context.MODE_PRIVATE)
                .getString("deepseek", null)
            assertNotNull(encrypted)
            assertFalse(encrypted!!.contains(testKey))
        } finally {
            settings.setDeepSeekApiKey("")
        }
        assertEquals("", settings.getDeepSeekApiKey())
    }

    @Test
    fun youtubeSearchPlanPreservesOpenSearchAndScreenReadOrder() {
        val planner = MultiActionPlanner(DeepSeekClient({ "" }))
        val result = planner.parsePlan(
            """{"steps":[{"action":"open_app","target":"YouTube","message":null},{"action":"play_media","target":"SRK songs","message":"youtube"},{"action":"read_screen","target":null,"message":null}]}"""
        )
        assertTrue(result.error.orEmpty(), result.ok)
        assertEquals(listOf("open_app", "play_media", "read_screen"), result.steps.map { it.action })
    }

    @Test
    fun contactSearchPlanUsesAccessibilityBeforeReadingResults() {
        val planner = MultiActionPlanner(DeepSeekClient({ "" }))
        val result = planner.parsePlan(
            """{"steps":[{"action":"open_app","target":"WhatsApp","message":null},{"action":"screen_act","target":"search","message":"Rahul"},{"action":"read_screen","target":null,"message":null}]}"""
        )
        assertTrue(result.error.orEmpty(), result.ok)
        assertEquals("search", result.steps[1].target)
        assertEquals("Rahul", result.steps[1].message)
        assertEquals("read_screen", result.steps[2].action)
    }

    @Test
    fun hinglishYoutubeRequestIsRecognizedAsMultiAction() {
        val planner = MultiActionPlanner(DeepSeekClient({ "" }))
        assertTrue(planner.looksLikeMultiActionRequest("YouTube kholkar SRK song lagao"))
        assertTrue(planner.looksLikeMultiActionRequest("WhatsApp kholo aur Rahul ko search karo"))
    }

    @Test
    fun missingDeepSeekKeyFailsClosedWithoutNetwork() = runBlocking {
        val result = DeepSeekClient({ "" }).chat("Hello Jarvis")
        assertFalse(result.ok)
        assertTrue(result.error.orEmpty().contains("API key missing"))
    }

    @Test
    fun plannerRejectsUnknownOrUnsafeAction() {
        val planner = MultiActionPlanner(DeepSeekClient({ "" }))
        val result = planner.parsePlan(
            """{"steps":[{"action":"open_app","target":"WhatsApp","message":null},{"action":"tap_anything","target":"send","message":null}]}"""
        )
        assertFalse(result.ok)
    }
}
