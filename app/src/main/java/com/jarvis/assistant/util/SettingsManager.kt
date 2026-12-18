package com.jarvis.assistant.util

import android.content.Context

/**
 * Manages user preferences — voice, language, theme, background listen, etc.
 */
class SettingsManager(context: Context) {

    private val prefs = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)

    // Voice
    fun getVoiceSpeed(): Float = prefs.getFloat("voice_speed", 1.0f)
    fun setVoiceSpeed(speed: Float) = prefs.edit().putFloat("voice_speed", speed).apply()

    fun getVoicePitch(): Float = prefs.getFloat("voice_pitch", 1.0f)
    fun setVoicePitch(pitch: Float) = prefs.edit().putFloat("voice_pitch", pitch).apply()

    fun getVoiceType(): String = prefs.getString("voice_type", "male") ?: "male"
    fun setVoiceType(type: String) = prefs.edit().putString("voice_type", type).apply()

    /**
     * Prefer ElevenLabs human voice when online + API key set.
     * Defaults to true: setting a key used to leave this off, so the app stayed on the
     * robotic system voice and looked broken. Without a key nothing is attempted anyway.
     */
    fun getPreferCloudVoice(): Boolean = prefs.getBoolean("prefer_cloud_voice", true)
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

    fun clear() = prefs.edit().clear().apply()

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
    
    /** Wake-word master switch. Maya-style always-on: default ON so "Hey Jarvis" works out of the box. */
    fun getWakeWordEnabled(): Boolean = prefs.getBoolean("wake_word_enabled_v2", true)
    fun setWakeWordEnabled(v: Boolean) = prefs.edit().putBoolean("wake_word_enabled_v2", v).apply()

    fun getBackgroundListen(): Boolean = prefs.getBoolean("background_listen_v2", true)
    fun setBackgroundListen(enabled: Boolean) =
        prefs.edit().putBoolean("background_listen_v2", enabled).apply()

    /** Google STT continuous "hey jarvis" — higher battery/beep loop risk; off by default. */
    fun getSttContinuousWake(): Boolean = prefs.getBoolean("stt_continuous_wake_v2", false)
    fun setSttContinuousWake(enabled: Boolean) =
        prefs.edit().putBoolean("stt_continuous_wake_v2", enabled).apply()

    // Fun features
    fun getFunSuitEnabled(): Boolean = prefs.getBoolean("fun_suit_enabled", false)
    fun setFunSuitEnabled(enabled: Boolean) = prefs.edit().putBoolean("fun_suit_enabled", enabled).apply()

    // Voice diary — on by default (assistant feature), toggle disables it.
    fun getVoiceDiaryEnabled(): Boolean = prefs.getBoolean("voice_diary_enabled", true)
    fun setVoiceDiaryEnabled(enabled: Boolean) = prefs.edit().putBoolean("voice_diary_enabled", enabled).apply()

    fun getChargingRitualEnabled(): Boolean = prefs.getBoolean("charging_ritual_enabled", false)
    fun setChargingRitualEnabled(enabled: Boolean) = prefs.edit().putBoolean("charging_ritual_enabled", enabled).apply()

    // Hindi podcast briefing — on by default, toggle disables it.
    fun getHindiPodcastEnabled(): Boolean = prefs.getBoolean("hindi_podcast_enabled", true)
    fun setHindiPodcastEnabled(enabled: Boolean) = prefs.edit().putBoolean("hindi_podcast_enabled", enabled).apply()

    // Location reminders
    fun getLocationRemindersEnabled(): Boolean = prefs.getBoolean("location_reminders_enabled", true)
    fun setLocationRemindersEnabled(enabled: Boolean) = prefs.edit().putBoolean("location_reminders_enabled", enabled).apply()

    // Live translate
    fun getLiveTranslateEnabled(): Boolean = prefs.getBoolean("live_translate_enabled", false)
    fun setLiveTranslateEnabled(enabled: Boolean) = prefs.edit().putBoolean("live_translate_enabled", enabled).apply()

    // App time limits
    fun getAppLimitsEnabled(): Boolean = prefs.getBoolean("app_limits_enabled", false)
    fun setAppLimitsEnabled(enabled: Boolean) = prefs.edit().putBoolean("app_limits_enabled", enabled).apply()

    /** Maya-style follow-up: after a reply, keep the mic open briefly for the next command. Default ON. */
    fun getAutoFollowUpListen(): Boolean = prefs.getBoolean("auto_follow_up_listen_v1", true)
    fun setAutoFollowUpListen(enabled: Boolean) =
        prefs.edit().putBoolean("auto_follow_up_listen_v1", enabled).apply()

    /** Maya-style barge-in: talk over Jarvis to interrupt its reply (default off — self-echo can cut replies). */
    fun getBargeIn(): Boolean = prefs.getBoolean("barge_in_v2", false)
    fun setBargeIn(enabled: Boolean) =
        prefs.edit().putBoolean("barge_in_v2", enabled).apply()

    /** Hunter on-device Hindi voice (PocketTTS engine, extracted from Maya). Default ON. */
    fun getHunterTtsEnabled(): Boolean = prefs.getBoolean("hunter_tts_v1", true)
    fun setHunterTtsEnabled(enabled: Boolean) =
        prefs.edit().putBoolean("hunter_tts_v1", enabled).apply()

    /** Announce incoming messages/calls by voice when a notification arrives. Default OFF (can be noisy/slow). */
    fun getAnnounceNotifications(): Boolean = prefs.getBoolean("announce_notifications_v1", false)
    fun setAnnounceNotifications(enabled: Boolean) =
        prefs.edit().putBoolean("announce_notifications_v1", enabled).apply()

    /** Use Deepgram cloud ASR for command listening (needs Deepgram key; better Hinglish). */
    fun getUseDeepgramStt(): Boolean = prefs.getBoolean("use_deepgram_stt_v1", false)
    fun setUseDeepgramStt(enabled: Boolean) =
        prefs.edit().putBoolean("use_deepgram_stt_v1", enabled).apply()

    /** On-device Vosk STT (Maya-style "ears"): offline, private, fast start. Default OFF. */
    fun getUseVoskStt(): Boolean = prefs.getBoolean("use_vosk_stt_v1", false)
    fun wasVoskSttConfigured(): Boolean = prefs.contains("use_vosk_stt_v1")
    fun setUseVoskStt(enabled: Boolean) =
        prefs.edit().putBoolean("use_vosk_stt_v1", enabled).apply()

    /** Voice personality: friend (default) / girlfriend / professional / funny. */
    fun getPersona(): String = prefs.getString("persona_v1", "friend") ?: "friend"

    /** Gemini TTS voice name (Aoede, Kore, Leda...). Blank = auto from persona. */
    fun getGeminiTtsVoice(): String = prefs.getString("gemini_tts_voice", "") ?: ""
    fun setGeminiTtsVoice(v: String) = prefs.edit().putString("gemini_tts_voice", v).apply()
    fun setPersona(p: String) = prefs.edit().putString("persona_v1", p).apply()

    /** Charging ritual: offer night DND when the charger is plugged in. */
    fun getChargingRitual(): Boolean = prefs.getBoolean("charging_ritual_v1", true)
    fun setChargingRitual(v: Boolean) = prefs.edit().putBoolean("charging_ritual_v1", v).apply()

    /** Sleep mode ("so jao") — conversation mic off, on-device wake stays armed. */
    fun getAsleep(): Boolean = prefs.getBoolean("asleep_v1", false)
    fun setAsleep(v: Boolean) = prefs.edit().putBoolean("asleep_v1", v).apply()

    fun getActiveSuitId(): String = prefs.getString("active_suit_id", "mark_1") ?: "mark_1"
    fun setActiveSuitId(id: String) = prefs.edit().putString("active_suit_id", id).apply()
    fun getSystemMode(): String = prefs.getString("system_mode", "BALANCED") ?: "BALANCED"
    fun setSystemMode(mode: String) = prefs.edit().putString("system_mode", mode).apply()
    fun getSuitPrimaryColor(): String = prefs.getString("suit_primary", "#C41E3A") ?: "#C41E3A"
    fun setSuitPrimaryColor(color: String) = prefs.edit().putString("suit_primary", color).apply()
    fun getSuitSecondaryColor(): String = prefs.getString("suit_secondary", "#F5C518") ?: "#F5C518"
    fun setSuitSecondaryColor(color: String) = prefs.edit().putString("suit_secondary", color).apply()


    /** Proactive alerts (battery/calendar nudges). Default OFF to avoid noisy/slow background chatter. */
    fun getProactiveAlertsEnabled(): Boolean = prefs.getBoolean("proactive_alerts", false)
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

    // === Cloud API Keys (runtime override; BuildConfig/local.properties used as fallback) ===

    fun getGeminiApiKey(): String = prefs.getString("gemini_api_key", "") ?: ""
    fun setGeminiApiKey(key: String) = prefs.edit().putString("gemini_api_key", key.trim()).apply()

    fun getGroqApiKey(): String = prefs.getString("groq_api_key", "") ?: ""
    fun setGroqApiKey(key: String) = prefs.edit().putString("groq_api_key", key.trim()).apply()

    fun getElevenLabsApiKey(): String = prefs.getString("elevenlabs_api_key", "") ?: ""
    fun setElevenLabsApiKey(key: String) = prefs.edit().putString("elevenlabs_api_key", key.trim()).apply()

    fun getElevenLabsVoiceId(): String = prefs.getString("elevenlabs_voice_id", "") ?: ""
    fun setElevenLabsVoiceId(id: String) = prefs.edit().putString("elevenlabs_voice_id", id.trim()).apply()

    /** Deepgram API key for high-quality ASR. */
    fun getDeepgramApiKey(): String = prefs.getString("deepgram_api_key", "") ?: ""
    fun setDeepgramApiKey(key: String) = prefs.edit().putString("deepgram_api_key", key.trim()).apply()

    /** Use Deepgram for ASR (requires API key). */
    fun getUseDeepgramAsr(): Boolean = prefs.getBoolean("use_deepgram_asr", false)
    fun setUseDeepgramAsr(enabled: Boolean) = prefs.edit().putBoolean("use_deepgram_asr", enabled).apply()

}
