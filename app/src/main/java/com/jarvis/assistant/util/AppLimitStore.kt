package com.jarvis.assistant.util

import android.content.Context

/**
 * Per-app daily time limits ("Instagram 30 minute rok do").
 * Key = lowercase app name fragment (matched against the foreground package),
 * value = minutes. Checked against foreground time tracked by the
 * accessibility service; alert is spoken by the assistant service.
 */
class AppLimitStore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_app_limits", Context.MODE_PRIVATE)

    fun setLimit(app: String, minutes: Int) {
        prefs.edit().putInt(app.trim().lowercase(), minutes.coerceIn(1, 480)).apply()
    }

    fun removeLimit(app: String): Boolean {
        val k = app.trim().lowercase()
        if (!prefs.contains(k)) return false
        prefs.edit().remove(k).apply()
        return true
    }

    fun getAll(): Map<String, Int> =
        prefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap()
}
