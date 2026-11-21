package com.jarvis.assistant.hub

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.jarvis.assistant.util.TaskListManager

/** Small UI for the existing private on-device Daily Life Manager task store. */
class DailyLifeManagerActivity : AppCompatActivity() {
    private lateinit var tasks: TaskListManager
    private lateinit var list: LinearLayout
    private lateinit var input: EditText
    private val cyan = Color.rgb(0, 217, 255)
    private val muted = Color.rgb(150, 180, 195)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tasks = TaskListManager(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            setBackgroundColor(Color.rgb(3, 8, 14))
        }
        root.addView(TextView(this).apply {
            text = "DAILY LIFE MANAGER"
            setTextColor(cyan)
            textSize = 22f
            typeface = Typeface.MONOSPACE
        })
        root.addView(TextView(this).apply {
            text = "Tasks are saved privately on this phone."
            setTextColor(muted)
            textSize = 12f
            setPadding(0, 6, 0, 18)
        })
        input = EditText(this).apply {
            hint = "Add a task…"
            setTextColor(Color.WHITE)
            setHintTextColor(muted)
            setSingleLine(true)
            setPadding(18, 12, 18, 12)
            setBackgroundColor(Color.rgb(10, 24, 37))
        }
        root.addView(input)
        root.addView(Button(this).apply {
            text = "ADD TASK"
            setOnClickListener {
                val title = input.text?.toString().orEmpty().trim()
                if (title.isBlank()) {
                    Toast.makeText(this@DailyLifeManagerActivity, "Enter a task first.", Toast.LENGTH_SHORT).show()
                } else {
                    val added = tasks.add(title)
                    input.setText("")
                    Toast.makeText(this@DailyLifeManagerActivity,
                        if (added == null) "Task could not be saved." else "Task saved.",
                        Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::tasks.isInitialized && ::list.isInitialized) refresh()
    }

    private fun refresh() {
        list.removeAllViews()
        val pending = tasks.pending()
        list.addView(section("OPEN TASKS — ${pending.size}"))
        if (pending.isEmpty()) list.addView(note("No open tasks. Add one above."))
        pending.forEach { task ->
            list.addView(taskRow("○  ${task.title}", "Priority: ${task.priority}  •  Tap to mark complete") {
                val result = tasks.complete(task.title)
                if (result.task != null) {
                    Toast.makeText(this, "Task completed.", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this, "Could not identify that task.", Toast.LENGTH_SHORT).show()
                }
            })
        }
        val completed = tasks.completed()
        list.addView(section("COMPLETED — ${completed.size}"))
        completed.takeLast(10).reversed().forEach { task ->
            list.addView(note("✓  ${task.title}"))
        }
        if (completed.isNotEmpty()) {
            list.addView(Button(this).apply {
                text = "CLEAR COMPLETED TASKS"
                setOnClickListener {
                    val count = tasks.clearCompleted()
                    Toast.makeText(this@DailyLifeManagerActivity, "$count completed task(s) cleared.", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            })
        }
    }

    private fun section(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(cyan)
        textSize = 13f
        typeface = Typeface.MONOSPACE
        setPadding(0, 22, 0, 10)
    }

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(muted)
        textSize = 13f
        setPadding(12, 12, 12, 12)
    }

    private fun taskRow(title: String, detail: String, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 14, 16, 14)
            setBackgroundColor(Color.rgb(10, 24, 37))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
            layoutParams = lp
            addView(TextView(this@DailyLifeManagerActivity).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            addView(TextView(this@DailyLifeManagerActivity).apply {
                text = detail
                setTextColor(muted)
                textSize = 11f
                setPadding(0, 4, 0, 0)
            })
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
}
