package com.jarvis.assistant.executor

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import android.view.KeyEvent
import com.jarvis.assistant.model.ActionType
import com.jarvis.assistant.model.AssistantCommand
import com.jarvis.assistant.security.AppLockManager
import com.jarvis.assistant.vision.VisionActivity
import com.jarvis.assistant.util.MessagingHelper
import com.jarvis.assistant.accessibility.JarvisAccessibilityService

class CommandExecutor(private val context: Context) {

    private val lockManager = AppLockManager(context)

    fun execute(cmd: AssistantCommand): String {
        // Confirmation is resolved centrally by AssistantForegroundService before execution.
        if (!riskBypass.get() && com.jarvis.assistant.executor.RiskConfirmGate.isRisky(cmd)) {
            try { com.jarvis.assistant.ui.HudController.thinking() } catch (_: Exception) {}
            return com.jarvis.assistant.executor.RiskConfirmGate.hold(cmd)
        }

        val missingSpecialAccess = requiredSpecialAccess(cmd).firstOrNull {
            !isSpecialAccessEnabled(it)
        }
        if (missingSpecialAccess != null) {
            return try {
                val request = Intent(context, com.jarvis.assistant.RuntimePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_ACTION, cmd.action)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_TARGET, cmd.target)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_MESSAGE, cmd.message)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_COMMAND_JSON, commandToJson(cmd).toString())
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_SPECIAL_ACCESS, missingSpecialAccess)
                }
                launchPermissionRequest(request, cmd, listOf(missingSpecialAccess))
                when (missingSpecialAccess) {
                    "accessibility" -> "Jarvis needs Accessibility access. Enable Jarvis in the settings page; I'll retry the action when you return."
                    else -> "Jarvis needs notification access. Enable it in settings; I'll retry the action when you return."
                }
            } catch (e: Exception) {
                android.util.Log.e("JarvisCommandExecutor", "Could not open special-access settings", e)
                "Required system access is off. Open Jarvis settings and enable it before retrying."
            }
        }

        val missingPermissions = requiredRuntimePermissions(cmd).filter {
            androidx.core.content.ContextCompat.checkSelfPermission(context, it) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            return try {
                val request = Intent(context, com.jarvis.assistant.RuntimePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_ACTION, cmd.action)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_TARGET, cmd.target)
                    putExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_MESSAGE, cmd.message)
                    putExtra(
                        com.jarvis.assistant.RuntimePermissionActivity.EXTRA_COMMAND_JSON,
                        commandToJson(cmd).toString()
                    )
                    putStringArrayListExtra(
                        com.jarvis.assistant.RuntimePermissionActivity.EXTRA_PERMISSIONS,
                        ArrayList(missingPermissions)
                    )
                }
                launchPermissionRequest(request, cmd, missingPermissions)
                "Jarvis needs permission to complete this action. Please grant it from the permission prompt/notification; I'll retry automatically."
            } catch (e: Exception) {
                android.util.Log.e("JarvisCommandExecutor", "Could not open permission request", e)
                "Permission is required. Open Jarvis and retry this action."
            }
        }

        return try {
            when (ActionType.fromKey(cmd.action)) {
            ActionType.OPEN_APP -> openApp(cmd.target)
            ActionType.NAVIGATE -> navigate(cmd.target, cmd.message)
            ActionType.CLOSE_APP -> closeApp(cmd.target)
            ActionType.CLEAR_RECENTS -> clearRecents()
            ActionType.UNINSTALL_APP -> uninstallApp(cmd.target)
            ActionType.INSTALL_APP -> installApp(cmd.target)
            ActionType.APP_CALL -> appCall(cmd.target, cmd.message)
            ActionType.CALL -> callContact(cmd.target)
            ActionType.SEND_SMS -> sendSms(cmd.target, cmd.message)
            ActionType.TOGGLE_SETTING -> toggleSetting(cmd.target)
            ActionType.SET_VOLUME -> setVolume(cmd.target)
            ActionType.MEDIA_CONTROL -> mediaControl(cmd.target)
            ActionType.SET_ALARM -> setAlarm(cmd.target)
            ActionType.SET_TIMER -> setTimer(cmd.target)
            ActionType.OPEN_CLOCK -> openClock(cmd.target, cmd.message)
            ActionType.STOPWATCH -> openClock("stopwatch", cmd.target ?: "start")
            ActionType.OPEN_VISION -> openVision(cmd.target)
            ActionType.SHOW_ARMOR -> showArmor(cmd.target)
            ActionType.WEB_SEARCH -> webSearch(cmd.target)
            ActionType.PLAY_MEDIA -> playMedia(cmd.target, cmd.message)
            ActionType.LOCK_APP -> lockApp(cmd.target)
            ActionType.UNLOCK_APP -> unlockApp(cmd.target)
            ActionType.UNLOCK_PHONE -> unlockPhone()
            ActionType.SET_PIN -> setPin(cmd.target)
            ActionType.WHATSAPP_CALL -> whatsappCall(cmd.target, cmd.message?.contains("video") == true)
            ActionType.WHATSAPP_MESSAGE -> whatsappMessage(cmd.target, cmd.message)
            ActionType.TELEGRAM_MESSAGE -> telegramMessage(cmd.target, cmd.message)
            ActionType.SCREENSHOT -> runScreenshotAnalyze()
            ActionType.ANALYZE_SCREEN -> runScreenshotAnalyze()
            ActionType.READ_SCREEN -> readScreenRaw()
            
            ActionType.SET_REMINDER -> {
                val mins = cmd.target?.toIntOrNull() ?: 10
                val msg = cmd.message ?: "Reminder"
                com.jarvis.assistant.util.ReminderScheduler(context).scheduleInMinutes(mins, msg)
            }
            ActionType.READ_CLIPBOARD -> com.jarvis.assistant.util.ClipboardHelper(context).readAloudFriendly()
            ActionType.OPEN_CLIPBOARD_LINK -> com.jarvis.assistant.util.ClipboardHelper(context).openIfUrl()
            ActionType.NOTIF_SUMMARY -> com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp()
            ActionType.SEARCH_SMS -> com.jarvis.assistant.util.PersonalContextHelper(context).searchSms(cmd.target)
            ActionType.SEARCH_PHOTOS -> com.jarvis.assistant.util.PersonalContextHelper(context).searchPhotos(cmd.target)
            ActionType.SEARCH_MAIL -> com.jarvis.assistant.util.PersonalContextHelper(context).searchMail(cmd.target)
            ActionType.AGENT_TASK -> runAgentTask(cmd.target ?: cmd.message)
            ActionType.CREATE_EVENT -> com.jarvis.assistant.util.SiriExtrasHelper(context).createEventFromSpeech(cmd.target ?: cmd.message)
            ActionType.REWRITE_TEXT -> com.jarvis.assistant.util.SiriExtrasHelper(context).rewriteText(cmd.target, cmd.message)
            ActionType.NOW_PLAYING -> com.jarvis.assistant.util.SiriExtrasHelper(context).nowPlaying()
            ActionType.SHARE_SCREEN -> com.jarvis.assistant.util.SiriExtrasHelper(context).shareScreenText()
            ActionType.SCREEN_SAVE_PHONE -> com.jarvis.assistant.util.SiriExtrasHelper(context).addPhoneFromScreen()
            ActionType.SCREEN_EMAIL -> com.jarvis.assistant.util.SiriExtrasHelper(context).emailFromScreen()
            ActionType.SCREEN_OPEN_LINK -> com.jarvis.assistant.util.SiriExtrasHelper(context).openLinkFromScreen()
            ActionType.PROACTIVE_TIP -> com.jarvis.assistant.util.SiriExtrasHelper(context).proactiveTip()
            ActionType.CALENDAR_NEXT -> com.jarvis.assistant.util.CalendarHelper(context).formatBrief(2)

            
            ActionType.FOCUS_MODE -> {
                val h = com.jarvis.assistant.util.FocusModeHelper(context)
                when (cmd.target?.lowercase()) {
                    "on", "enable", "start" -> h.enableDnd()
                    "off", "disable", "stop" -> h.disableDnd()
                    else -> h.status()
                }
            }

                                    ActionType.EQUIP_SUIT -> runEquipSuit(cmd)
            ActionType.SCREEN_ACT -> runScreenAct(cmd)
            ActionType.OPEN_URL -> openUrl(cmd.target)
            ActionType.MULTI_STEP -> executeMultiStep(cmd)
                        ActionType.REMEMBER -> runRemember(cmd)
            ActionType.RECALL -> runRecall()
                        ActionType.DEBRIEF -> runDebrief()
            ActionType.BRIEFING -> runBriefing()
            ActionType.REPLY -> cmd.message ?: ""
            ActionType.PC_CONNECT -> "PC connect is handled by the assistant service, not here."
            ActionType.UNKNOWN -> "I didn't understand that command."
            }
        } catch (e: SecurityException) {
            "Permission required for this action. No action was completed."
        } catch (e: Exception) {
            android.util.Log.e("JarvisCommandExecutor", "Action ${cmd.action} failed", e)
            "Action failed: ${e.message ?: "unknown error"}. It was not confirmed as complete."
        }
    }


    private fun launchPermissionRequest(
        request: Intent,
        command: AssistantCommand,
        missingPermissions: List<String>
    ) {
        val processState = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(processState)
        val appVisible = context is android.app.Activity ||
            processState.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            processState.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE

        if (appVisible) {
            context.startActivity(request)
            return
        }

        // Android restricts background services from opening permission dialogs.
        // Post a user-tappable notification rather than silently pretending a dialog opened.
        val channelId = "jarvis_action_permissions"
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                android.app.NotificationChannel(
                    channelId,
                    "Action permission requests",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val requestId = 9200 + (command.action + command.target.orEmpty() + command.message.orEmpty()).hashCode().and(0x7fff)
        val pending = android.app.PendingIntent.getActivity(
            context,
            requestId,
            request,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_mic)
            .setContentTitle("Jarvis needs permission")
            .setContentText("Tap to grant access and continue: ${missingPermissions.joinToString()}")
            .setStyle(
                androidx.core.app.NotificationCompat.BigTextStyle()
                    .bigText("Tap to grant the required permission(s) and continue your pending Jarvis action.")
            )
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        manager.notify(requestId, notification)
    }

    private fun requiredSpecialAccess(command: AssistantCommand): List<String> {
        val access = linkedSetOf<String>()
        fun collect(item: AssistantCommand) {
            when (ActionType.fromKey(item.action)) {
                ActionType.CLEAR_RECENTS,
                ActionType.READ_SCREEN,
                ActionType.SCREENSHOT,
                ActionType.ANALYZE_SCREEN,
                ActionType.SCREEN_ACT,
                ActionType.SHARE_SCREEN,
                ActionType.SCREEN_SAVE_PHONE,
                ActionType.SCREEN_EMAIL,
                ActionType.SCREEN_OPEN_LINK -> access += "accessibility"
                ActionType.NOTIF_SUMMARY -> access += "notification_listener"
                ActionType.MULTI_STEP -> item.steps.orEmpty().forEach(::collect)
                else -> Unit
            }
        }
        collect(command)
        return access.toList()
    }

    private fun isSpecialAccessEnabled(kind: String): Boolean {
        val setting = when (kind) {
            "accessibility" -> android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            "notification_listener" -> "enabled_notification_listeners"
            else -> return false
        }
        val enabled = android.provider.Settings.Secure.getString(context.contentResolver, setting).orEmpty()
        val component = when (kind) {
            "accessibility" -> android.content.ComponentName(
                context,
                com.jarvis.assistant.accessibility.JarvisAccessibilityService::class.java
            )
            "notification_listener" -> android.content.ComponentName(
                context,
                com.jarvis.assistant.notifications.JarvisNotificationListener::class.java
            )
            else -> return false
        }.flattenToString()
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun requiredRuntimePermissions(command: AssistantCommand): List<String> {
        val permissions = linkedSetOf<String>()
        fun collect(item: AssistantCommand) {
            when (ActionType.fromKey(item.action)) {
                ActionType.CALL -> {
                    if (item.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                    permissions += android.Manifest.permission.CALL_PHONE
                }
                ActionType.SEND_SMS -> {
                    permissions += android.Manifest.permission.SEND_SMS
                    if (item.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                }
                ActionType.WHATSAPP_CALL,
                ActionType.WHATSAPP_MESSAGE,
                ActionType.TELEGRAM_MESSAGE -> {
                    if (item.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                }
                ActionType.SEARCH_SMS -> permissions += android.Manifest.permission.READ_SMS
                ActionType.SEARCH_PHOTOS -> {
                    permissions += if (android.os.Build.VERSION.SDK_INT >= 33) {
                        android.Manifest.permission.READ_MEDIA_IMAGES
                    } else {
                        android.Manifest.permission.READ_EXTERNAL_STORAGE
                    }
                }
                ActionType.MULTI_STEP -> item.steps.orEmpty().forEach(::collect)
                else -> Unit
            }
        }
        collect(command)
        return permissions.toList()
    }

    private fun commandToJson(command: AssistantCommand): org.json.JSONObject {
        val json = org.json.JSONObject()
            .put("action", command.action)
            .put("target", command.target)
            .put("message", command.message)
        val extra = org.json.JSONObject()
        command.extra.forEach { (key, value) -> extra.put(key, value) }
        json.put("extra", extra)
        command.steps?.let { steps ->
            val array = org.json.JSONArray()
            steps.forEach { array.put(commandToJson(it)) }
            json.put("steps", array)
        }
        return json
    }

    private fun appCall(app: String?, kind: String?): String {
        if (app.isNullOrBlank()) return "Which app should I use for the call, sir?"
        val a = app.trim().lowercase()
        val video = (kind ?: "voice").lowercase().contains("video")
        val pm = context.packageManager
        val packages = when {
            "business" in a -> listOf("com.whatsapp.w4b", "com.whatsapp")
            "whatsapp" in a -> listOf("com.whatsapp", "com.whatsapp.w4b")
            "telegram" in a -> listOf("org.telegram.messenger", "org.telegram.messenger.web")
            "instagram" in a || "insta" in a -> listOf("com.instagram.android")
            "facebook" in a || "messenger" in a || a == "fb" ->
                listOf("com.facebook.orca", "com.facebook.mlite", "com.facebook.katana")
            "discord" in a -> listOf("com.discord")
            "signal" in a -> listOf("org.thoughtcrime.securesms")
            "snap" in a -> listOf("com.snapchat.android")
            else -> emptyList()
        }
        if (packages.isEmpty()) return openApp(app)
        val label = a.replaceFirstChar { it.uppercase() }
        for (pkg in packages) {
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                com.jarvis.assistant.security.AppLockManager(context).markSessionUnlocked(pkg)
            } catch (_: Exception) {}
            context.startActivity(launch)
            val mode = if (video) "video call" else "voice call"
            return "Opening $label for a $mode. Select the contact in the app, sir."
        }
        return "$label does not appear to be installed, sir."
    }


    private fun whatsappCall(name: String?, video: Boolean): String {
        if (name.isNullOrBlank()) return "Whom should I call on WhatsApp, sir?"
        val number = resolvePhoneNumber(name)
            ?: return "I couldn't find a number for $name, sir."
        val digits = number.filter { it.isDigit() }
        if (digits.length < 8) return "Number for $name looks invalid, sir."
        val phone = if (digits.length == 10) "91$digits" else digits
        return try {
            val uri = android.net.Uri.parse("https://wa.me/$phone")
            val i = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (i.resolveActivity(context.packageManager) == null) {
                i.setPackage("com.whatsapp.w4b")
            }
            if (i.resolveActivity(context.packageManager) == null) {
                i.setPackage(null)
            }
            try {
                com.jarvis.assistant.security.AppLockManager(context).markSessionUnlocked("com.whatsapp")
                com.jarvis.assistant.security.AppLockManager(context).markSessionUnlocked("com.whatsapp.w4b")
            } catch (_: Exception) {}
            context.startActivity(i)
            "Opening WhatsApp with $name."
        } catch (_: Exception) {
            "Couldn't open WhatsApp for $name."
        }
    }




    private fun runAgentTask(task: String?): String {
        if (task.isNullOrBlank()) return "What should the agent do, sir?"
        val helper = com.jarvis.assistant.util.PersonalContextHelper(context)
        return helper.runAgentTask(task) { step ->
            // Re-enter offline brain for each step (open app, call, etc.)
            try {
                val brain = com.jarvis.assistant.brain.OfflineBrain(context, this) { _ -> "" }
                brain.handle(step)
                    ?: "I couldn't understand action: $step. No action was run."
            } catch (e: Exception) {
                "Failed: ${e.message}"
            }
        }
    }

    private fun clearRecents(): String {
        val svc = com.jarvis.assistant.accessibility.JarvisAccessibilityService.instance
            ?: return "Recent apps clear ke liye Accessibility on karo — Settings → Accessibility → Jarvis."
        return try {
            svc.clearRecentsApps()
        } catch (e: Exception) {
            "Couldn't clear recent apps: ${e.message}"
        }
    }

    private fun closeApp(appName: String?): String {
        // Leave current app by showing Home (visible). No force-stop / App Info.
        val label = appName?.trim().orEmpty().ifBlank { "app" }
        val ql = label.lowercase()
        val spoken = if (
            ql in listOf("all", "everything", "saari apps", "sab apps") ||
            ql.contains("all apps") || ql.contains("sab kuch")
        ) {
            "Home screen, sir."
        } else {
            "$label se home pe aa gaye, sir."
        }
        return goHomeVisible(spoken)
    }

    private fun goHomeVisible(spoken: String): String {
        return try {
            val home = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(home)
            spoken
        } catch (_: Exception) {
            "Couldn't open home screen."
        }
    }

    private fun uninstallApp(appName: String?): String {
        if (appName.isNullOrBlank()) return "Which application should I uninstall, sir?"
        val pkg = resolvePackageName(appName.trim())
            ?: return "I couldn't find ${appName.trim()} installed."
        if (pkg == context.packageName) {
            return "I can't uninstall myself, sir."
        }
        return try {
            val intent = Intent(Intent.ACTION_DELETE).apply {
                data = android.net.Uri.parse("package:$pkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val label = try {
                val ai = context.packageManager.getApplicationInfo(pkg, 0)
                context.packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                appName.trim()
            }
            "Uninstall screen open kar diya for $label. Confirm dabana hoga, sir."
        } catch (e: Exception) {
            "Couldn't start uninstall: ${e.message}"
        }
    }

    private fun installApp(appName: String?): String {
        if (appName.isNullOrBlank()) return "Which application should I install from Play Store, sir?"
        val name = appName.trim()
        // If already installed, just open it
        val existing = resolvePackageName(name)
        if (existing != null) {
            return openApp(name)
        }
        return try {
            // Prefer Play Store search / details
            val marketSearch = Intent(Intent.ACTION_VIEW).apply {
                data = android.net.Uri.parse(
                    "market://search?q=" + android.net.Uri.encode(name) + "&c=apps"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage("com.android.vending")
            }
            if (marketSearch.resolveActivity(context.packageManager) != null) {
                context.startActivity(marketSearch)
                return "Play Store open hai for $name. Install wahan se karo, sir."
            }
            val web = Intent(Intent.ACTION_VIEW).apply {
                data = android.net.Uri.parse(
                    "https://play.google.com/store/search?q=" +
                        android.net.Uri.encode(name) + "&c=apps"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(web)
            "Play Store search open hai for $name. Install wahan se, sir."
        } catch (e: Exception) {
            "Couldn't open Play Store: ${e.message}"
        }
    }

    /** Opens Google Maps directly into a destination route; no location permission is needed for a typed destination. */
    private fun navigate(destination: String?, modeHint: String?): String {
        val place = destination?.trim().orEmpty()
        if (place.isBlank()) return "Where should I navigate to?"
        val mode = when (modeHint?.lowercase()?.trim()) {
            "walk", "walking", "pedestrian" -> "w"
            "bike", "bicycle", "cycling" -> "b"
            "transit", "bus", "train" -> "r"
            else -> "d"
        }
        val navigationUri = Uri.parse("google.navigation:q=" + Uri.encode(place) + "&mode=$mode")
        val mapsIntent = Intent(Intent.ACTION_VIEW, navigationUri).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (mapsIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(mapsIntent)
                "Starting Google Maps navigation to $place."
            } else {
                val webUri = Uri.parse(
                    "https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(place) +
                        "&travelmode=" + when (mode) { "w" -> "walking"; "b" -> "bicycling"; "r" -> "transit"; else -> "driving" }
                )
                val webIntent = Intent(Intent.ACTION_VIEW, webUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(webIntent)
                "Opening route directions to $place."
            }
        } catch (e: Exception) {
            android.util.Log.e("JarvisCommandExecutor", "Navigation launch failed for $place", e)
            "Couldn't start navigation to $place: ${e.message ?: "no Maps handler found"}."
        }
    }

    private fun openApp(appName: String?): String {
        if (appName.isNullOrBlank()) return "Which application should I open, sir?"
        val q = appName.trim().lowercase()
        val pm = context.packageManager

        val aliases = linkedMapOf(
            "whatsapp business" to listOf("com.whatsapp.w4b"),
            "wa business" to listOf("com.whatsapp.w4b"),
            "business whatsapp" to listOf("com.whatsapp.w4b"),
            "whatsapp" to listOf("com.whatsapp"),
            "telegram" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
            "chrome" to listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.sec.android.app.sbrowser", "com.opera.browser", "org.mozilla.firefox", "com.android.browser"),
            "google chrome" to listOf("com.android.chrome", "com.chrome.beta"),
            "browser" to listOf("com.android.chrome", "com.sec.android.app.sbrowser", "com.android.browser"),
            "youtube" to listOf("com.google.android.youtube"),
            "gmail" to listOf("com.google.android.gm"),
            "maps" to listOf("com.google.android.apps.maps"),
            "google maps" to listOf("com.google.android.apps.maps"),
            "settings" to listOf("com.android.settings"),
            "clock" to listOf(
                "com.google.android.deskclock",
                "com.android.deskclock",
                "com.sec.android.app.clockpackage",
                "com.oneplus.deskclock",
                "com.coloros.alarmclock",
                "com.miui.clock"
            ),
            "grok" to listOf("ai.x.grok", "com.x.grok", "com.x.ai", "ai.x.android", "com.twitter.android"),
            "x ai" to listOf("ai.x.grok", "com.x.grok", "com.x.ai"),
            "instagram" to listOf("com.instagram.android"),
            "spotify" to listOf("com.spotify.music"),
            "paytm" to listOf("net.one97.paytm"),
            "phonepe" to listOf("com.phonepe.app"),
            "gpay" to listOf("com.google.android.apps.nbu.paisa.user"),
            "google pay" to listOf("com.google.android.apps.nbu.paisa.user")
        )

        for ((key, packages) in aliases.entries.sortedByDescending { it.key.length }.map { it.key to it.value }) {
            if (
                q == key ||
                q == key.replace(" ", "") ||
                (key.contains(" ") && (q == key || q.contains(key))) ||
                (!key.contains(" ") && q == key)
            ) {
                for (pkg in packages) {
                    val launch = pm.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launch)
                        try {
                            com.jarvis.assistant.security.AppLockManager(context).markSessionUnlocked(pkg)
                        } catch (_: Exception) {}
                        return "Opening $appName."
                    }
                }
            }
        }

        // Some OEM builds expose YouTube through a browsable URL but not a launch intent.
        if (q == "youtube" || q == "yt") {
            val youtubeUri = Uri.parse("https://www.youtube.com/")
            val appIntent = Intent(Intent.ACTION_VIEW, youtubeUri).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                if (appIntent.resolveActivity(pm) != null) {
                    context.startActivity(appIntent)
                    return "Opening YouTube."
                }
                val browserIntent = Intent(Intent.ACTION_VIEW, youtubeUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(browserIntent)
                return "Opening YouTube in your browser."
            } catch (e: Exception) {
                android.util.Log.e("JarvisCommandExecutor", "YouTube launch failed", e)
                return "Couldn't open YouTube: ${e.message ?: "no compatible app"}."
            }
        }

        // Browser fallback if Chrome package missing / restricted
        if (q.contains("chrome") || q.contains("browser")) {
            try {
                val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com")).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(view)
                return "Opening browser."
            } catch (_: Exception) {}
        }

        val apps = pm.getInstalledApplications(0)
        val labeled = apps.map { app -> pm.getApplicationLabel(app).toString() to app }
        val exact = labeled.firstOrNull { it.first.equals(appName.trim(), ignoreCase = true) }
        val wantBusiness = q.contains("business")
        val containsList = labeled.filter { it.first.contains(appName.trim(), ignoreCase = true) }
        val contains = if (wantBusiness) {
            containsList.filter {
                it.first.contains("business", ignoreCase = true) ||
                    it.second.packageName.contains("w4b")
            }.maxByOrNull { it.first.length } ?: containsList.maxByOrNull { it.first.length }
        } else {
            containsList
                .filter { !it.first.contains("business", ignoreCase = true) || q.contains("business") }
                .maxByOrNull { it.first.length }
        }
        val match = exact?.second ?: contains?.second
        if (match != null) {
            val launchIntent = pm.getLaunchIntentForPackage(match.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                try {
                    com.jarvis.assistant.security.AppLockManager(context).markSessionUnlocked(match.packageName)
                } catch (_: Exception) {}
                return "Opening ${pm.getApplicationLabel(match)}."
            }
            return "Can't launch $appName."
        }
        return "I couldn't find $appName installed."
    }

    // Requires CALL_PHONE permission granted at runtime.
    private fun callContact(name: String?): String {
        if (name.isNullOrBlank()) return "Whom shall I call, sir?"
        val number = resolvePhoneNumber(name) ?: return "I couldn't locate a number for $name, sir."
        val dialable = number.filter { it.isDigit() || it == '+' }
        if (dialable.count { it.isDigit() } < 8) return "Number for $name looks invalid, sir."
        val intent = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", dialable, null)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return "Calling $name, sir."
    }

    // Requires SEND_SMS permission granted at runtime.
    private fun sendSms(name: String?, message: String?): String {
        if (name.isNullOrBlank() || message.isNullOrBlank()) return "I need both a recipient and a message, sir."
        val number = resolvePhoneNumber(name) ?: return "I couldn't locate a number for $name, sir."
        val smsNumber = number.filter { it.isDigit() || it == '+' }
        if (smsNumber.count { it.isDigit() } < 8) return "Number for $name looks invalid, sir."
        SmsManager.getDefault().sendTextMessage(smsNumber, null, message, null, null)
        return "SMS send request submitted for $name. Delivery is not verified."
    }

    private fun resolvePhoneNumber(value: String): String? {
        val candidate = value.trim()
        val digits = candidate.filter { it.isDigit() }
        if (digits.length in 8..15) return candidate
        return lookupContactNumber(candidate)
    }

    private fun lookupContactNumber(name: String): String? {
        val q = name.trim()
        if (q.isEmpty()) return null
        val resolver = context.contentResolver
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        )
        return try {
            resolver.query(uri, projection, null, null, null)?.use { c ->
                val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                if (numIdx < 0 || nameIdx < 0) return@use null
                val contacts = mutableListOf<ContactMatchResolver.Contact>()
                while (c.moveToNext()) {
                    val display = c.getString(nameIdx)?.trim().orEmpty()
                    val number = c.getString(numIdx)?.trim().orEmpty()
                    if (display.isNotBlank() && number.isNotBlank()) {
                        contacts += ContactMatchResolver.Contact(display, number)
                    }
                }
                ContactMatchResolver.resolve(q, contacts)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Android 10+ blocks apps from directly flipping Wi-Fi/Bluetooth for the user
     * (Settings.Global write access was locked down). The compliant approach is to
     * deep-link into the relevant Settings panel, or use the Quick Settings Tile API
     * for a one-tap toggle from the notification shade. Flashlight is the one thing
     * we CAN toggle directly via CameraManager.
     */
    private fun toggleSetting(setting: String?): String {
        return when (setting?.lowercase()) {
            "wifi" -> {
                context.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opening Wi-Fi panel"
            }
            "bluetooth" -> {
                context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opening Bluetooth settings"
            }
            "flashlight" -> toggleFlashlight()
            "torch_on" -> setFlashlight(true)
            "torch_off" -> setFlashlight(false)
            "airplane_mode" -> {
                context.startActivity(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Opening airplane mode settings"
            }
            else -> "Unknown setting: $setting"
        }
    }

    private var torchOn = false
    private fun toggleFlashlight(): String = setFlashlight(!torchOn)

    private fun setFlashlight(enabled: Boolean): String {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cameraManager.cameraIdList.firstOrNull()
            ?: return "No suitable camera module detected, sir."
        cameraManager.setTorchMode(camId, enabled)
        torchOn = enabled
        return if (enabled) "Flashlight activated, sir." else "Flashlight deactivated, sir."
    }

    /** Volume control on the music stream (what "volume up/down/mute" means for most users). */
    private fun setVolume(target: String?): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream)

        return when (val t = target?.lowercase()?.trim()) {
            null, "" -> "To what level?"
            "up", "increase", "raise", "badhao", "badhaiye" ->
                { am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); "Volume up" }
            "down", "decrease", "lower", "kam karo", "kam karo do" ->
                { am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); "Volume down" }
            "mute", "silent", "band karo" ->
                { am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); "Muted" }
            "max", "maximum", "full" ->
                { am.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI); "Volume at maximum" }
            else -> {
                val pct = t.toIntOrNull()
                if (pct != null) {
                    val level = (pct.coerceIn(0, 100) * max) / 100
                    am.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI)
                    "Volume set to $pct%"
                } else "I didn't catch what volume level you want."
            }
        }
    }

    /**
     * Sends a media key event system-wide so whatever app is currently playing audio
     * (Spotify, YouTube Music, etc.) responds — no need to know which app is active.
     */
    private fun mediaControl(target: String?): String {
        val keyCode = when (target?.lowercase()?.trim()) {
            "play", "resume", "chalao" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause", "ruko", "roko" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next", "skip", "agla" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "back", "pichla" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> null
        } ?: return "I didn't understand that music command."

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))

        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> "Playing"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "Paused"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "Next track"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "Previous track"
            else -> "Stopped"
        }
    }

    /** Deep-links into the default Clock app to create an alarm — no special permission needed. */
private fun setAlarm(target: String?): String {
        // "2 minutes" style → treat as timer
        val asTimer = target?.trim()?.let { raw ->
            val m = Regex("""(?i)(\d+)\s*(min|minute|minutes|m)\b""").find(raw)
            m?.groupValues?.get(1)?.toIntOrNull()?.times(60)
        }
        if (asTimer != null && asTimer > 0) {
            return setTimer(asTimer.toString())
        }

        val parsed = parseHourMinute(target)
        if (parsed == null) {
            // No clock time — open Jarvis alarm UI
            return openClock("alarm", null)
        }
        val (hour, minute) = parsed
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        val ampm = if (hour < 12) "AM" else "PM"
        val display = "$h12:" + minute.toString().padStart(2, '0') + " $ampm"
        try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                return "Alarm set for $display."
            }
        } catch (_: Exception) { }
        // No system clock app — Jarvis window
        return openClock("alarm", null)
    }


    private fun openClock(mode: String?, action: String?): String {
        val m = (mode ?: "alarm").lowercase()
        val i = Intent(context, com.jarvis.assistant.ui.clock.ClockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(com.jarvis.assistant.ui.clock.ClockActivity.EXTRA_MODE, m)
            when {
                m == "timer" -> {
                    val sec = action?.toIntOrNull() ?: 0
                    if (sec > 0) putExtra(com.jarvis.assistant.ui.clock.ClockActivity.EXTRA_SECONDS, sec)
                    putExtra(com.jarvis.assistant.ui.clock.ClockActivity.EXTRA_AUTO_START, sec > 0)
                }
                m == "stopwatch" -> {
                    val auto = action.isNullOrBlank() || action == "start"
                    putExtra(com.jarvis.assistant.ui.clock.ClockActivity.EXTRA_AUTO_START, auto)
                }
            }
        }
        return try {
            context.startActivity(i)
            when (m) {
                "timer" -> "Timer ready, sir."
                "stopwatch" -> "Stopwatch ready, sir."
                else -> "Clock open, sir."
            }
        } catch (_: Exception) {
            "Couldn't open clock."
        }
    }

    private fun setTimer(target: String?): String {
        val seconds = target?.toIntOrNull() ?: return "How long should the timer be, sir?"
        if (seconds <= 0) return "Timer duration must be greater than zero."
        // 1) System clock if available
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                return "Timer started for ${formatDuration(seconds)}."
            }
        } catch (_: Exception) {}
        // 2) In-app Jarvis clock window
        return openClock("timer", seconds.toString())
    }

    private fun parseHourMinute(target: String?): Pair<Int, Int>? {
        if (target.isNullOrBlank()) return null
        val parts = target.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h to m
    }

    private fun formatDuration(totalSeconds: Int): String {
        val m = totalSeconds / 60
        val s = totalSeconds % 60
        return when {
            m > 0 && s > 0 -> "$m minute${if (m != 1) "s" else ""} $s seconds"
            m > 0 -> "$m minute${if (m != 1) "s" else ""}"
            else -> "$s seconds"
        }
    }

    /** Phase 4 — launches the camera vision screen in a given mode: "ocr" | "objects" | "faces". */
    private fun openVision(mode: String?): String {
        val intent = Intent(context, VisionActivity::class.java).apply {
            putExtra(VisionActivity.EXTRA_MODE, mode ?: "ocr")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return when (mode) {
            "objects" -> "Opening object detection."
            "faces" -> "Opening face detection."
            else -> "Opening the text scanner."
        }
    }

    /** Phase 5 — "web search". Opens a browser search rather than trying to scrape results
     *  itself, since Jarvis has no in-app browsing/rendering surface. */
    private fun webSearch(query: String?): String {
        if (query.isNullOrBlank()) return "What should I search for, sir?"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(
                "https://www.google.com/search?q=" + Uri.encode(query.trim())
            )).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            "Searching for $query."
        } catch (_: Exception) {
            "Couldn't open web search, sir."
        }
    }



    /**
     * Personal design: play on the app the user asked for.
     * message = optional app hint: spotify | youtube music | youtube
     */
    private fun playMedia(query: String?, appHint: String?): String {
        if (query.isNullOrBlank()) return "What should I play, sir?"
        val q = query.trim()
        val hint = (appHint ?: "").lowercase()
        val pm = context.packageManager

        fun tryStart(i: Intent): Boolean {
            return try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (i.resolveActivity(pm) == null) return false
                context.startActivity(i)
                true
            } catch (_: Exception) {
                false
            }
        }

        when {
            "spotify" in hint -> {
                val deep = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(q)))
                if (tryStart(deep)) return "Opening Spotify for $q."
                val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/search/" + Uri.encode(q)))
                if (tryStart(web)) return "Opening Spotify search for $q."
                return "Spotify doesn't appear to be installed, sir."
            }
            "youtube music" in hint || "yt music" in hint -> {
                val searchUri = Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(q))
                val appSearch = Intent(Intent.ACTION_VIEW, searchUri).apply {
                    setPackage("com.google.android.apps.youtube.music")
                }
                if (tryStart(appSearch)) return "Opened YouTube Music results for $q. Select a track to play."
                if (tryStart(Intent(Intent.ACTION_VIEW, searchUri))) {
                    return "Opened YouTube Music results for $q. Select a track to play."
                }
                return "Couldn't open YouTube Music search for $q."
            }
            "youtube" in hint && "music" !in hint -> {
                val searchUri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
                val appSearch = Intent(Intent.ACTION_VIEW, searchUri).apply {
                    setPackage("com.google.android.youtube")
                }
                if (tryStart(appSearch)) return "Opened YouTube results for $q. Select a result to start playback."
                val browserSearch = Intent(Intent.ACTION_VIEW, searchUri)
                if (tryStart(browserSearch)) return "Opened YouTube results for $q. Select a result to start playback."
                return "Couldn't open YouTube search for $q."
            }
        }

        // No / unknown hint: system play-from-search (often Spotify / YT Music)
        val globalPlay = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(SearchManager.QUERY, q)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
        }
        if (tryStart(globalPlay)) return "Playing $q."

        if (pm.getLaunchIntentForPackage("com.spotify.music") != null) {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(q)))
            if (tryStart(i)) return "Opening Spotify for $q."
        }

        val ytMusic = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.apps.youtube.music")
            putExtra("query", q)
        }
        if (tryStart(ytMusic)) return "Opening YouTube Music for $q."

        val yt = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", q)
        }
        if (tryStart(yt)) return "Searching YouTube for $q — tap the first result to play."

        val web = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
        )
        if (tryStart(web)) return "Opening YouTube for $q."
        return "Couldn't start playback, sir."
    }


    /** Phase 5 — "App lock by voice". Requires a PIN to already be set (see setPin). */
    /**
     * WhatsApp gives no official API for a regular app to silently send a message —
     * only the user tapping Send inside WhatsApp itself can do that (by design, to
     * prevent spam). This opens WhatsApp's chat with the contact and the message already
     * typed in, then the Accessibility Service (if enabled) auto-taps Send for a
     * hands-free flow.
     */
    private fun whatsappMessage(target: String?, message: String?): String {
        if (target.isNullOrBlank()) return "Send a WhatsApp message to whom?"
        if (message.isNullOrBlank()) return "What should the message say?"
        val rawNumber = resolvePhoneNumber(target) ?: return "No number found for $target"

        val digits = rawNumber.filter { it.isDigit() }
        val intlNumber = if (digits.length == 10) "91$digits" else digits

        val uri = Uri.parse("https://wa.me/$intlNumber?text=${Uri.encode(message)}")
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            val accessibility = JarvisAccessibilityService.instance
            accessibility?.autoTapSend("com.whatsapp", target)
            if (accessibility != null) {
                "WhatsApp opened with a prepared message for $target. An automatic Send attempt is allowed only when the expected chat is visible; delivery is not verified, so please check the chat."
            } else {
                "WhatsApp opened with a prepared message for $target. Tap Send to send it; delivery is not verified."
            }
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                val accessibility = JarvisAccessibilityService.instance
                accessibility?.autoTapSend("com.whatsapp", target)
                if (accessibility != null) {
                    "WhatsApp opened with a prepared message for $target. An automatic Send attempt is allowed only when the expected chat is visible; delivery is not verified, so please check the chat."
                } else {
                    "WhatsApp opened with a prepared message for $target. Tap Send to send it; delivery is not verified."
                }
            } catch (e2: Exception) {
                "I was unable to open WhatsApp, sir. Please confirm it is installed."
            }
        }
    }

    /**
     * Telegram gives no official API for silently sending either — same
     * restriction as WhatsApp. Opens Telegram's chat with the message
     * pre-filled, then Accessibility Service auto-taps Send if enabled.
     */
    private fun telegramMessage(target: String?, message: String?): String {
        if (target.isNullOrBlank()) return "Send a Telegram message to whom?"
        if (message.isNullOrBlank()) return "What should the message say?"

        val messagingHelper = MessagingHelper(context)
        val sent = messagingHelper.sendTelegram(target, message)

        return if (sent) {
            val accessibility = JarvisAccessibilityService.instance
            accessibility?.autoTapSend("org.telegram.messenger", target)
            if (accessibility != null) {
                "Telegram opened with a prepared message for $target. An automatic Send attempt is allowed only when the expected chat is visible; delivery is not verified, so please check the chat."
            } else {
                "Telegram opened with a prepared message for $target. Tap Send to send it; delivery is not verified."
            }
        } else {
            "I was unable to open Telegram, sir. Please confirm it is installed."
        }
    }


    /** Launches MainActivity with a flag telling it to trigger the real
     *  unlock flow there (biometric prompt needs a live Activity, which a
     *  background service/executor doesn't have). */
    private fun triggerUnlock(): String {
        val intent = Intent(context, com.jarvis.assistant.MainActivity::class.java).apply {
            putExtra(com.jarvis.assistant.security.UnlockHelper.EXTRA_TRIGGER_UNLOCK, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        context.startActivity(intent)
        return "One moment, sir."
    }

    private fun lockApp(appName: String?): String {
        if (appName.isNullOrBlank()) return "Which application should I lock, sir?"
        if (!lockManager.hasPin()) {
            return "A security PIN has not been configured yet, sir. Please say \"set my pin to\" followed by four digits."
        }
        val packageName = resolvePackageName(appName) ?: return "I couldn't find $appName installed."
        lockManager.lockApp(packageName)
        return "$appName is now locked, sir. Your PIN will be required to open it."
    }


    /**
     * Best-effort unlock: wake screen + request keyguard dismiss.
     * Cannot bypass PIN/pattern/biometric — Android forbids that.
     * Opens MainActivity and asks system to dismiss keyguard (user may still need biometric/PIN).
     */
    private fun unlockPhone(): String {
        return try {
            val intent = Intent(context, com.jarvis.assistant.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(com.jarvis.assistant.security.UnlockHelper.EXTRA_TRIGGER_UNLOCK, true)
            }
            context.startActivity(intent)
            // Also try to turn screen on via activity flags handled in MainActivity/UnlockHelper
            "Bringing Jarvis forward. Confirm with your fingerprint or PIN if the system asks, sir."
        } catch (e: Exception) {
            "I couldn't start the unlock flow: ${e.message}"
        }
    }

    private fun unlockApp(appName: String?): String {
        if (appName.isNullOrBlank()) return "Which app should I unlock?"
        val packageName = resolvePackageName(appName) ?: return "I couldn't find $appName installed."
        lockManager.unlockApp(packageName)
        return "$appName is unlocked."
    }

    private fun setPin(pin: String?): String {
        if (pin.isNullOrBlank() || !pin.all { it.isDigit() } || pin.length < 4) {
            return "PINs need to be at least 4 digits."
        }
        lockManager.setPin(pin)
        return "PIN set. You can now lock apps by voice."
    }

    private fun resolvePackageName(appName: String): String? {
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(0)
        val match = apps.firstOrNull {
            pm.getApplicationLabel(it).toString().equals(appName, ignoreCase = true)
        } ?: apps.firstOrNull {
            pm.getApplicationLabel(it).toString().contains(appName, ignoreCase = true)
        }
        return match?.packageName
    }

    /** Opens Hall of Armor (holo grid) or a specific mark detail. */
    private fun showArmor(target: String?): String {
        return "Armor archive was removed, sir."
    }
    private fun summarizeScreen(): String {
        val svc = com.jarvis.assistant.accessibility.JarvisAccessibilityService.instance
            ?: return "Enable Accessibility for Jarvis first, sir — Settings → Accessibility → Jarvis."
        val raw = svc.getScreenText()
        if (raw.isBlank() || raw.startsWith("No screen") || raw.startsWith("Screen appears")) return raw
        val cleaned = raw.replace(Regex("\\s+"), " ").trim()
        val short = if (cleaned.length > 600) cleaned.take(600).trimEnd() + "…" else cleaned
        return "On your screen I can see: $short"
    }

    private fun readScreenRaw(): String {
        val svc = com.jarvis.assistant.accessibility.JarvisAccessibilityService.instance
            ?: return "Accessibility is off, sir. Enable Jarvis under Settings → Accessibility."
        val text = svc.getScreenText()
        if (text.isBlank() || text.startsWith("No screen") || text.startsWith("Screen appears")) return text
        return if (text.length > 900) text.take(900) + "… (truncated)" else text
    }


    private fun executeMultiStep(cmd: AssistantCommand): String {
        try { com.jarvis.assistant.ui.HudController.executing() } catch (_: Exception) {}
        val steps = cmd.steps
        if (steps.isNullOrEmpty()) return "No steps to execute."
        val report = MultiStepExecutor(context) { step -> execute(step) }.execute(steps)
        return report.summary
    }


    private fun runBriefing(): String {
        return try {
            val text = kotlinx.coroutines.runBlocking {
                com.jarvis.assistant.util.BriefingHelper(context).build(includeWeather = true)
            }.text
            text
        } catch (e: Exception) {
            "Briefing unavailable right now, sir."
        }
    }


    private fun runScreenshotAnalyze(): String {
        return try {
            val result = kotlinx.coroutines.runBlocking {
                com.jarvis.assistant.util.ScreenshotHelper.captureAndAnalyze()
            }
            result.summary
        } catch (e: Exception) {
            "Could not analyze the screen, sir."
        }
    }


    private fun runRemember(cmd: AssistantCommand): String {
        val mem = com.jarvis.assistant.memory.JarvisMemory(context)
        val target = cmd.target?.lowercase().orEmpty()
        val msg = cmd.message?.trim().orEmpty()
        return when {
            target == "name" && msg.isNotBlank() -> {
                mem.setUserName(msg)
                "Understood. I will address you as $msg."
            }
            target == "note" && msg.isNotBlank() -> {
                mem.addNote(msg)
                "Noted."
            }
            msg.lowercase().startsWith("call me ") -> {
                val n = msg.substringAfter(" ").substringAfter(" ").trim()
                mem.setUserName(n)
                "Understood. I will address you as $n."
            }
            msg.isNotBlank() -> {
                mem.addNote(msg)
                "I will remember that."
            }
            else -> "What should I remember?"
        }
    }

    private fun runRecall(): String {
        val mem = com.jarvis.assistant.memory.JarvisMemory(context)
        val name = mem.getUserName()
        val notes = mem.listNotes(5)
        val parts = mutableListOf<String>()
        if (name.isNotBlank()) parts += "You asked me to call you $name."
        else parts += "You have not set a preferred name yet."
        parts += "Preferred chat app is ${mem.getPreferredChatApp()}."
        if (notes.isNotEmpty()) parts += "Recent notes: " + notes.joinToString("; ")
        else parts += "No additional notes stored."
        return parts.joinToString(" ")
    }


    private fun runScreenAct(cmd: AssistantCommand): String {
        try { com.jarvis.assistant.ui.HudController.executing() } catch (_: Exception) {}
        val accessibility = JarvisAccessibilityService.instance
        when (cmd.target?.trim()?.lowercase()) {
            "youtube_first_video" -> {
                return if (accessibility?.playFirstYoutubeVideo() == true) {
                    "YouTube ke pehle video par tap kar diya. Playback screen check kar lo."
                } else {
                    "YouTube ka pehla video nahi mila. YouTube app ki video list kholo aur Accessibility enabled rakho."
                }
            }
            "search" -> {
                val query = cmd.message?.trim().orEmpty()
                if (query.isBlank()) return "What should I search for on this screen?"
                return if (accessibility?.searchVisibleScreen(query) == true) {
                    "Searching the current app for $query. I will read the visible results next."
                } else {
                    "I couldn't find an accessible search field in the current app. No result was selected."
                }
            }
            "click" -> {
                val label = cmd.message?.trim().orEmpty()
                if (label.isBlank()) return "Which visible result should I select?"
                return if (accessibility?.clickVisibleText(label) == true) {
                    "Selected the visible item labelled $label."
                } else {
                    "I couldn't find a clickable item labelled $label. Nothing was selected."
                }
            }
        }
        val text = com.jarvis.assistant.util.ScreenActHelper.captureText()
        val plan = com.jarvis.assistant.util.ScreenActHelper.plan(context, text, cmd.message)
        if (plan.action != null) {
            val follow = plan.action!!
            val type = try {
                com.jarvis.assistant.model.ActionType.fromKey(follow.action)
            } catch (_: Exception) {
                null
            }
            when (type) {
                com.jarvis.assistant.model.ActionType.OPEN_URL -> openUrl(follow.target)
                com.jarvis.assistant.model.ActionType.CALL -> dialNumber(follow.target)
                else -> { /* report only */ }
            }
        }
        try {
            if (plan.action != null) com.jarvis.assistant.ui.HudController.done()
            else com.jarvis.assistant.ui.HudController.done()
        } catch (_: Exception) {}
        return plan.spoken
    }

    private fun openUrl(url: String?): String {
        if (url.isNullOrBlank()) return "Which link should I open?"
        return if (com.jarvis.assistant.util.ScreenActHelper.openUrl(context, url)) {
            "Opening link."
        } else {
            "I could not open that link."
        }
    }

    private fun dialNumber(number: String?): String {
        if (number.isNullOrBlank()) return "Which number should I call?"
        return try {
            val intent = android.content.Intent(android.content.Intent.ACTION_DIAL).apply {
                data = android.net.Uri.parse("tel:$number")
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Dialing $number."
        } catch (e: Exception) {
            "I could not start the dialer."
        }
    }


    private fun runEquipSuit(cmd: AssistantCommand): String {
        return "Armor suits were removed from Jarvis, sir."
    }


    // A confirmation bypass belongs only to the current synchronous execution thread.
    // A shared Boolean could let a concurrent, unconfirmed command skip the risk gate.
    private val riskBypass = ThreadLocal.withInitial { false }

    fun executeConfirmed(cmd: AssistantCommand): String {
        val previous = riskBypass.get()
        riskBypass.set(true)
        try {
            return execute(cmd)
        } finally {
            riskBypass.set(previous)
        }
    }


    private fun runDebrief(): String {
        return try {
            com.jarvis.assistant.util.EveningDebrief(context).buildDebrief()
        } catch (e: Exception) {
            "Debrief unavailable."
        }
    }

}
