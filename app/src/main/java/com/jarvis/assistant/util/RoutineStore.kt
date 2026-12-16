package com.jarvis.assistant.util

import android.content.Context
import com.jarvis.assistant.model.AssistantCommand
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved voice routines ("subah ka routine") — a name mapped to a list of steps
 * the assistant executes in order. Everything stays on device (SharedPreferences).
 *
 * Teach:  "yaad rakh subah ka routine — flashlight on, phir volume 50, phir weather batao"
 * Run:    "subah ka routine chalao"
 * List:   "kaun se routine hain"
 * Delete: "subah ka routine bhool jao"
 */
class RoutineStore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_routines", Context.MODE_PRIVATE)

    fun save(name: String, steps: List<AssistantCommand>) {
        val arr = JSONArray()
        steps.forEach { arr.put(toJson(it)) }
        prefs.edit().putString(key(name), arr.toString()).apply()
    }

    /** Steps for [name], or null when no such routine is saved. */
    fun load(name: String): List<AssistantCommand>? {
        val raw = prefs.getString(key(name), null) ?: return null
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) {
            null
        }
    }

    fun list(): List<String> =
        prefs.all.keys.filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX) }.sorted()

    fun delete(name: String): Boolean {
        val k = key(name)
        if (!prefs.contains(k)) return false
        prefs.edit().remove(k).apply()
        return true
    }

    private fun key(name: String) = PREFIX + name.trim().lowercase()

    private fun toJson(cmd: AssistantCommand): JSONObject = JSONObject().apply {
        put("action", cmd.action)
        cmd.target?.let { put("target", it) }
        cmd.message?.let { put("message", it) }
        if (cmd.extra.isNotEmpty()) {
            val e = JSONObject()
            cmd.extra.forEach { (k, v) -> e.put(k, v) }
            put("extra", e)
        }
        cmd.steps?.let { steps ->
            val arr = JSONArray()
            steps.forEach { arr.put(toJson(it)) }
            put("steps", arr)
        }
    }

    private fun fromJson(o: JSONObject): AssistantCommand {
        val stepsArr = o.optJSONArray("steps")
        val steps = if (stepsArr != null && stepsArr.length() > 0) {
            (0 until stepsArr.length()).map { fromJson(stepsArr.getJSONObject(it)) }
        } else null
        val extraObj = o.optJSONObject("extra")
        val extra = mutableMapOf<String, String>()
        extraObj?.keys()?.forEach { k -> extra[k] = extraObj.optString(k, "") }
        return AssistantCommand(
            action = o.optString("action", "reply"),
            target = o.optString("target", null).takeIf { !it.isNullOrBlank() && it != "null" },
            message = o.optString("message", null).takeIf { !it.isNullOrBlank() && it != "null" },
            extra = extra,
            steps = steps
        )
    }

    companion object {
        private const val PREFIX = "r:"
    }
}
