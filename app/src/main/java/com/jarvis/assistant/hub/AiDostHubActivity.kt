package com.jarvis.assistant.hub

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.jarvis.assistant.chat.ChatActivity
import com.jarvis.assistant.memory.JarvisMemory
import com.jarvis.assistant.util.PersistentMemory

/**
 * Visible launch point for Jarvis' existing on-device companion capabilities.
 * Learning and planning actions are sent through the same local chat/service path.
 */
class AiDostHubActivity : AppCompatActivity() {
    private val cyan = Color.rgb(0, 217, 255)
    private val muted = Color.rgb(150, 180, 195)
    private val panel = Color.rgb(10, 24, 37)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 36, 28, 32)
            setBackgroundColor(Color.rgb(3, 8, 14))
        }
        root.addView(TextView(this).apply {
            text = "AI DOST HUB"
            setTextColor(cyan)
            textSize = 24f
            typeface = Typeface.MONOSPACE
        })
        root.addView(TextView(this).apply {
            text = "Your local Jarvis companion — choose a workspace."
            setTextColor(muted)
            textSize = 13f
            setPadding(0, 8, 0, 22)
        })

        root.addView(action("DOST MODE", "Open a private conversation with local Jarvis.") {
            openChat("Dost mode: Talk with me naturally in the user's preferred language. Keep replies concise and friendly.")
        })
        root.addView(action("LEARNING PARTNER", "Start a lesson, take a quiz, or check learning progress.") {
            openChat("Learning Partner: Ask me what topic I want to learn, then teach it in short steps. Use the existing learning session and progress features.")
        })
        root.addView(action("DAILY LIFE MANAGER", "Plan the day, organize tasks, and prepare reminders.") {
            openChat("Daily Life Manager: Help me plan today. Ask what tasks I have, prioritize them, and suggest reminder times. Do not claim a reminder was created unless Android confirms it.")
        })
        root.addView(action("PERSONAL MEMORY", "Review and manage notes stored privately on this phone.") {
            showMemory()
        })
        root.addView(action("SEE & UNDERSTAND", "Open Jarvis vision and camera tools.") {
            startActivity(Intent(this, com.jarvis.assistant.vision.VisionActivity::class.java))
        })
        root.addView(action("SETTINGS", "Configure Jarvis preferences and device features.") {
            startActivity(Intent(this, com.jarvis.assistant.settings.SettingsActivity::class.java))
        })
        root.addView(TextView(this).apply {
            text = "Privacy: conversations and saved memory remain on this device when using local Ollama. Vision capability depends on the installed model and enabled device tools."
            setTextColor(muted)
            textSize = 11f
            setPadding(4, 18, 4, 0)
        })

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun action(title: String, detail: String, click: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 18, 22, 18)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(panel)
                cornerRadius = 22f
                setStroke(1, Color.rgb(0, 90, 115))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
            layoutParams = lp
            addView(TextView(this@AiDostHubActivity).apply {
                text = title
                setTextColor(cyan)
                textSize = 15f
                typeface = Typeface.MONOSPACE
            })
            addView(TextView(this@AiDostHubActivity).apply {
                text = detail
                setTextColor(muted)
                textSize = 12f
                setPadding(0, 6, 0, 0)
            })
            isClickable = true
            isFocusable = true
            setOnClickListener { click() }
        }

    private fun openChat(prompt: String) {
        startActivity(Intent(this, ChatActivity::class.java).putExtra(ChatActivity.EXTRA_INITIAL_PROMPT, prompt))
    }

    private fun showMemory() {
        val memory = PersistentMemory(this)
        val facts = memory.getFacts(40)
        val named = memory.getAll()
        val secondMemory = JarvisMemory(this).listNotes(40)
        val lines = buildString {
            append("PERSONAL MEMORY (ON THIS DEVICE)\n\n")
            if (facts.isEmpty() && named.isEmpty() && secondMemory.isEmpty()) {
                append("No saved facts yet. In Dost Mode, say: “Remember that …”")
            } else {
                if (facts.isNotEmpty()) {
                    append("Remembered facts\n")
                    facts.forEach { append("• ").append(it).append('\n') }
                }
                if (named.isNotEmpty()) {
                    append("\nSaved items\n")
                    named.toSortedMap().forEach { (key, value) ->
                        append("• ").append(key).append(": ").append(value).append('\n')
                    }
                }
                if (secondMemory.isNotEmpty()) {
                    append("\nPersonal notes\n")
                    secondMemory.forEach { append("• ").append(it).append('\n') }
                }
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Personal Memory")
            .setMessage(lines)
            .setPositiveButton("Open Dost Chat") { _, _ -> openChat("Show my saved memories and help me manage them.") }
            .setNegativeButton("Close", null)
            .show()
    }
}
