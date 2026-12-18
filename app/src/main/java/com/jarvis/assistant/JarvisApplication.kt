package com.jarvis.assistant

import android.app.Application
import com.jarvis.assistant.diagnostics.CrashHandler

class JarvisApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        // Start loading the Hunter on-device voice as early as possible so the very
        // first reply doesn't have to wait (or fall back to a cloud voice).
        try {
            if (com.jarvis.assistant.util.SettingsManager(this).getHunterTtsEnabled()) {
                com.jarvis.assistant.voice.PocketTtsEngine.shared(this)
            }
        } catch (_: Exception) {}
    }
}
