package com.jarvis.assistant.util

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Voice diary entries, one per day, stored on device (SharedPreferences). */
class DiaryStore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_diary", Context.MODE_PRIVATE)

    fun save(dayKey: String, text: String) {
        prefs.edit().putString(dayKey, text).apply()
    }

    fun get(dayKey: String): String? = prefs.getString(dayKey, null)

    fun keys(): List<String> = prefs.all.keys.sortedDescending()

    companion object {
        /** "2026-12-16" for today, yesterday with offset -1, etc. */
        fun dayKey(offsetDays: Int = 0): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            return fmt.format(Date(System.currentTimeMillis() + offsetDays * 86_400_000L))
        }
    }
}
