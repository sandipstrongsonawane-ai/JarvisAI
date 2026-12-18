package com.jarvis.assistant.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.jarvis.assistant.R

/**
 * In-app open-source credits with source links and bundled license texts.
 * Shown in Nunito (OFL-1.1) — the same rounded UI face Maya exposes.
 */
class CreditsActivity : AppCompatActivity() {

    private val cyan = Color.parseColor("#00D9FF")
    private val hudText = Color.parseColor("#B8ECFF")
    private val hudTextDim = Color.parseColor("#5A8A99")

    private var nunitoRegular: Typeface = Typeface.SANS_SERIF
    private var nunitoBold: Typeface = Typeface.DEFAULT_BOLD

    private data class Credit(
        val name: String,
        val license: String,
        val about: String,
        val sourceUrl: String,
        val licenseFile: String? = null
    )

    private val activeCredits = listOf(
        Credit(
            "Pocket TTS Hindi — Saryps Labs",
            "CC BY 4.0",
            "Hunter voice ka on-device Hindi model. Attribution: Pocket TTS Hindi by Saryps Labs, based on Kyutai Pocket TTS.",
            "https://huggingface.co/saryps-labs/pocket-tts-hindi",
            "cc-by-4.0.txt"
        ),
        Credit(
            "Kyutai Pocket TTS",
            "MIT",
            "Base Pocket TTS model architecture, code aur Mimi codec weights.",
            "https://github.com/kyutai-labs/pocket-tts",
            "kyutai-pocket-tts-code-mit.txt"
        ),
        Credit(
            "PocketTTS.cpp — VolgaGerm",
            "MIT",
            "Native runtime libpockettts_jni.so jisse Hunter voice phone par offline chalti hai.",
            "https://github.com/VolgaGerm/PocketTTS.cpp",
            "pockettts-cpp-mit.txt"
        ),
        Credit(
            "SentencePiece — Google",
            "Apache 2.0",
            "PocketTTS tokenizer (tokenizer.model) — text ko speech tokens me badalta hai.",
            "https://github.com/google/sentencepiece",
            "sentencepiece-apache-2.0.txt"
        ),
        Credit(
            "ONNX Runtime 1.20 — Microsoft",
            "MIT",
            "On-device inference engine for Hunter TTS ONNX models.",
            "https://github.com/microsoft/onnxruntime",
            "onnxruntime-mit.txt"
        ),
        Credit(
            "Vosk — Alpha Cephei",
            "Apache 2.0",
            "Offline Hindi/Hinglish speech-to-text (optional, Download/vosk-hi/ model).",
            "https://github.com/alphacephei/vosk-api",
            "vosk-apache-2.0.txt"
        ),
        Credit(
            "WebRTC AEC3 — Google / WebRTC project",
            "BSD 3-Clause",
            "Software echo cancellation (libmaya_aec3.so) jo barge-in me Jarvis ki apni awaaz ko filter karta hai.",
            "https://webrtc.googlesource.com/src",
            "webrtc-bsd-3.txt"
        ),
        Credit(
            "Maya AI — Maya AI Development Team",
            "MIT",
            "Hunter/PocketTTS engine integration, AEC3 JNI wrapper aur barge-in design ka reference.",
            "https://github.com/piashmsubd/Maya-ai-automation-android",
            "maya-mit.txt"
        ),
        Credit(
            "Nunito — The Nunito Project Authors",
            "SIL Open Font License 1.1",
            "Is credits screen ka rounded UI font.",
            "https://github.com/googlefonts/nunito",
            "nunito-ofl.txt"
        ),
        Credit(
            "Microsoft Fluent UI Emoji",
            "MIT",
            "App UI ke emoji assets.",
            "https://github.com/microsoft/fluentui-emoji",
            "fluentui-emoji-mit.txt"
        ),
        Credit(
            "JetBrains Mono",
            "SIL Open Font License 1.1",
            "UI monospace font.",
            "https://github.com/JetBrains/JetBrainsMono",
            "jetbrains-mono-ofl.txt"
        ),
        Credit(
            "Rajdhani",
            "SIL Open Font License 1.1",
            "UI display font.",
            "https://github.com/itfoundry/rajdhani",
            "rajdhani-ofl.txt"
        )
    )

    private val referencedCredits = listOf(
        Credit(
            "Indus-Labs indus-pocket-tts",
            "CC BY 4.0",
            "Hindi/Hinglish 6-layer PocketTTS fine-tune. Abhi APK me bundled nahi — native runtime ke liye ONNX export chahiye.",
            "https://huggingface.co/Indus-Labs/indus-pocket-tts",
            "indus-pocket-tts-licence.txt"
        ),
        Credit(
            "DTLN-aec — Nils L. Westhausen",
            "MIT",
            "Dual-signal AEC TensorFlow Lite models. Evaluate kiya gaya, APK size aur runtime test bina abhi bundled nahi.",
            "https://github.com/breizhn/DTLN",
            "dtln-aec-mit.txt"
        ),
        Credit(
            "YAMNet — Google / TensorFlow",
            "Apache 2.0",
            "Audio event (jaise hasi) detection model. Evaluate kiya gaya, abhi bundled nahi.",
            "https://github.com/tensorflow/models/tree/master/research/audioset/yamnet",
            "yamnet-apache-2.0.txt"
        ),
        Credit(
            "pywebrtc-audio — Strands Labs",
            "Apache 2.0",
            "Python bindings for WebRTC APM (AEC3/NS/AGC/VAD). Reference only; Android par native WebRTC AEC3 use hota hai.",
            "https://github.com/strands-labs/pywebrtc-audio",
            "pywebrtc-apache-2.0.txt"
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nunitoRegular = ResourcesCompat.getFont(this, R.font.nunito) ?: Typeface.SANS_SERIF
        nunitoBold = Typeface.create(nunitoRegular, Typeface.BOLD)
        setContentView(FrameLayout(this).apply {
            setBackgroundResource(R.drawable.glass_screen_bg)
            addView(CornerFrameView(this@CreditsActivity))
            addView(buildUi())
        })
    }

    private fun buildUi(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 56, 40, 80)
        }

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@CreditsActivity).apply {
                layoutParams = LinearLayout.LayoutParams(8, 48)
                background = ContextCompat.getDrawable(this@CreditsActivity, R.drawable.hud_accent_bar)
            })
            addView(TextView(this@CreditsActivity).apply {
                text = "  J.A.R.V.I.S — OPEN SOURCE CREDITS"
                setTextColor(Color.WHITE)
                textSize = 19f
                typeface = nunitoBold
            })
        })

        root.addView(TextView(this).apply {
            text = "Jarvis in open-source projects ke kandhe par chalta hai. Source link tap karke browser me kholo; 'License text' se full license padho."
            setTextColor(hudText)
            textSize = 13f
            typeface = nunitoRegular
            setPadding(0, 24, 0, 8)
        })

        root.addView(sectionHeading("Used in Jarvis"))
        activeCredits.forEach { root.addView(creditCard(it)) }

        root.addView(sectionHeading("Reviewed / referenced (not bundled)"))
        referencedCredits.forEach { root.addView(creditCard(it)) }

        root.addView(Button(this).apply {
            text = "CLOSE"
            isAllCaps = false
            setTextColor(cyan)
            textSize = 14f
            typeface = nunitoBold
            setBackgroundResource(R.drawable.glass_button_bg)
            setPadding(24, 20, 24, 20)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 40
            layoutParams = lp
            setOnClickListener { finish() }
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun sectionHeading(text: String) = TextView(this).apply {
        this.text = text.uppercase()
        setTextColor(cyan)
        textSize = 13f
        typeface = nunitoBold
        letterSpacing = 0.08f
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = 28
        lp.bottomMargin = 12
        layoutParams = lp
    }

    private fun creditCard(c: Credit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(28, 24, 28, 24)
        background = GradientDrawable().apply {
            cornerRadius = 22f
            setColor(Color.parseColor("#CC07121A"))
            setStroke(2, Color.parseColor("#3300D9FF"))
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = 14
        layoutParams = lp

        addView(TextView(this@CreditsActivity).apply {
            text = c.name
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = nunitoBold
        })
        addView(TextView(this@CreditsActivity).apply {
            text = c.license
            setTextColor(cyan)
            textSize = 11f
            typeface = nunitoBold
            setPadding(0, 4, 0, 6)
        })
        addView(TextView(this@CreditsActivity).apply {
            text = c.about
            setTextColor(hudText)
            textSize = 12f
            typeface = nunitoRegular
            setLineSpacing(2f, 1f)
        })

        addView(LinearLayout(this@CreditsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 12, 0, 0)
            addView(TextView(this@CreditsActivity).apply {
                text = "SOURCE ↗"
                setTextColor(cyan)
                textSize = 12f
                typeface = nunitoBold
                setPadding(0, 8, 24, 8)
                setOnClickListener { openUrl(c.sourceUrl) }
            })
            val licenseFile = c.licenseFile
            if (licenseFile != null) {
                addView(TextView(this@CreditsActivity).apply {
                    text = "LICENSE TEXT"
                    setTextColor(hudTextDim)
                    textSize = 12f
                    typeface = nunitoBold
                    setPadding(0, 8, 0, 8)
                    setOnClickListener { showLicense(licenseFile) }
                })
            }
        })
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            // No browser installed — links are listed in docs/HUNTER-TTS-NOTICE.md too.
        }
    }

    private fun showLicense(assetName: String) {
        val text = try {
            assets.open("licenses/$assetName").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            "License text not available in this build."
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(Color.parseColor("#D6F4FF"))
            typeface = nunitoRegular
            setPadding(48, 32, 48, 32)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle(assetName)
            .setView(scroll)
            .setPositiveButton("CLOSE", null)
            .show()
    }
}
