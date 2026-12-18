package com.jarvis.assistant.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small on-device ring log for debugging without ADB. No secrets. */
object JarvisLog {
    private const val MAX = 120
    private val lines = ArrayDeque<String>(MAX)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun d(tag: String, msg: String) {
        val clean = msg.replace(Regex("\\s+"), " ").trim().take(240)
        val line = "${fmt.format(Date())} $tag: $clean"
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        android.util.Log.d(tag, clean)
    }

    @Synchronized
    fun e(tag: String, msg: String) {
        d(tag, "ERR $msg")
    }

    @Synchronized
    fun dump(limit: Int = 60): String {
        if (lines.isEmpty()) return "No logs yet."
        return lines.takeLast(limit).joinToString("\n")
    }

    @Synchronized
    fun clear() {
        lines.clear()
    }
}
