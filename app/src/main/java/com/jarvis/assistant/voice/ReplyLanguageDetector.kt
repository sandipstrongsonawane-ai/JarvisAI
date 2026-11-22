package com.jarvis.assistant.voice

import java.util.Locale

/** Lightweight language routing for Android TTS, including Roman Marathi/Hinglish. */
internal object ReplyLanguageDetector {
    private val marathiLatin = setOf(
        "aahe", "ahe", "aahes", "aahot", "aahet", "ahet", "mala", "tula",
        "tumhala", "majha", "majhi", "majhe", "maza", "mazi", "maze",
        "aamhi", "amhi", "amcha", "amchi", "kasa", "kashi", "kase", "kay",
        "kaay", "kuthe", "ithe", "tithe", "ikde", "tikde", "ata", "aata",
        "zala", "zalay", "jhala", "jhalay", "karuya", "karaycha", "karaychi",
        "kartoy", "kartey", "nahiye", "barobar", "changla", "changli",
        "chhan", "hoil", "namaskar", "sang"
    )

    private val hindiLatin = setOf(
        "hai", "hain", "hoon", "hu", "mujhe", "mujhko", "kya", "kyun",
        "kaise", "kaisa", "mera", "meri", "mere", "tum", "tumhe", "aap",
        "karna", "karunga", "karo", "batao", "raha", "rahi", "abhi",
        "yahan", "wahan", "hua", "kitna", "kab", "kahan", "theek", "accha", "acha",
        "nahi", "nahin", "chahiye", "tha", "thi", "the", "karna", "karein",
        "bolo", "boliye", "samjhao", "samjha", "bataiye", "iska", "uska"
    )

    private val hindiScript = setOf(
        "है", "हैं", "हूँ", "मुझे", "मुझको", "आप", "तुम", "क्यों",
        "कैसे", "करना", "रहा", "रही", "अभी", "यहाँ", "वहाँ", "क्या", "नहीं"
    )

    fun detect(text: String): Locale {
        val normalized = text.lowercase(Locale.ROOT)
        val tokens = Regex("[\\p{L}]+").findAll(normalized).map { it.value }.toSet()
        val marathiScore = tokens.count { it in marathiLatin }
        val hindiScore = tokens.count { it in hindiLatin } +
            (hindiScript.count { normalized.contains(it) } * 2)

        // Marathi has a distinct installed TTS locale on supported Android engines.
        // TextToSpeechHelper falls back safely when the device has no Marathi voice.
        return when {
            marathiScore >= 2 -> Locale("mr", "IN")
            hindiScore >= 2 -> Locale("hi", "IN")
            text.any { it in '\u0900'..'\u097F' } -> Locale("hi", "IN")
            tokens.isNotEmpty() -> Locale("en", "IN")
            else -> Locale("hi", "IN")
        }
    }
}
