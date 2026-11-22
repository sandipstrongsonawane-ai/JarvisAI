package com.jarvis.assistant.accessibility

import android.content.Intent
import com.jarvis.assistant.security.AppLockManager
import com.jarvis.assistant.security.LockScreenActivity

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log

class JarvisAccessibilityService : AccessibilityService() {

    private val appLockManager by lazy { AppLockManager(this) }


    private val handler = Handler(Looper.getMainLooper())

    private val sendButtonHints = listOf(
        "send", "भेजें", "com.whatsapp:id/send", "org.telegram.messenger:id/chat_send_button"
    )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return

        // Jarvis app-lock: PIN gate over locked packages
        try {
            if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                val pkg = ev.packageName?.toString()
                if (!pkg.isNullOrBlank()
                    && pkg != packageName
                    && appLockManager.isLocked(pkg)
                    && !appLockManager.isSessionUnlocked(pkg)
                ) {
                    val i = Intent(this, LockScreenActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(LockScreenActivity.EXTRA_PACKAGE, pkg)
                    }
                    startActivity(i)
                }
            }
        } catch (_: Exception) {}
    }

    override fun onInterrupt() {}


    /** Open the system Recents / Overview screen. */
    fun openRecents(): Boolean {
        return try {
            performGlobalAction(GLOBAL_ACTION_RECENTS)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Open Recents, then try to tap a "Clear all" style control (OEM-dependent labels).
     * Returns a short status string for TTS.
     */
    fun clearRecentsApps(): String {
        if (!openRecents()) {
            return "Couldn't open recent apps. Enable Accessibility for Jarvis, sir."
        }
        // Wait briefly for overview UI, then search for clear control
        handler.postDelayed({
            tryClickClearAll()
        }, 700L)
        return "Recent apps screen open — Clear all try kar raha hoon, sir."
    }

    private fun tryClickClearAll() {
        val root = rootInActiveWindow ?: return
        val labels = listOf(
            "Clear all", "Clear", "Close all", "CLEAR ALL", "CLEAR",
            "Remove all", "End all", "Clear everything",
            "सभी साफ़ करें", "सभी हटाएं", " sab saaf", "Clear all apps"
        )
        for (label in labels) {
            try {
                val nodes = root.findAccessibilityNodeInfosByText(label) ?: continue
                for (n in nodes) {
                    var cur: AccessibilityNodeInfo? = n
                    var depth = 0
                    while (cur != null && depth < 6) {
                        if (cur.isClickable) {
                            cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            return
                        }
                        cur = cur.parent
                        depth++
                    }
                }
            } catch (_: Exception) {}
        }
        // Content-description search
        tryClickByDesc(root, 0)
    }

    private fun tryClickByDesc(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > 18) return
        val d = (node.contentDescription?.toString() ?: "").lowercase()
        val t = (node.text?.toString() ?: "").lowercase()
        val hit = listOf("clear all", "close all", "remove all", "clear").any {
            d.contains(it) || t.contains(it)
        }
        if (hit && node.isClickable) {
            try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) {}
            return
        }
        for (i in 0 until node.childCount) {
            try {
                node.getChild(i)?.let { tryClickByDesc(it, depth + 1) }
            } catch (_: Exception) {}
        }
    }

    fun getScreenText(): String {
        val root = rootInActiveWindow ?: return "No screen content available."
        val seen = LinkedHashSet<String>()
        collectText(root, seen, 0)
        if (seen.isEmpty()) return "Screen appears empty."
        return seen.joinToString(" ").trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Collect visible text + content descriptions, de-duplicated, depth-limited.
     */
    private fun collectText(node: AccessibilityNodeInfo, seen: MutableSet<String>, depth: Int) {
        if (depth > 28) return
        fun add(s: CharSequence?) {
            val t = s?.toString()?.trim() ?: return
            if (t.length < 2) return
            // Skip pure numeric noise / single symbols
            if (t.length == 1 && !t[0].isLetterOrDigit()) return
            seen.add(t)
        }
        add(node.text)
        add(node.contentDescription)
        // Some apps put primary label in hint
        try { add(node.hintText) } catch (_: Throwable) {}
        for (i in 0 until node.childCount) {
            try {
                node.getChild(i)?.let { collectText(it, seen, depth + 1) }
            } catch (_: Exception) { }
        }
    }

    fun autoTapSend(expectedPackage: String, expectedRecipient: String, attemptsLeft: Int = 6) {
        val allowedPackages = setOf("com.whatsapp", "org.telegram.messenger")
        if (expectedPackage !in allowedPackages || expectedRecipient.isBlank()) {
            Log.w("JarvisAccessibility", "autoTapSend: blocked invalid package or recipient")
            return
        }
        if (attemptsLeft <= 0) {
            Log.w("JarvisAccessibility", "autoTapSend: gave up for $expectedPackage; no verified Send button found")
            return
        }
        handler.postDelayed({
            val root = rootInActiveWindow
            val activePackage = root?.packageName?.toString()
            if (root == null || activePackage != expectedPackage) {
                autoTapSend(expectedPackage, expectedRecipient, attemptsLeft - 1)
                return@postDelayed
            }
            if (!containsRecipient(root, expectedRecipient)) {
                Log.w("JarvisAccessibility", "autoTapSend: expected recipient not visible in $expectedPackage")
                autoTapSend(expectedPackage, expectedRecipient, attemptsLeft - 1)
                return@postDelayed
            }
            val target = findSendButton(root)
            val clicked = try {
                target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            } catch (e: Exception) {
                Log.w("JarvisAccessibility", "autoTapSend: click failed: ${e.message}")
                false
            }
            if (clicked) {
                Log.d("JarvisAccessibility", "autoTapSend: Send click accepted by $expectedPackage")
            } else {
                autoTapSend(expectedPackage, expectedRecipient, attemptsLeft - 1)
            }
        }, 700)
    }

    private fun containsRecipient(node: AccessibilityNodeInfo, expectedRecipient: String): Boolean {
        val expected = expectedRecipient.trim()
        val text = node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        // Match only chat-header/title nodes, never a coincidental mention in message text.
        val isChatHeader = viewId.contains("conversation_contact_name") ||
            viewId.contains("action_bar_title") ||
            viewId.contains("chat_title") ||
            viewId.contains("toolbar_title")
        if (isChatHeader) {
            if (recipientHeaderMatches(text, expected) ||
                recipientHeaderMatches(description, expected)
            ) return true
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                if (containsRecipient(child, expected)) return true
            }
        }
        return false
    }

    private fun findSendButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val id = node.viewIdResourceName ?: ""

        if (sendButtonHints.any { desc.contains(it, ignoreCase = true) || id.contains(it, ignoreCase = true) }) {
            if (node.isClickable) return node
        }

        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                findSendButton(child)?.let { return it }
            }
        }
        return null
    }

    /** Select the first standard video title in the official YouTube app only. */
    fun playFirstYoutubeVideo(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != "com.google.android.youtube") return false
        val title = findFirstYoutubeVideoTitle(root) ?: return false
        return clickNodeOrParent(title, 10)
    }

    private fun findFirstYoutubeVideoTitle(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 28) return null
        val id = node.viewIdResourceName.orEmpty().lowercase()
        val videoTitle = id.contains("video_title") || (id.contains("video") && id.endsWith(":id/title"))
        if (videoTitle && node.isVisibleToUser && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            findFirstYoutubeVideoTitle(child, depth + 1)?.let { return it }
        }
        return null
    }
    /**
     * Search the foreground third-party app without guessing a contact or selecting a result.
     * Returns true only when an editable field was filled or a visible Search control was tapped.
     * The caller should wait for the next accessibility window update and read the screen.
     */
    fun searchVisibleScreen(query: String): Boolean {
        val value = query.trim()
        if (value.isBlank()) return false
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString().isNullOrBlank() || root.packageName?.toString() == packageName) return false

        val field = findSearchEditableNode(root)
        if (field != null) return setNodeText(field, value)

        val search = findNodeByText(root, listOf("search", "search contacts", "search chats", "खोजें", "शोधा"))
            ?: return false
        if (!clickNodeOrParent(search)) return false
        handler.postDelayed({
            val updated = rootInActiveWindow ?: return@postDelayed
            val editable = findSearchEditableNode(updated)
            if (editable != null) setNodeText(editable, value)
        }, 350L)
        return true
    }

    /** Click an exact visible label after the AI has read the current screen and the user chose it. */
    fun clickVisibleText(label: String): Boolean {
        val value = label.trim()
        if (value.isBlank()) return false
        val root = rootInActiveWindow ?: return false
        val node = findExactVisibleNode(root, value) ?: return false
        return clickNodeOrParent(node)
    }

    private fun findSearchEditableNode(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 24) return null
        if (node.isEditable && node.isEnabled) {
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val hint = try { node.hintText?.toString().orEmpty().lowercase() } catch (_: Exception) { "" }
            val label = node.contentDescription?.toString().orEmpty().lowercase()
            if (id.contains("search") || hint.contains("search") || label.contains("search") ||
                hint.contains("खोज") || label.contains("खोज")
            ) return node
        }
        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Exception) { null } ?: continue
            findSearchEditableNode(child, depth + 1)?.let { return it }
        }
        return null
    }

    private fun findExactVisibleNode(root: AccessibilityNodeInfo, expected: String): AccessibilityNodeInfo? {
        if (root.text?.toString()?.trim()?.equals(expected, ignoreCase = true) == true ||
            root.contentDescription?.toString()?.trim()?.equals(expected, ignoreCase = true) == true
        ) return root
        for (index in 0 until root.childCount) {
            val child = try { root.getChild(index) } catch (_: Exception) { null } ?: continue
            findExactVisibleNode(child, expected)?.let { return it }
        }
        return null
    }

    private fun findNodeByText(
        root: AccessibilityNodeInfo,
        labels: List<String>
    ): AccessibilityNodeInfo? {
        for (label in labels) {
            val nodes = try { root.findAccessibilityNodeInfosByText(label) } catch (_: Exception) { null }
            nodes?.firstOrNull()?.let { return it }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo, maxDepth: Int = 6): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < maxDepth) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun setNodeText(node: AccessibilityNodeInfo, value: String): Boolean {
        return try {
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (error: Exception) {
            Log.w("JarvisAccessibility", "Could not enter search text", error)
            false
        }
    }

    companion object {
        var instance: JarvisAccessibilityService? = null

        /**
         * Fail closed: a partial name match (for example, "Raj" vs "Rajat")
         * must never authorize an automatic message send.
         */
        internal fun recipientHeaderMatches(header: String, expectedRecipient: String): Boolean {
            val expected = expectedRecipient.trim()
            val actual = header.trim()
            if (expected.isBlank() || actual.isBlank()) return false
            if (actual.equals(expected, ignoreCase = true)) return true

            val expectedDigits = expected.filter(Char::isDigit)
            val actualDigits = actual.filter(Char::isDigit)
            if (expectedDigits.length < 7 || actualDigits.isBlank()) return false
            if (actualDigits == expectedDigits) return true
            return expectedDigits.length >= 10 &&
                actualDigits.takeLast(10) == expectedDigits.takeLast(10)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}
