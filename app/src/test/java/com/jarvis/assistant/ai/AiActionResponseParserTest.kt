package com.jarvis.assistant.ai

import com.jarvis.assistant.model.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiActionResponseParserTest {
    @Test
    fun parsesAValidDeviceAction() {
        val result = AiActionResponseParser.parse("""{"action":"open_app","target":"Maps","message":null}""")
        assertTrue(result is AiActionResponseParser.Result.Valid)
        assertEquals("open_app", (result as AiActionResponseParser.Result.Valid).command.action)
        assertEquals("Maps", result.command.target)
    }

    @Test
    fun parsesACompleteJsonFence() {
        val result = AiActionResponseParser.parse("```json\n{\"action\":\"web_search\",\"target\":\"Android 16\"}\n```")
        assertTrue(result is AiActionResponseParser.Result.Valid)
        assertEquals(ActionType.WEB_SEARCH.key, (result as AiActionResponseParser.Result.Valid).command.action)
    }

    @Test
    fun leavesNormalProseAlone() {
        assertEquals(AiActionResponseParser.Result.NotStructured, AiActionResponseParser.parse("Battery optimization reduces background work."))
    }

    @Test
    fun rejectsUnknownActionAndUnexpectedFields() {
        assertTrue(AiActionResponseParser.parse("""{"action":"wipe_everything","target":"all"}""") is AiActionResponseParser.Result.Invalid)
        assertTrue(AiActionResponseParser.parse("""{"action":"open_app","target":"Maps","admin":true}""") is AiActionResponseParser.Result.Invalid)
    }

    @Test
    fun rejectsMalformedAndMultiStepEnvelopes() {
        assertTrue(AiActionResponseParser.parse("""{"action":"open_app"""") is AiActionResponseParser.Result.Invalid)
        assertTrue(AiActionResponseParser.parse("""{"action":"multi_step","steps":[]}""") is AiActionResponseParser.Result.Invalid)
    }

    @Test
    fun rejectsReplyWithoutMessage() {
        assertTrue(AiActionResponseParser.parse("""{"action":"reply","target":null}""") is AiActionResponseParser.Result.Invalid)
    }
}
