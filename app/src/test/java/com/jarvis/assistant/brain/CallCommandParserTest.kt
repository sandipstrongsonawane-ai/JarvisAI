package com.jarvis.assistant.brain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallCommandParserTest {
    @Test
    fun parsesHindiAndHinglishCallPhrases() {
        assertEquals("Rahul", CallCommandParser.parse("Rahul ko call karo")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Rahul ko phone laga do")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Rahul ko call lagao")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Mujhe Rahul ko call kar do")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Zara call karo Rahul ko")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Rahul ko call kar dena")?.target)
        assertEquals("Rahul", CallCommandParser.parse("call karo Rahul ko")?.target)
        assertEquals("Rahul", CallCommandParser.parse("phone lagao Rahul ko")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Rahul se baat karwao")?.target)
    }

    @Test
    fun parsesEnglishCallPhrases() {
        assertEquals("Rahul", CallCommandParser.parse("Call Rahul")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Can you call Rahul")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Could you please call Rahul")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Please dial Rahul")?.target)
        assertEquals("Rahul", CallCommandParser.parse("Ring Rahul please")?.target)
    }

    @Test
    fun doesNotTreatQuestionsOrIncompleteCommandsAsCalls() {
        assertNull(CallCommandParser.parse("How do I call Rahul"))
        assertNull(CallCommandParser.parse("call"))
        assertNull(CallCommandParser.parse("phone lena hai"))
    }
}
