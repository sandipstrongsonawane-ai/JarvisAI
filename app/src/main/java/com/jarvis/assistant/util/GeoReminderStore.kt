package com.jarvis.assistant.util

import android.content.Context
import org.json.JSONObject

/**
 * Location-based places + geofence reminders (all on device).
 *
 * Save a spot:  "ghar ki location yahan save karo"
 * Arm a fence: "ghar pahunch ke reminder — shopping ka saman laana"
 * Trigger:      within ~150m of a saved place, the service speaks the message.
 */
class GeoReminderStore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_geo", Context.MODE_PRIVATE)

    data class Place(val lat: Double, val lon: Double)

    fun savePlace(name: String, lat: Double, lon: Double) {
        prefs.edit().putString(key(name), "$lat,$lon").apply()
    }

    fun getPlace(name: String): Place? {
        val raw = prefs.getString(key(name), null) ?: return null
        val parts = raw.split(",")
        val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: return null
        return Place(lat, lon)
    }

    /** Multiple reminders per place are allowed (timestamped keys). */
    fun addFence(place: String, message: String) {
        prefs.edit().putString("f:${place.lowercase()}:${System.currentTimeMillis()}", message).apply()
    }

    fun fenceCount(): Int = prefs.all.keys.count { it.startsWith("f:") }

    /** Place whose saved coordinates are within ~150m of (lat, lon), or null. */
    fun nearestPlace(lat: Double, lon: Double): String? {
        prefs.all.forEach { (k, v) ->
            if (!k.startsWith("p:") || v !is String) return@forEach
            val parts = v.split(",")
            val plat = parts.getOrNull(0)?.toDoubleOrNull() ?: return@forEach
            val plon = parts.getOrNull(1)?.toDoubleOrNull() ?: return@forEach
            if (distanceMeters(lat, lon, plat, plon) <= 150.0) return k.removePrefix("p:")
        }
        return null
    }

    /** Removes and returns all pending messages for [place] (joined), or null if none. */
    fun removeFencesAt(place: String): String? {
        val prefix = "f:${place.lowercase()}:"
        val msgs = prefs.all.filterKeys { it.startsWith(prefix) }.values.filterIsInstance<String>()
        if (msgs.isEmpty()) return null
        val ed = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { ed.remove(it) }
        ed.apply()
        return msgs.joinToString(" and ")
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun key(name: String) = "p:" + name.trim().lowercase()
}
