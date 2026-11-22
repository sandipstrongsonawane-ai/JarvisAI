package com.jarvis.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyLanguageDetectorTest {
    @Test
    fun routesMarathiDevanagariToHindiFallbackLocale() {
        assertEquals("hi", ReplyLanguageDetector.detect("मला मदत करा, हे करूया.").language)
        assertEquals("hi", ReplyLanguageDetector.detect("तुम्ही कसे आहात?").language)
    }

    @Test
    fun routesRomanMarathiToMarathiLocale() {
        assertEquals("mr", ReplyLanguageDetector.detect("Mala sang, ata kay karuya?").language)
        assertEquals("mr", ReplyLanguageDetector.detect("Majha phone kuthe aahe?").language)
    }

    @Test
    fun detectsHindiInDevanagari() {
        assertEquals("hi", ReplyLanguageDetector.detect("मुझे बताओ, यह कैसे करना है?").language)
        assertEquals("hi", ReplyLanguageDetector.detect("आप अभी कहाँ हैं?").language)
    }

    @Test
    fun detectsRomanHindiHinglish() {
        assertEquals("hi", ReplyLanguageDetector.detect("Mujhe batao, abhi kya hua hai?").language)
    }

    @Test
    fun oneHindiWordDoesNotMisrouteMostlyEnglishText() {
        assertEquals("en", ReplyLanguageDetector.detect("The update hai ready.").language)
        assertEquals("en", ReplyLanguageDetector.detect("Sure, main will check this.").language)
    }

    @Test
    fun keepsEnglishOnEnglishReplies() {
        assertEquals("en", ReplyLanguageDetector.detect("The update is ready.").language)
    }

    @Test
    fun defaultsEmptyTextToHindiLocale() {
        assertEquals("hi", ReplyLanguageDetector.detect("").language)
    }
}
