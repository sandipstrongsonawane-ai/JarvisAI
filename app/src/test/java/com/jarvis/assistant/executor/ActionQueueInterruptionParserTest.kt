package com.jarvis.assistant.executor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActionQueueInterruptionParserTest {
    @Test fun recognizesDirectCancellationPhrases() {
        assertEquals(ActionQueueInterruption.Cancel, ActionQueueInterruptionParser.parse("Stop"))
        assertEquals(ActionQueueInterruption.Cancel, ActionQueueInterruptionParser.parse("cancel karo"))
        assertEquals(ActionQueueInterruption.Cancel, ActionQueueInterruptionParser.parse("Stop the sequence"))
    }

    @Test fun recognizesHindiCancellation() {
        assertEquals(ActionQueueInterruption.Cancel, ActionQueueInterruptionParser.parse("Bas"))
        assertEquals(ActionQueueInterruption.Cancel, ActionQueueInterruptionParser.parse("Rehne do"))
    }

    @Test fun extractsCorrectionAfterExplicitCue() {
        assertEquals(
            ActionQueueInterruption.Correct("open Maps"),
            ActionQueueInterruptionParser.parse("Actually, open Maps")
        )
        assertEquals(
            ActionQueueInterruption.Correct("YouTube kholo"),
            ActionQueueInterruptionParser.parse("Jarvis YouTube kholo")
        )
        assertEquals(
            ActionQueueInterruption.Correct("Chrome kholo"),
            ActionQueueInterruptionParser.parse("Chrome kholo instead")
        )
    }

    @Test fun ignoresUncuedSpeechAndBlankCorrections() {
        assertNull(ActionQueueInterruptionParser.parse("open Maps"))
        assertNull(ActionQueueInterruptionParser.parse("actually"))
        assertNull(ActionQueueInterruptionParser.parse("background television audio"))
        assertNull(ActionQueueInterruptionParser.parse(""))
    }

    @Test fun correctionCanResolveToCancellation() {
        assertEquals(
            ActionQueueInterruption.Cancel,
            ActionQueueInterruptionParser.parse("No, stop")
        )
    }
}
