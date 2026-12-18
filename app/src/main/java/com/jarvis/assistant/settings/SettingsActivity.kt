package com.jarvis.assistant.settings

import com.jarvis.assistant.security.AppLockManager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.util.PersistentMemory
import com.jarvis.assistant.util.SettingsManager
import com.jarvis.assistant.voice.TextToSpeechHelper
import com.jarvis.assistant.voice.VoiceAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: SettingsManager
    private lateinit var memory: PersistentMemory
    private lateinit var tts: TextToSpeechHelper
    private lateinit var voiceAuth: VoiceAuthManager
    private lateinit var voiceTypeLabel: TextView
    private lateinit var noteText: TextView
    private lateinit var voiceAuthStatus: TextView
    private val voiceChipRefs = mutableMapOf<String, LinearLayout>()
    private val scope = CoroutineScope(Dispatchers.Main)

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) runEnrollment() else toast("Microphone permission is needed to enroll your voice.") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsManager(this)
        memory = PersistentMemory(this)
        tts = TextToSpeechHelper(this)
        voiceAuth = VoiceAuthManager(this)
        setContentView(FrameLayout(this).apply {
            setBackgroundResource(R.drawable.glass_screen_bg)
            addView(com.jarvis.assistant.ui.CornerFrameView(this@SettingsActivity))
            addView(buildUi())
        })
    }

    private val cyan = Color.parseColor("#00D9FF")
    private val cyanDim = Color.parseColor("#007A99")
    private val hudText = Color.parseColor("#B8ECFF")
    private val hudTextDim = Color.parseColor("#5A8A99")
    private val bg = Color.parseColor("#03080E")

    private fun hudButton(label: String, filled: Boolean = false, iconRes: Int? = null, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(if (filled) Color.parseColor("#03080E") else cyan)
        background = ContextCompat.getDrawable(
            this@SettingsActivity,
            if (filled) R.drawable.glass_button_filled else R.drawable.glass_button_bg
        )
        if (iconRes != null) {
            setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
            compoundDrawablePadding = 20
        }
        setPadding(32, 28, 32, 28)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = 16
        layoutParams = lp
        setOnClickListener { onClick() }
    }

    private fun linkRow(iconRes: Int, title: String, subtitle: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.glass_button_bg)
        setPadding(28, 24, 28, 24)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = 14
        layoutParams = lp
        addView(ImageView(this@SettingsActivity).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val size = 88
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = 24 }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(2, cyanDim)
                setColor(Color.parseColor("#0A1825"))
            }
            setPadding(20, 20, 20, 20)
        })

        addView(LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@SettingsActivity).apply {
                text = title
                setTextColor(cyan)
                textSize = 15f
                typeface = Typeface.MONOSPACE
            })
            addView(TextView(this@SettingsActivity).apply {
                text = subtitle
                setTextColor(hudTextDim)
                textSize = 12f
            })
        })

        addView(TextView(this@SettingsActivity).apply {
            text = "\u203A"
            setTextColor(cyanDim)
            textSize = 22f
        })

        setOnClickListener { onClick() }
    }

    private fun sectionCard(builder: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.glass_card_bg)
        setPadding(36, 32, 36, 32)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = 32
        layoutParams = lp
        builder()
    }

    private fun sectionTitle(text: String, iconRes: Int = 0) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(this@SettingsActivity).apply {
            layoutParams = LinearLayout.LayoutParams(6, 36)
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.hud_accent_bar)
        })
        if (iconRes != 0) {
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams(32, 32).apply { marginStart = 12; marginEnd = 4 }
            })
        }
        addView(TextView(this@SettingsActivity).apply {
            this.text = "  ${text.uppercase()}"
            setTextColor(cyan)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.05f
        })
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = 16
        layoutParams = lp
    }

    private fun bodyText(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(hudText)
        textSize = 13f
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = 12
        layoutParams = lp
    }

    private fun hudEditText(initial: String) = EditText(this).apply {
        setText(initial)
        setTextColor(Color.WHITE)
        setHintTextColor(hudTextDim)
        background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.glass_button_bg)
        setPadding(28, 20, 28, 20)
    }

    // Voice type selector card — icon + label, highlighted border when selected
    private fun voiceTypeChip(type: String, iconRes: Int, selected: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setPadding(16, 32, 16, 32)
        background = GradientDrawable().apply {
            cornerRadius = 28f
            setColor(if (selected) Color.parseColor("#1A00D9FF") else Color.TRANSPARENT)
            setStroke(3, if (selected) cyan else Color.parseColor("#1A3040"))
        }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp.marginEnd = 12
        layoutParams = lp

        addView(ImageView(this@SettingsActivity).apply {
            setImageResource(iconRes)
            layoutParams = LinearLayout.LayoutParams(48, 48)
        })
        addView(TextView(this@SettingsActivity).apply {
            text = type.uppercase()
            setTextColor(if (selected) cyan else hudTextDim)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            val tlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            tlp.topMargin = 8
            layoutParams = tlp
        })

        setOnClickListener { onClick() }
    }

    private fun buildUi(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 80)
        }

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@SettingsActivity).apply {
                layoutParams = LinearLayout.LayoutParams(8, 48)
                background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.hud_accent_bar)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = "  J.A.R.V.I.S — SETTINGS"
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.MONOSPACE
            })
        })

        // Usage stats + feedback as icon link-rows
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 28
            layoutParams = lp
            addView(linkRow(R.drawable.ic_stats, "USAGE STATS", "View system usage and activity") {
                startActivity(Intent(this@SettingsActivity, StatsActivity::class.java))
            })
            addView(linkRow(R.drawable.ic_feedback, "SEND FEEDBACK", "Help improve J.A.R.V.I.S") {
                startActivity(Intent(this@SettingsActivity, FeedbackActivity::class.java))
            })
        })

        // Voice Type selector removed — only male/JARVIS voice is used
        settings.setVoiceType("male")

        root.addView(sectionCard {
            addView(sectionTitle("Voice Speed"))
            val speedLabel = bodyText("${settings.getVoiceSpeed()}x")
            addView(speedLabel)
            addView(SeekBar(this@SettingsActivity).apply {
                max = 20
                progress = ((settings.getVoiceSpeed() - 0.3f) * 10).toInt().coerceIn(0, 20)
                progressTintList = android.content.res.ColorStateList.valueOf(cyan)
                thumbTintList = android.content.res.ColorStateList.valueOf(cyan)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                        val speed = 0.3f + value / 10f
                        settings.setVoiceSpeed(speed)
                        speedLabel.text = "${"%.1f".format(speed)}x"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) { tts.speak("Voice speed test.") }
                })
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Hunter Voice — on-device Hindi (default)"))
            addView(bodyText("Maya jaisi friendly Hindi awaaz — phone par offline chalti hai, internet ke bina turant bolti hai. Model files: Download/pocket-tts/ folder me chahiye (~200 MB)."))
            val hunterStatus = bodyText(if (settings.getHunterTtsEnabled()) "Hunter voice: ENABLED" else "Hunter voice: DISABLED")
            addView(hunterStatus)
            val pocket = com.jarvis.assistant.voice.PocketTtsEngine.shared(this@SettingsActivity)
            val hunterEngineStatus = bodyText(pocket.statusText())
            addView(hunterEngineStatus)
            val storageOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
            if (!storageOk) {
                addView(hudButton("GRANT STORAGE ACCESS (for Hunter/Vosk models)") {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
                    }
                })
            }
            addView(hudButton("RELOAD HUNTER MODEL") {
                pocket.retryInit()
                hunterEngineStatus.text = pocket.statusText()
                toast("Hunter engine reload try ho raha hai — status kuch seconds me update hoga.")
            })
            lateinit var hunterBtn: Button
            hunterBtn = hudButton(if (settings.getHunterTtsEnabled()) "DISABLE HUNTER VOICE" else "ENABLE HUNTER VOICE") {
                val now = !settings.getHunterTtsEnabled()
                settings.setHunterTtsEnabled(now)
                hunterStatus.text = if (now) "Hunter voice: ENABLED" else "Hunter voice: DISABLED"
                hunterBtn.text = if (now) "DISABLE HUNTER VOICE" else "ENABLE HUNTER VOICE"
                if (now) {
                    pocket.retryInit()
                    tts.speak("Namaste! Main Hunter voice me bol rahi hoon.")
                }
                toast(if (now) "Hunter voice on." else "Hunter voice off — cloud voice use hogi.")
            }
            addView(hunterBtn)
        })

        root.addView(sectionCard {
            addView(sectionTitle("Debug Logs (no ADB)"))
            addView(bodyText("Agar voice/response issue ho, ye log copy karke bhejo. Isme secrets store nahi hote."))
            addView(hudButton("SHOW DEBUG LOGS") {
                val logs = com.jarvis.assistant.util.JarvisLog.dump(80)
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Jarvis Debug Logs")
                    .setMessage(logs)
                    .setPositiveButton("CLOSE", null)
                    .setNeutralButton("CLEAR") { _, _ ->
                        com.jarvis.assistant.util.JarvisLog.clear()
                        toast("Logs cleared")
                    }
                    .show()
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Your Name"))
            val nameInput = hudEditText(settings.getUserName())
            addView(nameInput)
            addView(hudButton("SAVE NAME") {
                val name = nameInput.text.toString().trim()
                if (name.isNotBlank()) { settings.setUserName(name); toast("Saved.") }
            })
        })

        val focusGemini = intent?.getStringExtra("focus") == "gemini_key"
        var geminiInputRef: EditText? = null
        root.addView(sectionCard {
            addView(sectionTitle("Gemini — dimaag + awaaz (zaroori)"))
            addView(bodyText("Gemini hi Jarvis ka dimaag hai. Yahin key daalo — save hote hi main tumhare phone ko control karne aur baat karne ke liye ready. Key sirf tumhare device par save hoti hai."))

            addView(bodyText("Gemini API Key"))
            val geminiInput = hudEditText(settings.getGeminiApiKey()).apply { hint = "AIza... (aistudio.google.com se lo)" }
            geminiInputRef = geminiInput
            addView(geminiInput)
            addView(hudButton("SAVE GEMINI KEY & START") {
                val k = geminiInput.text.toString().trim()
                settings.setGeminiApiKey(k)
                if (k.isBlank()) {
                    toast("Key khaali hai — Gemini key daalo.")
                } else {
                    // Key milte hi assistant ko hamesha-sunne wale mode me daalo:
                    // wake word + background listen + follow-up conversation.
                    settings.setWakeWordEnabled(true)
                    settings.setBackgroundListen(true)
                    settings.setAutoFollowUpListen(true)
                    toast("Gemini connect ho gaya. Main ready hoon 💙")
                    try {
                        startForegroundService(
                            Intent(this@SettingsActivity, com.jarvis.assistant.service.AssistantForegroundService::class.java)
                                .setAction(com.jarvis.assistant.service.AssistantForegroundService.ACTION_ONBOARD_START)
                        )
                    } catch (_: Exception) {}
                    // Guide silent kholo: bolna/sunna service khud karegi, warna do TTS
                    // instances ek saath bolte hain aur awaaz overlap hoti hai.
                    startActivity(
                        Intent(this@SettingsActivity, com.jarvis.assistant.ui.SetupGuideActivity::class.java)
                            .putExtra("silent", true)
                    )
                }
            })
            if (focusGemini) {
                geminiInput.requestFocus()
            }

            addView(bodyText("Optional fallback (zaroori nahi): Groq / ElevenLabs"))


            addView(bodyText("Groq API Key"))
            val groqInput = hudEditText(settings.getGroqApiKey()).apply { hint = "gsk_..." }
            addView(groqInput)
            addView(hudButton("SAVE GROQ KEY") {
                settings.setGroqApiKey(groqInput.text.toString())
                toast("Groq key saved.")
            })

            addView(bodyText("ElevenLabs API Key"))
            val elevenInput = hudEditText(settings.getElevenLabsApiKey()).apply { hint = "sk_..." }
            addView(elevenInput)
            addView(hudButton("SAVE ELEVENLABS KEY") {
                settings.setElevenLabsApiKey(elevenInput.text.toString())
                toast("ElevenLabs key saved.")
            })

            addView(bodyText("ElevenLabs Voice ID (optional)"))
            val elevenVoiceInput = hudEditText(settings.getElevenLabsVoiceId())
                .apply { hint = "default: Talia (female)" }
            addView(elevenVoiceInput)
            addView(hudButton("SAVE VOICE ID") {
                settings.setElevenLabsVoiceId(elevenVoiceInput.text.toString())
                toast("ElevenLabs voice ID saved.")
            })

            addView(bodyText("Voice: female ya male?"))
            addView(hudButton("FEMALE VOICE (RECOMMENDED)") {
                settings.setVoiceType("female")
                // Clear any stale custom ID so the female library default is used.
                settings.setElevenLabsVoiceId("")
                elevenVoiceInput.setText("")
                toast("Female voice selected.")
            })
            addView(hudButton("MALE VOICE") {
                settings.setVoiceType("male")
                settings.setElevenLabsVoiceId("")
                elevenVoiceInput.setText("")
                toast("Male voice selected.")
            })

            addView(bodyText("Gemini TTS voice (jo bolti hai) — apne hisaab se chuno aur test karo"))
            val geminiVoiceChoices = listOf("", "Aoede", "Kore", "Leda", "Sulafat", "Achernar", "Zephyr", "Callirrhoe", "Puck")
            var geminiVoiceIndex = geminiVoiceChoices.indexOf(settings.getGeminiTtsVoice()).let { if (it < 0) 0 else it }
            fun geminiVoiceLabelText() = "Current: " +
                geminiVoiceChoices[geminiVoiceIndex].ifBlank { "auto (persona ke hisaab se)" }
            val geminiVoiceLabel = bodyText(geminiVoiceLabelText())
            addView(geminiVoiceLabel)
            addView(hudButton("NEXT GEMINI VOICE") {
                geminiVoiceIndex = (geminiVoiceIndex + 1) % geminiVoiceChoices.size
                settings.setGeminiTtsVoice(geminiVoiceChoices[geminiVoiceIndex])
                geminiVoiceLabel.text = geminiVoiceLabelText()
                toast("Gemini voice: " + geminiVoiceChoices[geminiVoiceIndex].ifBlank { "auto" })
            })
            addView(hudButton("TEST GEMINI VOICE") {
                val key = settings.getGeminiApiKey().ifBlank { com.jarvis.assistant.BuildConfig.GEMINI_API_KEY }
                if (key.isBlank()) {
                    toast("Pehle Gemini key save karo.")
                    return@hudButton
                }
                toast("Generating voice sample...")
                scope.launch {
                    val sample = com.jarvis.assistant.voice.GeminiTtsClient(this@SettingsActivity)
                    val ok = sample.speak("Haan bolo, main Jarvis hoon. Aaj mausam accha hai, kya karna hai?")
                    if (!ok) toast(sample.lastError ?: "Voice test failed.")
                }
            })

            addView(hudButton("TEST ELEVENLABS VOICE") {
                val el = com.jarvis.assistant.voice.ElevenLabsTtsClient(this@SettingsActivity)
                if (!el.isConfigured) {
                    toast("Pehle ElevenLabs key save karo.")
                    return@hudButton
                }
                toast("Generating voice sample...")
                scope.launch {
                    val ok = el.speak("Hi, I'm Jarvis. Yeh meri nayi voice hai — kaisi lagi?")
                    if (!ok) toast(el.lastError ?: "Voice test failed.")
                }
            })

            val cloudVoiceStatus = bodyText(
                if (settings.getPreferCloudVoice()) "ElevenLabs cloud voice: ENABLED" else "ElevenLabs cloud voice: DISABLED"
            )
            addView(cloudVoiceStatus)
            lateinit var cloudVoiceBtn: Button
            cloudVoiceBtn = hudButton(
                if (settings.getPreferCloudVoice()) "DISABLE ELEVENLABS VOICE" else "ENABLE ELEVENLABS VOICE"
            ) {
                val now = !settings.getPreferCloudVoice()
                settings.setPreferCloudVoice(now)
                cloudVoiceStatus.text = if (now) "ElevenLabs cloud voice: ENABLED" else "ElevenLabs cloud voice: DISABLED"
                cloudVoiceBtn.text = if (now) "DISABLE ELEVENLABS VOICE" else "ENABLE ELEVENLABS VOICE"
                toast(if (now) "ElevenLabs voice enabled." else "ElevenLabs voice disabled.")
            }
            addView(cloudVoiceBtn)

            addView(bodyText("Deepgram API Key (optional ASR)"))
            val deepgramInput = hudEditText(settings.getDeepgramApiKey()).apply { hint = "deepgram key" }
            addView(deepgramInput)
            addView(hudButton("SAVE DEEPGRAM KEY") {
                settings.setDeepgramApiKey(deepgramInput.text.toString())
                toast("Deepgram key saved.")
            })

            addView(bodyText("Deepgram STT: command listening ke liye Deepgram use karo (Hinglish me zyada accurate). Key zaroori. Error par Google STT fallback auto."))
            val deepgramSttStatus = bodyText(if (settings.getUseDeepgramStt()) "Deepgram STT: ENABLED" else "Deepgram STT: DISABLED")
            addView(deepgramSttStatus)
            lateinit var deepgramSttBtn: Button
            deepgramSttBtn = hudButton(if (settings.getUseDeepgramStt()) "DISABLE DEEPGRAM STT" else "ENABLE DEEPGRAM STT") {
                val now = !settings.getUseDeepgramStt()
                settings.setUseDeepgramStt(now)
                deepgramSttStatus.text = if (now) "Deepgram STT: ENABLED" else "Deepgram STT: DISABLED"
                deepgramSttBtn.text = if (now) "DISABLE DEEPGRAM STT" else "ENABLE DEEPGRAM STT"
                toast(if (now) "Deepgram STT enabled for command listening." else "Deepgram STT disabled.")
            }
            addView(deepgramSttBtn)

            addView(bodyText("On-device STT (Vosk): Maya-style offline kaan — internet ke bina sunta hai, private aur fast start. Model: Download/vosk-hi/ (~79 MB). On rehne par Vosk pehle chalega, error/khaali par Deepgram/Google fallback."))
            val voskStatus = bodyText(if (settings.getUseVoskStt()) "On-device STT (Vosk): ENABLED" else "On-device STT (Vosk): DISABLED")
            addView(voskStatus)
            lateinit var voskSttBtn: Button
            voskSttBtn = hudButton(if (settings.getUseVoskStt()) "DISABLE ON-DEVICE STT" else "ENABLE ON-DEVICE STT") {
                val now = !settings.getUseVoskStt()
                settings.setUseVoskStt(now)
                voskStatus.text = if (now) "On-device STT (Vosk): ENABLED" else "On-device STT (Vosk): DISABLED"
                voskSttBtn.text = if (now) "DISABLE ON-DEVICE STT" else "ENABLE ON-DEVICE STT"
                toast(if (now) "On-device STT (Vosk) enabled — offline listening." else "On-device STT disabled.")
            }
            addView(voskSttBtn)
            addView(bodyText("Announce notifications by voice:"))
            lateinit var announceBtn: Button
            announceBtn = hudButton(if (settings.getAnnounceNotifications()) "DISABLE announcement" else "ENABLE announcement") {
                val now = !settings.getAnnounceNotifications()
                settings.setAnnounceNotifications(now)
                announceBtn.text = if (now) "DISABLE announcement" else "ENABLE announcement"
                toast(if (now) "Notification announcements enabled." else "Notification announcements disabled.")
            }
            addView(announceBtn)
        })

        root.addView(sectionCard {
            addView(sectionTitle("Fun Features"))

            // Fun Suit / Armor
            addView(bodyText("Fun Suit - Wear virtual armor for fun"))
            val suitStatus = bodyText("Status: ${settings.getFunSuitEnabled()}")
            addView(suitStatus)
            addView(hudButton(if (settings.getFunSuitEnabled()) "DISABLE FUN SUIT" else "ENABLE FUN SUIT") {
                val now = !settings.getFunSuitEnabled()
                settings.setFunSuitEnabled(now)
                suitStatus.text = "Status: ${if (now) "ENABLED" else "DISABLED"}"
                toast(if (now) "Fun suit enabled!" else "Fun suit disabled!")
            })

            // Voice Diary
            addView(bodyText("Voice Diary - Voice notes automatically"))
            val diaryStatus = bodyText("Status: ${if (settings.getVoiceDiaryEnabled()) "ENABLED" else "DISABLED"}")
            addView(diaryStatus)
            addView(hudButton(if (settings.getVoiceDiaryEnabled()) "DISABLE VOICE DIARY" else "ENABLE VOICE DIARY") {
                val now = !settings.getVoiceDiaryEnabled()
                settings.setVoiceDiaryEnabled(now)
                diaryStatus.text = "Status: ${if (now) "ENABLED" else "DISABLED"}"
                toast(if (now) "Voice diary enabled!" else "Voice diary disabled!")
            })

            // Charging Ritual — uses the SAME key the service reads (getChargingRitual).
            addView(bodyText("Charging Ritual - Battery reminder when charging overnight"))
            val chargingStatus = bodyText("Status: ${if (settings.getChargingRitual()) "ENABLED" else "DISABLED"}")
            addView(chargingStatus)
            addView(hudButton(if (settings.getChargingRitual()) "DISABLE CHARGING RITUAL" else "ENABLE CHARGING RITUAL") {
                val now = !settings.getChargingRitual()
                settings.setChargingRitual(now)
                chargingStatus.text = "Status: ${if (now) "ENABLED" else "DISABLED"}"
                toast(if (now) "Charging ritual enabled!" else "Charging ritual disabled!")
            })

            // Hindi Podcast Briefing
            addView(bodyText("Hindi Podcast Briefing - Morning podcast summary"))
            val podcastStatus = bodyText("Status: ${if (settings.getHindiPodcastEnabled()) "ENABLED" else "DISABLED"}")
            addView(podcastStatus)
            addView(hudButton(if (settings.getHindiPodcastEnabled()) "DISABLE HINDI PODCAST" else "ENABLE HINDI PODCAST") {
                val now = !settings.getHindiPodcastEnabled()
                settings.setHindiPodcastEnabled(now)
                podcastStatus.text = "Status: ${if (now) "ENABLED" else "DISABLED"}"
                toast(if (now) "Hindi podcast enabled!" else "Hindi podcast disabled!")
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("App Time Limits"))
            addView(bodyText("Set daily time limits for apps to prevent overuse"))
            addView(hudButton("MANAGE APP LIMITS") {
                // TODO: Open app limit management activity
                toast("App limits will be configured through voice commands like 'Instagram ke limit 30 minute lagao'")
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Location Reminders"))
            addView(bodyText("Save places and get reminders when you reach them"))
            addView(hudButton("MANAGE LOCATION REMINDERS") {
                toast("Location reminders managed through voice: 'ghar ki location save karna hai' ya 'home pahunch ke yaad dila do'")
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Live Translate"))
            addView(bodyText("Translate your speech in real-time to other languages"))
            addView(hudButton("MANAGE TRANSLATE") {
                toast("Live translate: bolo 'translate to English' ya 'hindi me bolo' jab bhi need ho")
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Wake / Mic Behavior"))
            addView(bodyText("Default OFF to prevent repeated beeps. Turn ON only if you want always-listening wake word mode (uses battery and may beep on some phones)."))

            val wakeStatus = bodyText(
                "Wake word: ${if (settings.getWakeWordEnabled()) "ENABLED" else "DISABLED"} | Background: ${if (settings.getBackgroundListen()) "ENABLED" else "DISABLED"}"
            )
            addView(wakeStatus)

            val bgStatus = bodyText(if (settings.getBackgroundListen()) "Background listen: ENABLED" else "Background listen: DISABLED")
            lateinit var wakeBtn: Button
            lateinit var bgBtn: Button
            wakeBtn = hudButton(if (settings.getWakeWordEnabled()) "DISABLE WAKE WORD" else "ENABLE WAKE WORD") {
                val now = !settings.getWakeWordEnabled()
                settings.setWakeWordEnabled(now)
                settings.setBackgroundListen(now) // wake needs background listen; keep in sync
                wakeStatus.text = "Wake word: ${if (settings.getWakeWordEnabled()) "ENABLED" else "DISABLED"} | Background: ${if (settings.getBackgroundListen()) "ENABLED" else "DISABLED"}"
                bgStatus.text = if (settings.getBackgroundListen()) "Background listen: ENABLED" else "Background listen: DISABLED"
                wakeBtn.text = if (settings.getWakeWordEnabled()) "DISABLE WAKE WORD" else "ENABLE WAKE WORD"
                bgBtn.text = if (settings.getBackgroundListen()) "DISABLE BACKGROUND LISTEN" else "ENABLE BACKGROUND LISTEN"
                toast(if (now) "Wake word+background listen enabled. Force-close and reopen app to arm wake." else "Wake word disabled. Manual mic button will still work; beep loop should stop after restart.")
            }
            addView(wakeBtn)

            addView(bgStatus)
            bgBtn = hudButton(if (settings.getBackgroundListen()) "DISABLE BACKGROUND LISTEN" else "ENABLE BACKGROUND LISTEN") {
                val now = !settings.getBackgroundListen()
                settings.setBackgroundListen(now)
                settings.setWakeWordEnabled(now) // keep in sync
                bgStatus.text = if (settings.getBackgroundListen()) "Background listen: ENABLED" else "Background listen: DISABLED"
                wakeStatus.text = "Wake word: ${if (settings.getWakeWordEnabled()) "ENABLED" else "DISABLED"} | Background: ${if (settings.getBackgroundListen()) "ENABLED" else "DISABLED"}"
                wakeBtn.text = if (settings.getWakeWordEnabled()) "DISABLE WAKE WORD" else "ENABLE WAKE WORD"
                bgBtn.text = if (settings.getBackgroundListen()) "DISABLE BACKGROUND LISTEN" else "ENABLE BACKGROUND LISTEN"
                toast(if (now) "Wake word+background listen enabled. Force-close and reopen app to arm wake." else "Wake listening disabled. Manual mic button still works.")
            }
            addView(bgBtn)

            val followUpStatus = bodyText(if (settings.getAutoFollowUpListen()) "Auto follow-up listen: ENABLED" else "Auto follow-up listen: DISABLED")
            addView(followUpStatus)
            lateinit var followUpBtn: Button
            followUpBtn = hudButton(if (settings.getAutoFollowUpListen()) "DISABLE AUTO FOLLOW-UP" else "ENABLE AUTO FOLLOW-UP") {
                val now = !settings.getAutoFollowUpListen()
                settings.setAutoFollowUpListen(now)
                followUpStatus.text = if (now) "Auto follow-up listen: ENABLED" else "Auto follow-up listen: DISABLED"
                followUpBtn.text = if (now) "DISABLE AUTO FOLLOW-UP" else "ENABLE AUTO FOLLOW-UP"
                toast(if (now) "Auto follow-up enabled (may cause beeps on some phones)." else "Auto follow-up disabled.")
            }
            addView(followUpBtn)

            addView(bodyText("Barge-in: Jarvis bolte time beech me bolo to reply ruk jayega aur mic khul jayega (Maya style)."))
            val bargeInStatus = bodyText(if (settings.getBargeIn()) "Barge-in: ENABLED" else "Barge-in: DISABLED")
            addView(bargeInStatus)
            lateinit var bargeInBtn: Button
            bargeInBtn = hudButton(if (settings.getBargeIn()) "DISABLE BARGE-IN" else "ENABLE BARGE-IN") {
                val now = !settings.getBargeIn()
                settings.setBargeIn(now)
                bargeInStatus.text = if (now) "Barge-in: ENABLED" else "Barge-in: DISABLED"
                bargeInBtn.text = if (now) "DISABLE BARGE-IN" else "ENABLE BARGE-IN"
                toast(if (now) "Barge-in enabled. Restart app to apply." else "Barge-in disabled.")
            }
            addView(bargeInBtn)
        })

        root.addView(sectionCard {
            addView(sectionTitle("Remembered Note"))
            noteText = bodyText(memory.recall("last_note") ?: "(nothing remembered yet)")
            addView(noteText)
            addView(hudButton("CLEAR NOTE") {
                memory.forget("last_note")
                noteText.text = "(nothing remembered yet)"
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Voice Authentication", R.drawable.ic_mic))
            addView(bodyText(
                "Approximate on-device voice matching — not a bank-grade biometric, but good " +
                "enough to reject an obviously different voice. Checked once per app session, " +
                "not on every command."
            ))
            voiceAuthStatus = bodyText(voiceAuthStatusText())
            addView(voiceAuthStatus)

            addView(hudButton("ENROLL MY VOICE", filled = true, iconRes = R.drawable.ic_mic) {
                if (ContextCompat.checkSelfPermission(this@SettingsActivity, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    runEnrollment()
                } else {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            })

            lateinit var voiceAuthToggle: Button
            voiceAuthToggle = hudButton(
                if (voiceAuth.isEnabled()) "DISABLE VOICE LOCK" else "ENABLE VOICE LOCK"
            ) {
                if (!voiceAuth.isEnrolled()) {
                    toast("Enroll your voice first.")
                } else {
                    val nowEnabled = !voiceAuth.isEnabled()
                    voiceAuth.setEnabled(nowEnabled)
                    voiceAuthStatus.text = voiceAuthStatusText()
                }
            }
            addView(voiceAuthToggle)

            addView(hudButton("RESET VOICE ENROLLMENT") {
                voiceAuth.resetEnrollment()
                voiceAuthStatus.text = voiceAuthStatusText()
                voiceAuthToggle.text = "ENABLE VOICE LOCK"
                toast("Voice enrollment cleared.")
            })
        })

        root.addView(sectionCard {
            
            addView(sectionTitle("Jarvis App Lock", R.drawable.ic_lock))
            addView(bodyText(
                "PIN protects apps you lock by voice (\"lock WhatsApp\"). " +
                "Stored as a hash only — not your phone lock screen PIN."
            ))
            val pinStatus = bodyText(
                if (AppLockManager(this@SettingsActivity).hasPin()) "PIN is set."
                else "No PIN set yet — lock commands need a PIN first."
            )
            addView(pinStatus)
            addView(hudButton("SET PASSWORD") {
                showGlassInputDialog(
                    title = "Jarvis App Password",
                    message = "Min 4 characters. Stored as hash only.",
                    hint = "Password",
                    password = true,
                    positive = "Save"
                ) { s ->
                    if (s.length >= 4) {
                        AppLockManager(this@SettingsActivity).setCredential(
                            AppLockManager.LockType.PASSWORD, s
                        )
                        toast("Password saved.")
                    } else toast("Min 4 characters.")
                }
            })
            addView(hudButton("SET PATTERN PATH") {
                showGlassInputDialog(
                    title = "Pattern (dots 0-8)",
                    message = "3x3 grid: 0 1 2 / 3 4 5 / 6 7 8. Example: 0-3-6-7-8",
                    hint = "0-1-2-5-8",
                    password = true,
                    positive = "Save"
                ) { s ->
                    val v = s.trim()
                    if (v.length >= 5 && v.contains("-")) {
                        AppLockManager(this@SettingsActivity).setCredential(
                            AppLockManager.LockType.PATTERN, v
                        )
                        toast("Pattern saved.")
                    } else toast("Use form like 0-1-2-5-8")
                }
            })
            addView(hudButton("SET / CHANGE APP PIN") {
                showJarvisPinDialog(pinStatus)
            })
            addView(hudButton("CLEAR APP PIN") {
                val prefs = getSharedPreferences("jarvis_app_lock", MODE_PRIVATE)
                prefs.edit().remove("pin_hash").apply()
                pinStatus.text = "No PIN set yet — lock commands need a PIN first."
                toast("App PIN cleared.")
            })

            addView(sectionTitle("Lock Screen", R.drawable.ic_lock))
            addView(bodyText(
                "Android no longer allows regular apps to set or change your device's lock " +
                "screen PIN/pattern directly (a security restriction since Android 8) — only " +
                "this shortcut into system settings is possible. For an in-app lock instead, " +
                "use \"lock [app name]\" by voice, which is Jarvis's own PIN-gated app lock."
            ))
            addView(hudButton("OPEN LOCK SCREEN SETTINGS") {
                try {
                    startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                } catch (e: Exception) {
                    toast("Couldn't open security settings on this device.")
                }
            })
        })

        root.addView(sectionCard {
            addView(sectionTitle("Open Source Credits"))
            addView(bodyText("Jarvis jis open-source software par chalta hai — Hunter/PocketTTS, WebRTC AEC3, SentencePiece, Vosk, Nunito aur baaki ke credits, licenses aur source links."))
            addView(hudButton("OPEN SOURCE CREDITS", iconRes = R.drawable.ic_feedback) {
                startActivity(Intent(this@SettingsActivity, com.jarvis.assistant.ui.CreditsActivity::class.java))
            })
        })

        root.addView(hudButton("CLOSE", iconRes = R.drawable.ic_back) { finish() }.apply {
            val lp = layoutParams as LinearLayout.LayoutParams
            lp.topMargin = 48
            layoutParams = lp
        })

        return ScrollView(this).apply {
            addView(root)
        }
    }

    private fun voiceAuthStatusText(): String = when {
        !voiceAuth.isEnrolled() -> "Not enrolled yet."
        voiceAuth.isEnabled() -> "Enrolled — voice lock is ON."
        else -> "Enrolled — voice lock is OFF."
    }

    private fun runEnrollment() {
        toast("Enrolling — say a short phrase 3 times when prompted.")
        scope.launch {
            val samples = mutableListOf<ShortArray>()
            repeat(3) { i ->
                toast("Sample ${i + 1} of 3 — speak now…")
                val sample = withContext(Dispatchers.IO) { voiceAuth.captureSample(1800) }
                if (sample != null) samples.add(sample)
            }
            if (samples.size < 2) {
                toast("Didn't capture enough audio — try again somewhere quieter.")
                return@launch
            }
            voiceAuth.enrollFromSamples(samples)
            voiceAuth.setEnabled(true)
            voiceAuthStatus.text = voiceAuthStatusText()
            toast("Voice enrolled and voice lock enabled.")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    private fun showJarvisPinDialog(pinStatus: TextView) {
        showGlassInputDialog(
            title = "Jarvis App PIN",
            message = "Min 4 digits. Hash only — not phone lock PIN.",
            hint = "••••",
            password = false,
            positive = "SAVE"
        ) { pin ->
            if (pin.length < 4) toast("PIN must be at least 4 digits.")
            else {
                AppLockManager(this).setPin(pin)
                pinStatus.text = "PIN is set."
                toast("App PIN saved.")
            }
        }
    }



    private fun showGlassInputDialog(
        title: String,
        message: String? = null,
        hint: String,
        password: Boolean,
        positive: String = "Save",
        onSave: (String) -> Unit
    ) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xE0050E16.toInt())
                setStroke(2, 0x9900D9FF.toInt())
            }
        }
        if (!message.isNullOrBlank()) {
            root.addView(TextView(this).apply {
                text = message
                setTextColor(0xFF5A8A99.toInt())
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, 0, pad / 2)
            })
        }
        val input = EditText(this).apply {
            this.hint = hint
            setHintTextColor(0xFF5A8A99.toInt())
            setTextColor(0xFFE8FBFF.toInt())
            textSize = 16f
            typeface = Typeface.MONOSPACE
            inputType = if (password)
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            else
                android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            background = GradientDrawable().apply {
                cornerRadius = 20f
                setColor(0x660A1825.toInt())
                setStroke(2, 0x6600D9FF.toInt())
            }
            setPadding(pad, pad * 2 / 3, pad, pad * 2 / 3)
        }
        root.addView(input)

        val dlg = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(root)
            .setPositiveButton(positive) { _, _ -> onSave(input.text?.toString().orEmpty()) }
            .setNegativeButton("Cancel", null)
            .create()

        dlg.setOnShowListener {
            dlg.window?.setBackgroundDrawable(GradientDrawable().apply {
                cornerRadius = 32f
                setColor(0xF003080E.toInt())
                setStroke(2, 0xAA00D9FF.toInt())
            })
            dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(0xFF00D9FF.toInt())
            dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(0xFF5A8A99.toInt())
            dlg.findViewById<TextView>(android.R.id.title)?.apply {
                setTextColor(0xFF00D9FF.toInt())
                typeface = Typeface.MONOSPACE
            }
        }
        dlg.show()
    }

}
