package com.jarvis.assistant.notifications

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class JarvisNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
        Log.d(TAG, "connected")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        synchronized(recent) {
            recent.find { it.key == key }?.let { it.active = false }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
        val big = extras.getCharSequence("android.bigText")?.toString()?.trim().orEmpty()
        val bodyText = when {
            big.isNotBlank() -> big
            text.isNotBlank() -> text
            else -> ""
        }
        if (title.isBlank() && bodyText.isBlank()) return

        val appLabel = friendlyApp(sbn.packageName)
        val isMessage = isMessaging(sbn)
        val replyAction = if (isMessage) extractReplyAction(sbn.notification) else null
        val entry = RecentNotif(
            key = sbn.key,
            pkg = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = bodyText,
            whenMs = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis(),
            isMessage = isMessage,
            replyAction = replyAction,
            active = true
        )
        synchronized(recent) {
            recent.removeAll { it.key == entry.key }
            recent.add(0, entry)
            while (recent.size > MAX_RECENT) recent.removeAt(recent.lastIndex)
        }
        if (isMessage) {
            lastMessage = entry
            val from = title.ifBlank { appLabel }
            try {
                onIncomingMessage?.invoke(appLabel, from, bodyText, sbn.packageName)
            } catch (e: Exception) {
                Log.w(TAG, "onIncomingMessage failed: ${e.message}")
            }
        }
    }

    fun summarizeActive(limit: Int = 8, appFilter: String? = null): String {
        val active = try {
            activeNotifications ?: emptyArray()
        } catch (e: Exception) {
            return "I couldn't read notifications."
        }
        if (active.isEmpty()) {
            return summarizeRecent(limit, appFilter)
        }
        val filter = appFilter?.lowercase()?.trim()
        val lines = active.mapNotNull { sbn ->
            if (sbn.packageName == packageName) return@mapNotNull null
            val pkg = sbn.packageName.lowercase()
            if (filter != null && !matchesFilter(filter, pkg)) return@mapNotNull null
            val extras = sbn.notification?.extras ?: return@mapNotNull null
            val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
            val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
            val big = extras.getCharSequence("android.bigText")?.toString()?.trim().orEmpty()
            val bodyText = when {
                big.isNotBlank() -> big
                text.isNotBlank() -> text
                else -> ""
            }
            if (title.isBlank() && bodyText.isBlank()) return@mapNotNull null
            val appLabel = friendlyApp(sbn.packageName)
            val body = listOf(title, bodyText).filter { it.isNotBlank() }.joinToString(": ")
            val short = if (body.length > 160) body.take(160) + "…" else body
            "$appLabel — $short"
        }.distinct().take(limit)
        if (lines.isEmpty()) {
            return if (filter != null) "No $filter notifications right now."
            else "Nothing important in the notification shade."
        }
        return "Here's what you missed: " + lines.joinToString("; ")
    }

    fun summarizeRecent(limit: Int = 8, appFilter: String? = null): String {
        val filter = appFilter?.lowercase()?.trim()
        val lines = synchronized(recent) {
            recent.asSequence()
                .filter { filter == null || matchesFilter(filter, it.pkg.lowercase()) }
                .map { e ->
                    val body = listOf(e.title, e.text).filter { it.isNotBlank() }.joinToString(": ")
                    val short = if (body.length > 160) body.take(160) + "…" else body
                    "${e.appLabel} — $short"
                }
                .distinct()
                .take(limit)
                .toList()
        }
        if (lines.isEmpty()) {
            return if (filter != null) "No recent $filter notifications."
            else "No recent notifications."
        }
        return "Recent notifications: " + lines.joinToString("; ")
    }

    data class RecentNotif(
        val key: String,
        val pkg: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val whenMs: Long,
        val isMessage: Boolean,
        val replyAction: Notification.Action?,
        @Volatile var active: Boolean
    )

    companion object {
        private const val TAG = "JarvisNotif"
        private const val MAX_RECENT = 30
        @Volatile var instance: JarvisNotificationListener? = null
        @Volatile var onIncomingMessage: ((appLabel: String, from: String, text: String, pkg: String) -> Unit)? = null
        @Volatile var lastMessage: RecentNotif? = null
        @Volatile var lastCall: LastCall? = null
        private val recent = mutableListOf<RecentNotif>()

        data class LastCall(val who: String, val number: String, val whenMs: Long, val type: String)

        fun noteCall(who: String, number: String = "", type: String = "incoming") {
            lastCall = LastCall(who, number, System.currentTimeMillis(), type)
        }

        fun summaryOrHelp(limit: Int = 8, appFilter: String? = null): String {
            val i = instance
            return if (i == null) {
                val cached = summarizeRecentCached(limit, appFilter)
                if (cached != null) cached
                else "Notification access is off. Enable Jarvis under Settings → Notification access."
            } else i.summarizeActive(limit, appFilter)
        }

        fun lastMessageSummary(filter: String? = null): String {
            val f = filter?.lowercase()?.trim()
            val e = synchronized(recent) {
                recent.firstOrNull { it.isMessage && (f == null || matchesFilter(f, it.pkg.lowercase()) || it.appLabel.lowercase().contains(f)) }
            } ?: return if (f != null) "No recent $f message." else "No recent message."
            val from = e.title.ifBlank { e.appLabel }
            val msg = e.text.ifBlank { "(no text)" }
            val short = if (msg.length > 200) msg.take(200) + "…" else msg
            return "${e.appLabel} pe ${from} ka message: $short"
        }

        fun lastSender(filter: String? = null): String {
            val f = filter?.lowercase()?.trim()
            val e = synchronized(recent) {
                recent.firstOrNull { it.isMessage && (f == null || matchesFilter(f, it.pkg.lowercase()) || it.appLabel.lowercase().contains(f)) }
            } ?: return if (f != null) "Abhi $f pe koi recent message nahi mila." else "Abhi koi recent message nahi mila."
            val from = e.title.ifBlank { "someone" }
            return "${e.appLabel} pe $from ne message kiya."
        }

        fun lastCallSummary(): String {
            val c = lastCall ?: return "Abhi koi recent call record nahi mila."
            val ago = agoText(c.whenMs)
            val label = when (c.type) {
                "missed" -> "Missed call"
                "outgoing" -> "Last outgoing call"
                else -> "Last incoming call"
            }
            return "$label ${c.who} se tha, $ago."
        }

        fun replyToLast(replyText: String, filter: String? = null): String {
            val msg = replyText.trim()
            if (msg.isBlank()) return "Reply mein kya bolna hai?"
            val f = filter?.lowercase()?.trim()
            val e = synchronized(recent) {
                recent.firstOrNull {
                    it.isMessage && it.replyAction != null &&
                        (f == null || matchesFilter(f, it.pkg.lowercase()) || it.appLabel.lowercase().contains(f))
                }
            } ?: return "Reply karne ke liye koi recent message nahi mila jisme direct reply possible ho. WhatsApp/SMS notification access on rakho."

            return try {
                val action = e.replyAction ?: return "Reply action available nahi hai."
                val remoteInputs = action.remoteInputs
                if (remoteInputs.isNullOrEmpty()) return "Is message pe direct reply supported nahi hai."
                val intent = Intent()
                val bundle = Bundle()
                for (ri in remoteInputs) {
                    bundle.putCharSequence(ri.resultKey, msg)
                }
                RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
                action.actionIntent.send(null, 0, intent)
                lastMessage = e
                val to = e.title.ifBlank { e.appLabel }
                "Reply bhej diya ${to} ko: $msg"
            } catch (ex: Exception) {
                Log.w(TAG, "reply failed: ${ex.message}")
                "Reply bhej nahi paya: ${ex.message ?: "error"}"
            }
        }

        private fun summarizeRecentCached(limit: Int, appFilter: String?): String? {
            val filter = appFilter?.lowercase()?.trim()
            val lines = synchronized(recent) {
                recent.asSequence()
                    .filter { filter == null || matchesFilter(filter, it.pkg.lowercase()) }
                    .map { e ->
                        val body = listOf(e.title, e.text).filter { it.isNotBlank() }.joinToString(": ")
                        val short = if (body.length > 160) body.take(160) + "…" else body
                        "${e.appLabel} — $short"
                    }
                    .distinct()
                    .take(limit)
                    .toList()
            }
            return if (lines.isEmpty()) null else "Recent notifications: " + lines.joinToString("; ")
        }

        private fun agoText(whenMs: Long): String {
            val mins = ((System.currentTimeMillis() - whenMs) / 60000L).toInt().coerceAtLeast(0)
            return when {
                mins < 1 -> "abhi abhi"
                mins == 1 -> "1 minute pehle"
                mins < 60 -> "$mins minute pehle"
                mins < 120 -> "1 ghante pehle"
                else -> "${mins / 60} ghante pehle"
            }
        }

        private fun matchesFilter(filter: String, pkg: String): Boolean {
            return when {
                "whatsapp" in filter -> "whatsapp" in pkg
                "telegram" in filter -> "telegram" in pkg
                "instagram" in filter || "insta" in filter -> "instagram" in pkg
                "gmail" in filter || "mail" in filter || "email" in filter ->
                    "gm" in pkg || "mail" in pkg || "email" in pkg
                "sms" in filter || "message" in filter ->
                    "messaging" in pkg || "mms" in pkg || "sms" in pkg || pkg.contains("message")
                else -> filter in pkg || pkg.contains(filter)
            }
        }

        private fun isMessaging(sbn: StatusBarNotification): Boolean {
            val cat = sbn.notification?.category
            if (cat == Notification.CATEGORY_MESSAGE || cat == Notification.CATEGORY_CALL) return true
            val p = sbn.packageName.lowercase()
            return "whatsapp" in p || "telegram" in p || "messaging" in p || "mms" in p ||
                "instagram" in p || "snapchat" in p || "facebook.orca" in p || "discord" in p
        }

        private fun extractReplyAction(notification: Notification): Notification.Action? {
            fun search(actions: Array<Notification.Action>?): Notification.Action? {
                if (actions == null) return null
                for (a in actions) {
                    val ris = a.remoteInputs
                    if (ris != null && ris.any { it.allowFreeFormInput }) return a
                }
                return null
            }
            search(notification.actions)?.let { return it }
            try {
                val wearable = Notification.WearableExtender(notification)
                search(wearable.actions.toTypedArray())?.let { return it }
            } catch (_: Exception) {}
            return null
        }
    }
}

private fun friendlyApp(pkg: String): String {
    val p = pkg.lowercase()
    return when {
        "whatsapp" in p && "w4b" in p -> "WhatsApp Business"
        "whatsapp" in p -> "WhatsApp"
        "telegram" in p -> "Telegram"
        "instagram" in p -> "Instagram"
        "gm" in p || p.endsWith(".gm") -> "Gmail"
        "youtube" in p -> "YouTube"
        "messaging" in p || "mms" in p -> "Messages"
        else -> pkg.substringAfterLast('.').replaceFirstChar { c -> c.uppercase() }
    }
}
