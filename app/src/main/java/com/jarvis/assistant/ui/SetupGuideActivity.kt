package com.jarvis.assistant.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.service.AssistantForegroundService
import com.jarvis.assistant.util.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SetupGuideActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main)
    private var tts: com.jarvis.assistant.voice.TextToSpeechHelper? = null
    private lateinit var statusBox: LinearLayout
    private lateinit var settings: SettingsManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsManager(this)
        val root = ScrollView(this).apply { setBackgroundColor(0xFF03080E.toInt()) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 80)
        }
        root.addView(col)

        col.addView(tv("JARVIS SETUP", 22f, 0xFFFFFFFF.toInt(), bold = true))
        col.addView(tv("Main tumhe step-by-step bataungi. Jo bhi missing hai, bas button dabao.", 14f, 0xFFB8ECFF.toInt()).also { it.setPadding(0,12,0,24) })

        val geminiOk = settings.getGeminiApiKey().trim().isNotBlank()
        col.addView(card("1. Gemini dimaag (sabse zaroori)", if (geminiOk) "✅ Connected" else "❌ Missing — iske bina main soch/bol nahi paungi", if (!geminiOk) "Gemini key daalo" else "Key badlo") {
            startActivity(Intent(this, com.jarvis.assistant.settings.SettingsActivity::class.java).putExtra("focus","gemini_key"))
        })

        statusBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(statusBox)

        col.addView(Button(this).apply {
            text = "Sab check karo (refresh)"
            setOnClickListener { renderPerms() }
        })

        col.addView(tv("\nKaise use karein", 16f, 0xFF00D9FF.toInt(), true))
        col.addView(tv("• Mic button dabao ya \"Hey Jarvis\" bolo (agar wake word on hai).\n• Seedha bolo: \"Instagram kholo\", \"10 minute ka timer lagao\", \"Flashlight on karo\", \"Mummy ko call lagao\".\n• Main command samajh ke kaam karungi, sirf baat nahi.\n• Har baar wake word pe main situation dekh ke respond karungi.", 14f, 0xFFB8ECFF.toInt()))

        col.addView(Button(this).apply {
            text = "Done — Jarvis start karo"
            setOnClickListener {
                try {
                    startForegroundService(
                        Intent(this@SetupGuideActivity, AssistantForegroundService::class.java)
                            .setAction(com.jarvis.assistant.widget.JarvisWidgetActionReceiver.ACTION_START_LISTENING)
                    )
                } catch (_: Exception) {}
                finish()
            }
        })

        setContentView(root)
        renderPerms()
        // Key-save flow already speaks through the service — stay silent here so
        // two TTS instances never talk over each other.
        if (!intent.getBooleanExtra("silent", false)) speakSetupIntro()
    }

    override fun onResume() {
        super.onResume()
        if (::statusBox.isInitialized) renderPerms()
    }

    private fun renderPerms() {
        statusBox.removeAllViews()
        statusBox.addView(tv("\n2. Permissions (key ke baad ye do)", 16f, 0xFF00D9FF.toInt(), true))

        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        statusBox.addView(card("Microphone", if (mic) "✅ Mil gaya" else "❌ Zaroori — tumhari awaaz sunne ke liye", if (mic) null else "Allow mic") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 101)
        })

        val allFiles = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        statusBox.addView(card(
            "Storage (Hunter voice + Vosk models)",
            if (allFiles) "✅ Mil gaya" else "❌ Zaroori — Download/pocket-tts aur Download/vosk-hi padhne ke liye",
            if (allFiles) null else "Allow all files"
        ) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {
                    toast("Storage settings nahi khuli")
                }
            }
        })

        val sms = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        statusBox.addView(card("Messages (SMS)", if (sms) "✅ Mil gaya" else "⚠️ Messages padhne/missed SMS ke liye", if (sms) null else "Allow SMS") {
            requestPermissions(arrayOf(Manifest.permission.READ_SMS), 102)
        })

        val callLog = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
        statusBox.addView(card("Call log", if (callLog) "✅ Mil gaya" else "⚠️ Kisne call kiya, uske liye", if (callLog) null else "Allow call log") {
            requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 103)
        })

        val notif = isNotificationListenerEnabled()
        statusBox.addView(card("Notification access", if (notif) "✅ Mil gaya" else "⚠️ Notifications padhne/control ke liye", if (notif) null else "Open settings") {
            try { startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) } catch (_: Exception) { toast("Settings nahi khuli") }
        })

        val acc = isAccessibilityEnabled()
        statusBox.addView(card("Accessibility (phone control)", if (acc) "✅ Mil gaya" else "⚠️ Screen tap/scroll/WhatsApp auto-send ke liye", if (acc) null else "Open settings") {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) { toast("Settings nahi khuli") }
        })

        val overlay = Settings.canDrawOverlays(this)
        statusBox.addView(card("Overlay (HUD dikhaane ke liye)", if (overlay) "✅ Mil gaya" else "⚠️ Screen par Jarvis HUD dikhane ke liye", if (overlay) null else "Allow overlay") {
            try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        })

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batt = pm.isIgnoringBatteryOptimizations(packageName)
        statusBox.addView(card("Battery optimization off", if (batt) "✅ OK" else "⚠️ Taaki background me band na ho", if (batt) null else "Allow") {
            try {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") }
                startActivity(i)
            } catch (_: Exception) { toast("Manual: battery settings me jao") }
        })

        val wake = settings.getWakeWordEnabled() && settings.getBackgroundListen()
        statusBox.addView(card("Wake word (\"Hey Jarvis\")", if (wake) "✅ ON" else "OFF — sirf button se sunegi", if (wake) "Turn off" else "Turn on") {
            settings.setWakeWordEnabled(!wake)
            settings.setBackgroundListen(!wake)
            renderPerms()
            toast(if (!wake) "Wake word ON" else "Wake word OFF")
        })
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(packageName)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
        val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabled.any { it.resolveInfo.serviceInfo.packageName == packageName }
    }

    private fun speakSetupIntro() {
        val missing = mutableListOf<String>()
        if (settings.getGeminiApiKey().isBlank()) missing.add("Gemini key")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing.add("microphone")
        if (!isAccessibilityEnabled()) missing.add("accessibility")
        val msg = if (missing.isEmpty()) {
            "Sab set hai. Ab bas mujhe bulao, main tumhara phone control kar dungi."
        } else {
            "Main tumhari Jarvis hoon. Setup ke liye ${missing.joinToString(", ")} dena baaki hai. Screen par buttons hain, ek ek karke allow kar do."
        }
        speak(msg)
    }

    private fun speak(text: String) {
        scope.launch {
            try {
                // One shared Hunter-first TTS helper — no separate Gemini TTS
                // instance that could talk over the service in a different voice.
                val helper = tts ?: com.jarvis.assistant.voice.TextToSpeechHelper(this@SetupGuideActivity)
                    .also { tts = it }
                helper.speakAwait(text)
            } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        try { scope.cancel() } catch (_: Exception) {}
    }

    private fun card(title: String, status: String, action: String?, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 24)
            setBackgroundColor(0xFF0A1825.toInt())
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = 16
            layoutParams = lp
            addView(tv(title, 15f, 0xFF00D9FF.toInt(), true))
            addView(tv(status, 13f, 0xFFB8ECFF.toInt()))
            if (action != null) addView(Button(this@SetupGuideActivity).apply { text = action; setOnClickListener { onClick() } })
        }
    }

    private fun tv(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
