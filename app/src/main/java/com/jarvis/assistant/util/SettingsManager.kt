package com.jarvis.assistant.util

import android.content.Context

/**
 * Manages user preferences — voice, language, theme, background listen, etc.
 */
class SettingsManager(context: Context) {

    companion object {
        const val DEFAULT_ELEVENLABS_VOICE_ID = "RABOvaPec1ymXz02oDQi"
    }

    private val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)
    private val secureApiKeys = SecureApiKeyStore(context)

    // Voice
    fun getVoiceSpeed(): Float = prefs.getFloat("voice_speed", 1.0f)
    fun setVoiceSpeed(speed: Float) = prefs.edit().putFloat("voice_speed", speed).apply()

    fun getVoicePitch(): Float = prefs.getFloat("voice_pitch", 1.0f)
    fun setVoicePitch(pitch: Float) = prefs.edit().putFloat("voice_pitch", pitch).apply()

    fun getVoiceType(): String = prefs.getString("voice_type", "female") ?: "female"
    fun setVoiceType(type: String) = prefs.edit().putString("voice_type", type).apply()

    /** Prefer ElevenLabs human voice when an encrypted runtime key is available. */
    fun getPreferCloudVoice(): Boolean =
        prefs.getBoolean("prefer_cloud_voice", getElevenLabsApiKey().isNotBlank())

    fun setPreferCloudVoice(enabled: Boolean) =
        prefs.edit().putBoolean("prefer_cloud_voice", enabled).apply()

    // Language: "auto" | "en" | "hi" | "en-GB"
    fun getAssistantLanguage(): String = prefs.getString("assistant_lang", "auto") ?: "auto"
    fun setAssistantLanguage(lang: String) = prefs.edit().putString("assistant_lang", lang).apply()

    // UI
    fun getArcReactorColor(): String = prefs.getString("reactor_color", "#00E5FF") ?: "#00D4FF"
    fun setArcReactorColor(color: String) = prefs.edit().putString("reactor_color", color).apply()

    fun getGlowIntensity(): Float = prefs.getFloat("glow_intensity", 1.0f)
    fun setGlowIntensity(intensity: Float) = prefs.edit().putFloat("glow_intensity", intensity).apply()

    fun getTheme(): String = prefs.getString("theme", "dark") ?: "dark"
    fun setTheme(theme: String) = prefs.edit().putString("theme", theme).apply()

    // Behavior
    fun getSmartSuggestionsEnabled(): Boolean = prefs.getBoolean("smart_suggestions", true)
    fun setSmartSuggestionsEnabled(enabled: Boolean) =
        prefs.edit().putBoolean("smart_suggestions", enabled).apply()

    fun getMemoryRetentionDays(): Int = prefs.getInt("memory_days", 30)
    fun setMemoryRetentionDays(days: Int) = prefs.edit().putInt("memory_days", days).apply()

    fun getLastLocationUpdate(): Long = prefs.getLong("last_location_update", 0)
    fun setLastLocationUpdate(time: Long) = prefs.edit().putLong("last_location_update", time).apply()

    fun getLastWeatherUpdate(): Long = prefs.getLong("last_weather_update", 0)
    fun setLastWeatherUpdate(time: Long) = prefs.edit().putLong("last_weather_update", time).apply()

    fun getUserName(): String = prefs.getString("user_name", "User") ?: "User"
    fun setUserName(name: String) = prefs.edit().putString("user_name", name).apply()

    fun getUseShortAnswers(): Boolean = prefs.getBoolean("short_answers", false)
    fun setUseShortAnswers(use: Boolean) = prefs.edit().putBoolean("short_answers", use).apply()

    fun getGroqApiKey(): String = secureApiKeys.get("groq") ?: ""
    fun setGroqApiKey(value: String) = secureApiKeys.put("groq", value)
    fun getGeminiApiKey(): String = secureApiKeys.get("gemini") ?: ""
    fun setGeminiApiKey(value: String) = secureApiKeys.put("gemini", value)
    fun getDeepSeekApiKey(): String = secureApiKeys.get("deepseek") ?: ""
    fun setDeepSeekApiKey(value: String) = secureApiKeys.put("deepseek", value)

    // User-configurable OpenAI-compatible provider. Endpoint must be HTTPS except localhost for development.
    fun getCustomAiApiKey(): String = secureApiKeys.get("custom_ai") ?: ""
    fun setCustomAiApiKey(value: String) = secureApiKeys.put("custom_ai", value)
    fun getCustomAiBaseUrl(): String = prefs.getString("custom_ai_base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"
    fun setCustomAiBaseUrl(value: String) {
        val normalized = value.trim().trimEnd('/')
        if (normalized.startsWith("https://") || normalized.startsWith("http://10.0.2.2") || normalized.startsWith("http://127.0.0.1")) {
            prefs.edit().putString("custom_ai_base_url", normalized).apply()
        }
    }
    fun getCustomAiModel(): String = prefs.getString("custom_ai_model", "gpt-4o-mini") ?: "gpt-4o-mini"
    fun setCustomAiModel(value: String) {
        val normalized = value.trim()
        if (normalized.isNotBlank() && normalized.length <= 120) prefs.edit().putString("custom_ai_model", normalized).apply()
    }

    fun getElevenLabsApiKey(): String = secureApiKeys.get("elevenlabs") ?: ""
    fun setElevenLabsApiKey(value: String) {
        secureApiKeys.put("elevenlabs", value)
        if (value.isNotBlank()) setPreferCloudVoice(true)
    }

    fun getElevenLabsVoiceId(): String =
        secureApiKeys.get("elevenlabs_voice_id")
            ?.takeIf { it.matches(Regex("^[A-Za-z0-9_-]{8,64}$")) }
            ?: DEFAULT_ELEVENLABS_VOICE_ID

    fun setElevenLabsVoiceId(value: String) {
        val normalized = value.trim()
        if (normalized.matches(Regex("^[A-Za-z0-9_-]{8,64}$"))) {
            secureApiKeys.put("elevenlabs_voice_id", normalized)
        }
    }

    fun getOpenWeatherApiKey(): String = secureApiKeys.get("openweather") ?: ""
    fun setOpenWeatherApiKey(value: String) = secureApiKeys.put("openweather", value)

    fun clear() { prefs.edit().clear().apply(); secureApiKeys.clear() }

    fun getFirstLaunchTime(): Long {
        val t = prefs.getLong("first_launch_time", 0L)
        return if (t == 0L) {
            val now = System.currentTimeMillis()
            prefs.edit().putLong("first_launch_time", now).apply()
            now
        } else t
    }

    fun hasGivenFeedback(): Boolean = prefs.getBoolean("feedback_given", false)
    fun markFeedbackGiven() = prefs.edit().putBoolean("feedback_given", true).apply()

    // Background wake-word listening (must stay INSIDE the class)
    
    /** On-device wake-word master switch (Voicute only). */
    fun getWakeWordEnabled(): Boolean = prefs.getBoolean("wake_word", true)
    fun setWakeWordEnabled(v: Boolean) = prefs.edit().putBoolean("wake_word", v).apply()

    fun getBackgroundListen(): Boolean = prefs.getBoolean("background_listen", true)
    
    /** Legacy preference retained for migration; continuous Google STT wake is disabled. */
    fun getSttContinuousWake(): Boolean = prefs.getBoolean("stt_continuous_wake", false)
    fun setSttContinuousWake(enabled: Boolean) =
        prefs.edit().putBoolean("stt_continuous_wake", enabled).apply()

    fun setBackgroundListen(enabled: Boolean) =
        prefs.edit().putBoolean("background_listen", enabled).apply()

    fun getActiveSuitId(): String = prefs.getString("active_suit_id", "mark_1") ?: "mark_1"
    fun setActiveSuitId(id: String) = prefs.edit().putString("active_suit_id", id).apply()
    fun getSystemMode(): String = prefs.getString("system_mode", "BALANCED") ?: "BALANCED"
    fun setSystemMode(mode: String) = prefs.edit().putString("system_mode", mode).apply()
    fun getSuitPrimaryColor(): String = prefs.getString("suit_primary", "#C41E3A") ?: "#C41E3A"
    fun setSuitPrimaryColor(color: String) = prefs.edit().putString("suit_primary", color).apply()
    fun getSuitSecondaryColor(): String = prefs.getString("suit_secondary", "#F5C518") ?: "#F5C518"
    fun setSuitSecondaryColor(color: String) = prefs.edit().putString("suit_secondary", color).apply()


    fun getProactiveAlertsEnabled(): Boolean = prefs.getBoolean("proactive_alerts", true)
    fun setProactiveAlertsEnabled(enabled: Boolean) = prefs.edit().putBoolean("proactive_alerts", enabled).apply()
    fun getBatteryAlertThreshold(): Int = prefs.getInt("battery_alert_threshold", 20)
    fun setBatteryAlertThreshold(pct: Int) = prefs.edit().putInt("battery_alert_threshold", pct.coerceIn(5, 50)).apply()
    fun getCalendarAlertMinutes(): Int = prefs.getInt("calendar_alert_minutes", 15)
    fun setCalendarAlertMinutes(mins: Int) = prefs.edit().putInt("calendar_alert_minutes", mins.coerceIn(5, 60)).apply()


    fun getClapWakeEnabled(): Boolean = prefs.getBoolean("clap_wake", false)
    fun setClapWakeEnabled(v: Boolean) = prefs.edit().putBoolean("clap_wake", v).apply()
    fun getClapSensitivity(): Float = prefs.getFloat("clap_sensitivity", 1.6f)
    fun setClapSensitivity(v: Float) = prefs.edit().putFloat("clap_sensitivity", v).apply()


    fun setProactiveEnabled(enabled: Boolean) = prefs.edit().putBoolean("proactive_enabled", enabled).apply()
    fun getProactiveEnabled(): Boolean = prefs.getBoolean("proactive_enabled", true)

    fun setBriefSpeech(brief: Boolean) = prefs.edit().putBoolean("brief_speech", brief).apply()
    fun getBriefSpeech(): Boolean = prefs.getBoolean("brief_speech", false)


    fun getQuietHoursEnabled(): Boolean = prefs.getBoolean("quiet_hours_enabled", true)
    fun setQuietHoursEnabled(v: Boolean) = prefs.edit().putBoolean("quiet_hours_enabled", v).apply()
    fun getQuietStartHour(): Int = prefs.getInt("quiet_start_hour", 22)
    fun getQuietEndHour(): Int = prefs.getInt("quiet_end_hour", 7)
    fun setQuietHours(startHour: Int, endHour: Int) {
        prefs.edit().putInt("quiet_start_hour", startHour.coerceIn(0, 23))
            .putInt("quiet_end_hour", endHour.coerceIn(0, 23)).apply()
    }


    /** Dangerous: keeps Google STT mic open. Always default false. */
    fun getContinuousMicWake(): Boolean = prefs.getBoolean("continuous_mic_wake", false)
    fun setContinuousMicWake(v: Boolean) = prefs.edit().putBoolean("continuous_mic_wake", v).apply()

}
