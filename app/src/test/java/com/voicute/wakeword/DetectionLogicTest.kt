package com.voicute.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DetectionLogicTest {

    private fun frame(logic: DetectionLogic, now: Long): String? {
        val word = "Hey Jarvis"
        val probability = 0.92f
        val rms = 900f
        logic.record(probability, word, rms, now)
        return logic.evaluate(
            word,
            probability,
            rms,
            0.55f,
            3,
            0,
            now
        )
    }

    @Test
    fun requiresThreeConsecutiveFramesBeforeWake() {
        val logic = DetectionLogic()

        assertNull(frame(logic, 10_000L))
        assertNull(frame(logic, 10_030L))
        assertEquals("Hey Jarvis", frame(logic, 10_060L))
    }

    @Test
    fun cooldownBlocksImmediateRetriggerButAllowsLaterWake() {
        val logic = DetectionLogic()

        assertNull(frame(logic, 20_000L))
        assertNull(frame(logic, 20_030L))
        assertEquals("Hey Jarvis", frame(logic, 20_060L))

        assertNull(frame(logic, 20_090L))
        assertNull(frame(logic, 20_120L))
        assertNull(frame(logic, 20_150L))

        assertNull(frame(logic, 21_600L))
        assertNull(frame(logic, 21_630L))
        assertEquals("Hey Jarvis", frame(logic, 21_660L))
    }


    private fun wake(logic: DetectionLogic, start: Long): String? {
        frame(logic, start)
        frame(logic, start + 30L)
        return frame(logic, start + 60L)
    }

    @Test
    fun burstGuardBlocksThirdHighConfidenceWakeWithinFiveSeconds() {
        val logic = DetectionLogic()

        assertEquals("Hey Jarvis", wake(logic, 10_000L))
        assertEquals("Hey Jarvis", wake(logic, 11_600L))
        // Each wake is beyond the 1.5s cooldown, but all three fit in the
        // 5s burst window. The third must be suppressed by L4.
        assertNull(wake(logic, 13_200L))
        assertNull(wake(logic, 13_400L))
    }

    @Test
    fun resetClearsCooldownAndConsecutiveFrameHistory() {
        val logic = DetectionLogic()

        assertNull(frame(logic, 30_000L))
        assertNull(frame(logic, 30_030L))
        assertEquals("Hey Jarvis", frame(logic, 30_060L))

        logic.reset()

        assertNull(frame(logic, 30_090L))
        assertNull(frame(logic, 30_120L))
        assertEquals("Hey Jarvis", frame(logic, 30_150L))
    }
}
