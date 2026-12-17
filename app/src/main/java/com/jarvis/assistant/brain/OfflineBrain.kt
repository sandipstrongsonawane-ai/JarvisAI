package com.jarvis.assistant.brain

import android.content.Context
import android.os.BatteryManager
import com.jarvis.assistant.executor.CommandExecutor
import com.jarvis.assistant.model.AssistantCommand
import com.jarvis.assistant.util.ConversationContext
import com.jarvis.assistant.util.PersistentMemory
import com.jarvis.assistant.util.SettingsManager
import com.jarvis.assistant.util.SmartSuggestionEngine
import com.jarvis.assistant.util.AutoLearnEngine
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Fully offline reasoning core. Handles app control, device settings, contacts,
 * time/date/battery, arithmetic, notes, general chatting, settings, and smart
 * suggestions — WITHOUT ever touching the network.
 *
 * Key features:
 * - Offline first: always tried before cloud
 * - Smart suggestions: proactively suggests actions based on time/behavior
 * - Conversation context: remembers recent chats for contextual responses
 * - Settings management: voice speed, colors, preferences
 * - General chatting: jokes, facts, small talk — keeps working in airplane mode
 */
class OfflineBrain(
    private val context: Context,
    private val executor: CommandExecutor,
    private val onPcConnectToggle: ((Boolean) -> String)? = null
) {
    private val memory = PersistentMemory(context)
    private val settings = SettingsManager(context)
    private val conversationContext = ConversationContext()
    private val suggestions = SmartSuggestionEngine(context, memory, settings)
    private val autoLearn = AutoLearnEngine(context)

    /**
     * @param commandsOnly when true, skip greetings/small-talk/proactive suggestions so
     *        only real commands (app launch, volume, alarms, time, settings, on-device NLU)
     *        are answered. Used to run reliable offline commands BEFORE the cloud, while
     *        still letting conversation fall through to Gemini/Groq.
     */
    fun handle(rawText: String, commandsOnly: Boolean = false): String? {
        val text = rawText.trim()
        if (text.isBlank()) return null
        val cmd = com.jarvis.assistant.util.SpeechNormalizer.normalize(text)

        // Add to conversation history
        conversationContext.addMessage(text, isUserInput = true)

        if (containsAny(cmd, "who is this", "identify person", "identify face", "who is that", "chehra pehchano")) {
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.VisionActivity::class.java)
                i.putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_MODE, "identify")
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                "Identity scan khol rahi hoon."
            } catch (_: Exception) { "Couldn't open vision identify." }
        }
        Regex("""(?:enroll face as|remember this face as|save face as)\s+(.+)""").find(cmd)?.let { m ->
            val name = m.groupValues[1].trim()
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.VisionActivity::class.java)
                i.putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_MODE, "enroll")
                i.putExtra("enroll_name", name)
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                "Look at the camera to enroll $name."
            } catch (_: Exception) { "Couldn't start face enroll." }
        }



        // In-app voice / video calls
        if (containsAny(cmd, "video call", "video calling", "video call karo", "video call on")) {
            val app = when {
                "whatsapp" in cmd -> "whatsapp"
                "telegram" in cmd -> "telegram"
                "instagram" in cmd || "insta" in cmd -> "instagram"
                "facebook" in cmd || "messenger" in cmd -> "messenger"
                "discord" in cmd -> "discord"
                "signal" in cmd -> "signal"
                "snapchat" in cmd || "snap" in cmd -> "snapchat"
                else -> null
            }
            if (app != null) {
                return executor.execute(com.jarvis.assistant.model.AssistantCommand("app_call", app, "video"))
            }
        }
        if (containsAny(cmd, "voice call", "audio call", "whatsapp call", "telegram call",
                "instagram call", "discord call", "messenger call", "call on whatsapp",
                "whatsapp pe call", "telegram pe call", "insta pe call", "facebook pe call")) {
            val app = when {
                "whatsapp" in cmd -> "whatsapp"
                "telegram" in cmd -> "telegram"
                "instagram" in cmd || "insta" in cmd -> "instagram"
                "facebook" in cmd || "messenger" in cmd -> "messenger"
                "discord" in cmd -> "discord"
                "signal" in cmd -> "signal"
                "snap" in cmd -> "snapchat"
                else -> "whatsapp"
            }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("app_call", app, "voice"))
        }


        if (containsAny(cmd, "security watch", "guard mode", "start watch", "watch mode on",
                "presence detection", "arm security", "security camera")) {
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.PresenceWatchActivity::class.java)
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                "Security watch armed. I'll alert on face presence."
            } catch (e: Exception) {
                "Couldn't start security watch: ${e.message}"
            }
        }

        Regex("""(?:call|phone)\s+(.+?)\s+on\s+whatsapp""").find(cmd)?.let { m ->
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("whatsapp_call", m.groupValues[1].trim(), "voice"))
        }
        Regex("""whatsapp\s+(?:pe|par)?\s*(.+?)\s*(?:ko\s+)?(?:call|phone)""").find(cmd)?.let { m ->
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("whatsapp_call", m.groupValues[1].trim(), "voice"))
        }
        if (containsAny(cmd, "focus mode on", "enable focus", "do not disturb on", "dnd on", "enable dnd")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("focus_mode", "on"))
        }
        if (containsAny(cmd, "focus mode off", "disable focus", "do not disturb off", "dnd off", "disable dnd")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("focus_mode", "off"))
        }
        if (containsAny(cmd, "focus status", "dnd status", "is dnd on") || cmd == "focus mode") {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("focus_mode", "status"))
        }


        com.jarvis.assistant.util.CommandHistoryStore(context).add(text)





        // ─── VOICE COMMAND ALIASES (Siri-style) ───
        if (containsAny(cmd, "go to home screen", "go home", "show home", "home screen pe jao", "homescreen")) {
            return try {
                val i = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_HOME)
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(i)
                "Home screen."
            } catch (_: Exception) { "Couldn't open home screen." }
        }
        if (containsAny(cmd, "take a screenshot", "take screenshot", "screenshot lo", "screen capture", "capture screen")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("screenshot"))
        }
        if (containsAny(cmd, "lock my phone", "lock phone", "phone lock karo", "screen lock")) {
            return try {
                val i = android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Open security settings to lock."
            } catch (_: Exception) { "Couldn't open lock settings." }
        }
        if (containsAny(cmd, "turn on wifi", "enable wifi", "wifi on", "wifi chalu", "wifi on karo")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "wifi"))
        }
        if (containsAny(cmd, "turn off wifi", "disable wifi", "wifi off", "wifi band", "wifi off karo")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "wifi"))
        }
        if (containsAny(cmd, "turn on bluetooth", "enable bluetooth", "bluetooth on", "bluetooth chalu")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "bluetooth"))
        }
        if (containsAny(cmd, "turn off bluetooth", "disable bluetooth", "bluetooth off", "bluetooth band")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "bluetooth"))
        }
        if (containsAny(cmd, "turn on flashlight", "turn on torch", "flashlight on", "torch on", "light on")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "flashlight"))
        }
        if (containsAny(cmd, "turn off flashlight", "turn off torch", "flashlight off", "torch off", "light off")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("toggle_setting", "flashlight"))
        }
        if (containsAny(cmd, "volume up", "increase volume", "louder", "awaaz badhao", "sound up")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_volume", "up"))
        }
        if (containsAny(cmd, "volume down", "decrease volume", "quieter", "awaaz kam", "sound down")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_volume", "down"))
        }
        if (containsAny(cmd, "mute", "silent", "silence", "awaaz band")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_volume", "mute"))
        }
        if (containsAny(cmd, "max volume", "full volume", "volume full")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_volume", "max"))
        }
        if (containsAny(cmd, "pause music", "pause song", "rok do gaana") && !containsAny(cmd, "timer", "alarm")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("media_control", "pause"))
        }
        if (containsAny(cmd, "resume music", "continue music") && !containsAny(cmd, "play song", "youtube")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("media_control", "play"))
        }
        if (containsAny(cmd, "next song", "next track", "skip song", "agla gaana")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("media_control", "next"))
        }
        if (containsAny(cmd, "previous song", "previous track", "last song", "pichla gaana")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("media_control", "previous"))
        }
        if (containsAny(cmd, "where am i", "what's my location", "current location", "meri location")) {
            return try {
                val i = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    data = android.net.Uri.parse("geo:0,0?q=my+location")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Location wale maps khol rahi hoon."
            } catch (_: Exception) {
                "Couldn't open maps."
            }
        }
        if (containsAny(cmd, "open settings", "phone settings", "system settings", "settings kholo")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_app", "Settings"))
        }
        if (containsAny(cmd, "open camera", "camera kholo", "start camera")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_app", "Camera"))
        }
        if (containsAny(cmd, "find my phone", "where is my phone")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_volume", "max"))
        }


        // Siri-natural: messages from contact / last texts
        if (containsAny(cmd, "messages from", "texts from", "sms from", "message from")) {
            val who = text.replace(Regex("""(?i).*?(?:messages?|texts?|sms)\s+from\s+"""), "").trim()
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("search_sms", who.ifBlank { text }))
        }
        if (containsAny(cmd, "read my messages", "any new messages", "new texts", "latest sms")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("search_sms", "a"))
        }
        if (containsAny(cmd, "take me home", "navigate home", "directions home")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_app", "Maps"))
        }
        if (containsAny(cmd, "i'm bored", "suggest something", "what can i do")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("proactive_tip"))
        }

        // Siri extras — calendar, rewrite, media, on-screen actions, proactive
        if (containsAny(cmd, "schedule meeting", "create event", "add event", "add meeting",
                "calendar event", "book a meeting", "set meeting", "meeting schedule",
                "event banao", "meeting set karo")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("create_event", text))
        }
        if (containsAny(cmd, "rewrite", "make it formal", "make formal", "make it shorter",
                "make shorter", "expand this", "make it friendly", "rephrase", "formal banao",
                "chhota karo")
        ) {
            val mode = when {
                "formal" in cmd || "professional" in cmd -> "formal"
                "short" in cmd || "shorter" in cmd || "chhota" in cmd -> "short"
                "expand" in cmd || "longer" in cmd -> "expand"
                "friendly" in cmd || "casual" in cmd -> "friendly"
                else -> "formal"
            }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("rewrite_text", mode, text))
        }
        if (containsAny(cmd, "what's playing", "what is playing", "now playing", "kaunsa gaana",
                "what song", "which song")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("now_playing"))
        }
        if (containsAny(cmd, "share this", "share screen", "share the screen", "share page",
                "share karo", "ye share karo")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("share_screen"))
        }
        if (containsAny(cmd, "save this number", "add this number", "save phone", "add phone from screen",
                "number save karo", "ye number save")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("screen_save_phone"))
        }
        if (containsAny(cmd, "email this address", "mail this", "email from screen", "compose email to")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("screen_email"))
        }
        if (containsAny(cmd, "open this link", "open the link", "open link on screen", "link kholo")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("screen_open_link"))
        }
        if (containsAny(cmd, "what should i do", "any suggestions", "proactive", "suggest something",
                "kya karna chahiye", "suggestion do")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("proactive_tip"))
        }

        // Personal context — SMS / Photos / Mail
        if (containsAny(cmd, "search sms", "search messages", "find sms", "find text message",
                "sms search", "message search", "messages mein dhoondo", "sms mein")
        ) {
            val q = text.replace(Regex("""(?i)(search|find|dhoondo|look for)\s+(in\s+)?(my\s+)?(sms|messages|texts?)"""), "")
                .replace(Regex("""(?i)(sms|messages|texts?)\s+(mein|me|search|find)"""), "")
                .trim()
                .ifBlank { text.substringAfter(" ").trim() }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("search_sms", q))
        }
        if (containsAny(cmd, "search photos", "find photos", "find photo", "photo search",
                "photos of", "pictures of", "gallery search", "photo dhoondo")
        ) {
            val q = text.replace(Regex("""(?i)(search|find|show|dhoondo)\s+(in\s+)?(my\s+)?(photos?|pictures?|gallery)"""), "")
                .replace(Regex("""(?i)(photos?|pictures?)\s+of"""), "")
                .trim()
                .ifBlank { text.substringAfter(" ").trim() }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("search_photos", q))
        }
        if (containsAny(cmd, "search mail", "search email", "find email", "find mail",
                "email search", "mail search", "gmail search", "email mein")
        ) {
            val q = text.replace(Regex("""(?i)(search|find)\s+(in\s+)?(my\s+)?(mail|email|gmail)"""), "")
                .replace(Regex("""(?i)(mail|email|gmail)\s+search"""), "")
                .trim()
                .ifBlank { text.substringAfter(" ").trim() }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("search_mail", q))
        }
        // AI Agent — multi-step hands-free
        if (containsAny(cmd, "agent mode", "run agent", "jarvis agent", "do the following",
                "multi step", "complete this task", "agent se", "agent task")
        ) {
            val task = text.replace(Regex("""(?i)(please\s+)?(jarvis\s+)?(agent mode|run agent|jarvis agent|agent se|agent task|do the following|multi step|complete this task)[:\-]?"""), "")
                .trim()
                .ifBlank { text }
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("agent_task", task))
        }
        if (com.jarvis.assistant.util.CommandChainSplitter.looksLikeChain(text) &&
            containsAny(cmd, "and then", " then ", " phir ", "after that", " aur ")
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("agent_task", text))
        }

        // Siri-style on-screen awareness
        if (containsAny(
                cmd,
                "summarize this page", "summarize the screen", "summarize what i see",
                "explain this screen", "describe this screen", "screen summarize",
                "ye screen summarize", "page summarize karo"
            )
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("analyze_screen"))
        }
        if (containsAny(
                cmd,
                "read this page", "read the page", "read aloud the screen",
                "screen padho", "page padho"
            )
        ) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("read_screen"))
        }

        // --- Notifications / calls / reply (voice) ---
        val notifFilter = when {
            "whatsapp" in cmd || "whats app" in cmd -> "whatsapp"
            "telegram" in cmd -> "telegram"
            "instagram" in cmd || "insta" in cmd -> "instagram"
            "gmail" in cmd || "email" in cmd || "mail" in cmd -> "gmail"
            "sms" in cmd || "text message" in cmd -> "sms"
            else -> null
        }
        // "reply ... bol do" / "usko reply karo ..."
        if (containsAny(cmd, "reply bol do", "reply kar do", "reply bhej do",
                "reply send karo", "usko reply", "reply kardo", "jawab bhej do",
                "message reply", "reply message")) {
            val replyMsg = extractReplyMessage(text)
            if (replyMsg.isBlank()) return "Reply mein kya bolna hai? Jaise bolo: reply bol do main aa raha hoon."
            return com.jarvis.assistant.notifications.JarvisNotificationListener.replyToLast(replyMsg, notifFilter)
        }
        if (cmd.startsWith("reply ") && cmd.length > 10) {
            val replyMsg = text.trim().removePrefix("reply").removePrefix("Reply").trim()
            if (replyMsg.isNotBlank()) {
                return com.jarvis.assistant.notifications.JarvisNotificationListener.replyToLast(replyMsg, notifFilter)
            }
        }
        if (containsAny(cmd, "kisne message", "kisne msg", "kiska message", "who messaged",
                "who texted", "kisne text kiya", "message kisne kiya", "kisne bheja", "kaun message")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.lastSender(notifFilter)
        }
        if (containsAny(cmd, "last message", "aakhri message", "pichla message",
                "message padh", "message padho", "read message", "kya message aaya",
                "kya msg aaya", "message kya hai", "kya likha hai")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.lastMessageSummary(notifFilter)
        }
        if (containsAny(cmd, "missed call", "missed calls", "kaun nahi utha", "nanswer call")) {
            return com.jarvis.assistant.util.PersonalContextHelper(context).searchCallLog("missed")
        }
        if (containsAny(cmd, "outgoing call", "calling log", "kis ko call kiya")) {
            return com.jarvis.assistant.util.PersonalContextHelper(context).searchCallLog("outgoing")
        }
        if (containsAny(cmd, "kisne call", "kiska call", "who called", "missed call",
                "last call", "call kisne kiya", "kisne phone kiya")) {
            val callLog = com.jarvis.assistant.util.PersonalContextHelper(context).searchCallLog("missed", 3)
            if (!callLog.contains("permission") && !callLog.contains("kuch nahi")) {
                return callLog
            }
            return com.jarvis.assistant.notifications.JarvisNotificationListener.lastCallSummary()
        }
        // "notification sunao" / read notifications aloud
        if (containsAny(cmd, "notification sunao", "notifications sunao", "messages sunao",
                "padh ke batao", "padh ke suna", "padke batao")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(8, notifFilter)
        }

        if (containsAny(cmd, "what did i miss from whatsapp", "whatsapp notifications",
                "any whatsapp", "whatsapp pe kya", "missed whatsapp")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(8, "whatsapp")
        }
        if (containsAny(cmd, "telegram notifications", "what did i miss from telegram")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(8, "telegram")
        }
        if (containsAny(cmd, "gmail notifications", "email notifications", "mail notifications")) {
            return com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(8, "gmail")
        }
        if (containsAny(cmd, "notification summary", "what did i miss",
                "brief notifications", "check notifications", "any notifications", "kya notification")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("notif_summary"))
        }
        if (containsAny(cmd, "next event", "next meeting", "what's on my calendar",
                "upcoming events", "schedule today") || cmd == "calendar") {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("calendar_next"))
        }
        if (containsAny(cmd, "read clipboard", "what's on the clipboard", "clipboard padho") || cmd == "clipboard") {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("read_clipboard"))
        }
        if (containsAny(cmd, "open clipboard", "open clipboard link")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_clipboard_link"))
        }
        if (cmd.startsWith("remind me") || cmd.startsWith("set a reminder") || cmd.startsWith("reminder in")) {
            val mins = Regex("""(\d+)\s*(minute|minutes|min|mins)""").find(cmd)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d+)\s*(hour|hours|hr|hrs)""").find(cmd)?.groupValues?.get(1)?.toIntOrNull()?.times(60)
            val msg = when {
                " to " in cmd -> text.substringAfter(" to ").trim()
                " about " in cmd -> text.substringAfter(" about ").trim()
                else -> "your reminder"
            }
            if (mins == null) return "Bolo: 10 minute me oven check karne ka reminder do."
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("set_reminder", mins.toString(), msg))
        }
        if (containsAny(cmd, "do that again", "repeat last command")) {
            val last = com.jarvis.assistant.util.CommandHistoryStore(context).last()
            if (last.isNullOrBlank()) return "Abhi koi pichla command repeat karne ko nahi hai."
            if (last.equals(text, true) || last.lowercase().contains("do that again")) {
                return "Ye repeat karna safe nahi hoga."
            }
            return handle(last)
        }



        // ===== HIGH_PRIORITY_ROUTER =====
        run {
            // Advanced security advisor (defensive only)
            if (containsAny(cmd,
                    "security report", "security status", "cyber status", "cyber security",
                    "am i secure", "am i safe", "is my device secure", "is my phone secure",
                    "device security", "security check", "run security", "harden my phone",
                    "privacy check", "security posture"
                ) || (containsAny(cmd, "secure", "security") && containsAny(cmd, "device", "phone", "system", "report", "check", "status"))
            ) {
                return try {
                    com.jarvis.assistant.util.SecurityAdvisor(context).assess().spoken
                } catch (_: Exception) {
                    "I could not complete the security assessment."
                }
            }

            // Briefing
            if (cmd == "hey jarvis" || cmd == "hi jarvis" || cmd == "hello jarvis" ||
                cmd == "good morning jarvis" || cmd == "good morning" ||
                containsAny(cmd, "brief me", "status report", "full status", "systems check", "morning briefing")
            ) {
                return "REQUEST_BRIEFING"
            }
            // Screen analyze / read
            if (containsAny(cmd, "analyze my screen", "analyse my screen", "analyze screen",
                    "what's on my screen", "what is on my screen", "what am i looking at",
                    "read screen", "read my screen", "screen pe kya", "screen samjhao",
                    "jo dekh raha", "jo dekh rhi", "screen analysis")
                || (containsAny(cmd, "screen", "display") && containsAny(cmd, "analyze", "analyse", "read", "looking", "kya hai"))
            ) {
                if (!(containsAny(cmd, "reminder", "alarm") && !containsAny(cmd, "screen"))) {
                    return executor.execute(com.jarvis.assistant.model.AssistantCommand("analyze_screen"))
                }
            }
            // Weather
            if (containsAny(cmd, "weather", "temperature", "mausam", "kitni garmi", "kitni thand")) {
                return null // service weatherReplyIfAsked handles; or leave for service
            }
            // Cloud-only smart advice (any topic)
            if (containsAny(cmd, "recommend", "suggest", "compare", "best ", "worth it",
                    "should i", "budget", "under ", "kaunsa", "pros and cons", "alternative")
                && !cmd.startsWith("open ") && !cmd.startsWith("call ")
            ) {
                return null
            }
        }
        // ===== end HIGH_PRIORITY_ROUTER =====



        // HIGH PRIORITY: screen analyze (STT often mangles "analyze")
        run {
            val screenIntent = containsAny(cmd,
                "analyze my screen", "analyse my screen", "analyze screen", "analyse screen",
                "what am i looking at", "what am i seeing", "read my screen", "read screen",
                "what's on my screen", "what is on my screen", "screen pe kya", "screen dikhao",
                "screen analysis", "screen samjhao", "is screen", "jo dekh raha", "jo dekh rhi",
                "padho screen", "screen padho", "screen pe kya likha", "kya dikh raha hai", "display pe kya", "ye page padho"
            ) || (
                // Fuzzy: both a "see/read/analyze-ish" word AND screen
                (containsAny(cmd, "screen", "display", "monitor") &&
                    containsAny(cmd, "analyze", "analyse", "analysis", "read", "reading",
                        "looking", "seeing", "samjhao", "batao", "kya hai", "what on", "whats on"))
            ) || (
                // Common mis-hears for "analyze my screen"
                containsAny(cmd, "and lies my screen", "and lies the screen", "anna lies screen",
                    "analyse ice cream", "analysis screen", "analyzer screen",
                    "and my screen", "end my screen", "on my screen what")
            )
            // Do NOT treat pure "reminder" / "alarm" as screen
            val isReminder = containsAny(cmd, "reminder", "remind me", "alarm", "wake me")
                && !containsAny(cmd, "screen", "display")
            if (screenIntent && !isReminder) {
                return executor.execute(com.jarvis.assistant.model.AssistantCommand("analyze_screen"))
            }
            // Raw read (no cloud) 
            if (containsAny(cmd, "read screen only", "raw screen", "screen text only")) {
                return executor.execute(com.jarvis.assistant.model.AssistantCommand("read_screen"))
            }
        }



        // General advice / compare / shopping (any topic) → cloud JARVIS
        if (containsAny(cmd,
                "recommend", "suggestion", "suggest", "compare", " vs ", "versus",
                "best ", "sabse best", "kaunsa", "which is better", "worth it",
                "should i buy", "should i get", "under ", "budget", "sasta",
                "low price", "alternative", "pros and cons"
            ) && !cmd.startsWith("open ") && !cmd.startsWith("call ")
            && !cmd.startsWith("create macro")
        ) {
            return null
        }

        // Analyze whatever is on screen (any app)
        if (containsAny(cmd,
                "analyze my screen", "analyse my screen", "analyze screen",
                "what am i looking at", "what am i seeing",
                "screen analysis", "is screen ko samjhao", "screen samjhao",
                "analyze this", "analyse this", "jo dekh raha", "jo dekh rhi",
                "jo dekh raha hu", "jo dekh rahi hu", "pdf analyze", "analyze pdf"
            )) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("analyze_screen"))
        }



        // User macros (custom triggers) — highest priority after blank check
        run {
            val macroStore = com.jarvis.assistant.util.MacroStore(context)
            val macro = macroStore.findMatch(cmd) ?: macroStore.findMatch(text)
            if (macro != null) {
                val parts = mutableListOf<String>()
                for (step in macro.steps) {
                    val result = executor.execute(
                        com.jarvis.assistant.model.AssistantCommand(step.action, step.target, step.message)
                    )
                    parts.add(result)
                }
                return "Macro \"${macro.name}\" chala diya. " + parts.joinToString(" ")
            }
        }


        // Settings management
        handleSettings(cmd, text)?.let { return it }

        // Greetings and small talk. In commandsOnly mode, skip canned greetings/small
        // talk (so conversation falls through to the cloud) BUT keep the briefing
        // command ("brief me") which is a real command, not chit-chat.
        if (commandsOnly) {
            if (cmd == "hey jarvis" || cmd == "hi jarvis" || cmd == "hello jarvis" ||
                cmd == "good morning jarvis" ||
                containsAny(cmd, "brief me", "status report", "full status", "systems check")) {
                return "REQUEST_BRIEFING"
            }
        } else {
            greeting(cmd)?.let { return it }
            smallTalk(cmd)?.let { return it }
        }

        // Info queries — formal JARVIS style
        if (containsAny(cmd, "what time", "current time", "time now") || cmd == "time") {
            return "The time is ${timeFormat().format(Date())}."
        }
        if (containsAny(cmd, "what date", "today's date", "what day is it", "current date", "what day")) {
            return "Today is ${dateFormat().format(Date())}."
        }
        if (containsAny(cmd, "battery", "charge left", "battery level", "battery percentage")) {
            val level = batteryLevel()
            return when {
                level <= 15 -> "Battery bahut kam hai — $level percent. Charger laga lo."
                level <= 30 -> "Battery abhi $level percent hai."
                else -> "Battery $level percent hai, sab stable hai."
            }
        }

        // Offline identity / connectivity (keep these off the cloud path)
        if (containsAny(cmd, "who are you", "what are you", "introduce yourself") ||
            (cmd == "jarvis" || cmd == "hey jarvis")) {
            return "Main Jarvis hoon — pehle offline, zarurat pade tab cloud."
        }
        if (containsAny(cmd, "are you online", "are you offline", "offline mode", "cloud mode")) {
            val online = try {
                com.jarvis.assistant.util.NetworkStatusManager(context).isOnline()
            } catch (_: Exception) { false }
            return if (online)
                "Network available hai. Device commands phir bhi pehle offline chalte hain."
            else
                "We are offline. Briefing, security, memory, and device control still work."
        }
        if (containsAny(cmd, "network status", "internet status", "wifi status", "am i connected") ||
            (containsAny(cmd, "network") && containsAny(cmd, "status", "check"))) {
            return try {
                val online = com.jarvis.assistant.util.NetworkStatusManager(context).isOnline()
                if (online) "Internet chal raha hai." else "Abhi koi network nahi hai."
            } catch (_: Exception) {
                "Unable to read network status."
            }
        }
        if (containsAny(cmd, "how much ram", "ram usage", "memory usage", "storage left", "free storage", "disk space")) {
            return try {
                val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val usedPct = if (mi.totalMem > 0L)
                    ((mi.totalMem - mi.availMem) * 100L / mi.totalMem).toInt() else 0
                val st = android.os.StatFs(android.os.Environment.getDataDirectory().path)
                val freeGb = st.availableBytes / (1024.0 * 1024.0 * 1024.0)
                "Memory roughly $usedPct percent in use. About ${"%.1f".format(freeGb)} GB storage free."
            } catch (_: Exception) {
                "Could not read memory or storage."
            }
        }

        // Math
        solveMath(cmd)?.let { return it }

        // Memory and notes
        // Long-term memory — "remember that I work at Google" / "remember my wifi password is X"
        if (cmd.startsWith("remember ") || cmd.startsWith("yaad rakh") || cmd.startsWith("yaad rakho")) {
            var note = text.substringAfter(" ").trim()
            if (note.lowercase().startsWith("that ")) note = note.substring(5).trim()
            if (note.isBlank()) return "Kya yaad rakhna hai tumhare liye?"
            memory.remember("last_note", note)
            memory.rememberFact(note)
            conversationContext.addMessage("Noted.", isUserInput = false)
            return "Theek hai, long-term memory me save kar diya."
        }
        if (containsAny(cmd, "what did i tell you", "what did you remember", "recall that", "recall my note", "what do you remember", "my memories", "yaad hai")) {
            val facts = memory.getFacts(8)
            val last = memory.recall("last_note")
            val reply = when {
                facts.isNotEmpty() -> "Mujhe yaad hai: " + facts.takeLast(5).joinToString("; ")
                last != null -> last
                else -> "You haven't asked me to remember anything yet."
            }
            conversationContext.addMessage(reply, isUserInput = false)
            return reply
        }
        if (containsAny(cmd, "forget that", "forget it", "clear memory", "forget everything")) {
            if (containsAny(cmd, "everything", "all")) {
                memory.clear()
                return "Saari long-term memories clear kar di."
            }
            memory.forget("last_note")
            return "Theek hai, wo note hata diya."
        }

        // Auto-learn routine summary
        if (containsAny(cmd, "my routine", "daily summary", "my habits", "meri routine", "mera routine")) {
            return autoLearn.getDailyRoutineSummary()
        }

        // Clock voice — direct execute
        if (containsAny(cmd, "open clock", "clock kholo", "show clock", "jarvis clock")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_clock", "alarm"))
        }
        if (containsAny(cmd, "start stopwatch", "stopwatch start", "stopwatch chalu", "open stopwatch", "stopwatch kholo")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("stopwatch", "start"))
        }
        if (containsAny(cmd, "open timer", "timer kholo", "show timer")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("open_clock", "timer"))
        }

        // Device commands (apps, calls, SMS, settings toggles, volume, media, alarm, timer)
        toDeviceCommand(cmd, text)?.let { command ->
            // PC connect needs the live service (for the socket server + speech pipeline),
            // which CommandExecutor doesn't have access to — handled via callback instead.
            if (command.action == "pc_connect") {
                return onPcConnectToggle?.invoke(command.target == "on")
                    ?: "PC connect isn't available right now."
            }
            // CommandExecutor records into AutoLearn centrally now (cloud + offline).
            return executor.execute(command)
        }


        // Real-time screen (Accessibility)
        if (containsAny(cmd, "read screen", "what's on my screen", "what is on my screen",
                "screen pe kya", "screen dikhao", "padho screen", "see my screen", "look at screen")) {
            return executor.execute(com.jarvis.assistant.model.AssistantCommand("read_screen"))
        }


        if (containsAny(cmd, "enable background listen", "background listen on", "always listen")) {
            com.jarvis.assistant.util.SettingsManager(context).setBackgroundListen(true)
            return "Background listening on. Main wake word sun rahi hoon."
        }
        if (containsAny(cmd, "disable background listen", "background listen off", "stop always listen")) {
            com.jarvis.assistant.util.SettingsManager(context).setBackgroundListen(false)
            return "Background listening off. Baat karne ke liye widget ya app kholo."
        }


        if (containsAny(cmd, "systems check", "system check", "status report", "full status")) {
            val bat = batteryLevel()
            val net = try {
                val n = com.jarvis.assistant.util.NetworkStatusManager(context)
                if (n.isOnline()) "online" else "offline"
            } catch (_: Exception) { "unknown" }
            return "Sab theek hai. Battery $bat percent, network $net."
        }

        // Help and identity — pure JARVIS
        if (containsAny(cmd, "who are you", "what are you", "your name")) {
            return "Main J.A.R.V.I.S. hoon — Just A Rather Very Intelligent System. " +
                   "Zyadatar kaam is device par hi hota hai, internet ki zarurat nahi."
        }
        
        if (containsAny(cmd, "what do you see", "what's in front", "whats in front", "describe scene", "analyze scene", "scan scene")) {
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.VisionActivity::class.java).apply {
                    putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_MODE, "scene")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Scene scan kar rahi hoon."
            } catch (_: Exception) { "Vision nahi khula." }
        }
        if (containsAny(cmd, "read text", "read the text", "ocr", "scan text")) {
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.VisionActivity::class.java).apply {
                    putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_MODE, "ocr")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Text padh rahi hoon."
            } catch (_: Exception) { "Text recognition nahi khula." }
        }
        if (containsAny(cmd, "detect faces", "how many faces", "face detection")) {
            return try {
                val i = android.content.Intent(context, com.jarvis.assistant.vision.VisionActivity::class.java).apply {
                    putExtra(com.jarvis.assistant.vision.VisionActivity.EXTRA_MODE, "faces")
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(i)
                "Chehre dhoondh rahi hoon."
            } catch (_: Exception) { "Face detection nahi khula." }
        }


        if (containsAny(cmd, "keep listening", "continue listening", "stay listening", "go on") || cmd == "continue") {
            return "Main sun rahi hoon, bolo."
        }

        if (containsAny(cmd, "what can you do", "help me", "list commands", "your capabilities", "voice commands") || cmd == "help") {
            return "Hey Jarvis bolne ke baad ye keh sakte ho — " +
                   "app kholo ya band karo, install uninstall, recents clear, " +
                   "call ya WhatsApp message, volume up down mute, gaana play pause next, " +
                   "flashlight wifi bluetooth, timer ya alarm laga do, " +
                   "screen pe kya hai, share screen, ye number save karo, " +
                   "WhatsApp pe kya miss hua, SMS photo ya mail search, " +
                   "meeting schedule karo, ye text likho, briefing, security report, " +
                   "home screen pe jao, screenshot lo, main kahan hoon, " +
                   "aur multi-step: Chrome kholo aur phir music chalao. " +
                   "Jawab ke baad bina Hey Jarvis bole bhi follow-up kar sakte ho."
        }

        // Auto-learn: proactively surface a learned habit before falling back to generic suggestions
        // (proactive — skipped in commandsOnly mode).
        if (!commandsOnly) autoLearn.suggestBasedOnLearning()?.let { return it }

        // On-device NLU (personal design) — structured command only
        try {
            val nluCmd = com.jarvis.assistant.ai.OnDeviceNlu(context).classify(text)
            if (nluCmd != null) {
                return executor.execute(nluCmd)
            }
        } catch (_: Exception) {}

        // Generic app opening: "[app name] kholna", "open app", etc.
        if (containsAny(cmd, "kholna", "open") && cmd.contains("app")) {
            // Extract app name and open it
            val appName = cmd
                .replace(Regex("(kholna|open|app|app ke liye)", RegexOption.IGNORE_CASE), "")
                .trim()
            if (appName.isNotEmpty() && appName != "karo") {
                return executor.execute(AssistantCommand("open_app", appName))
            }
            return "Kaun sa app kholun?"
        }


        // Smart suggestions (only if we should; proactive — skipped in commandsOnly mode)
        if (!commandsOnly && conversationContext.shouldSuggestAction()) {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            suggestions.generateSuggestion(
                hour,
                memory.recall("current_location"),
                conversationContext.getUserMood(),
                conversationContext.getRecentMessages()
            )?.let { return it }
        }

        return null
    }

    fun canHandleOffline(rawText: String): Boolean = handle(rawText) != null

    /** Called by the service once per successful response (offline or cloud) for the stats screen. */
    fun recordInteraction() = autoLearn.recordInteraction()

    /** Settings management — voice, colors, preferences, etc. */
    private fun handleSettings(cmd: String, original: String): String? = when {
        // Voice settings
        containsAny(cmd, "change voice", "set voice") -> {
            settings.setVoiceType("male")
            "Voice is set to male (JARVIS)."
        }

        containsAny(cmd, "voice speed", "speak faster", "speak slower") -> {
            val speed = when {
                "faster" in cmd || "speed up" in cmd -> { settings.setVoiceSpeed(1.5f); 1.5f }
                "slower" in cmd || "slow down" in cmd -> { settings.setVoiceSpeed(0.8f); 0.8f }
                else -> settings.getVoiceSpeed()
            }
            "Voice speed set to $speed."
        }

        // Arc Reactor color customization
        containsAny(cmd, "change color", "set color", "reactor color") -> {
            val color = when {
                "blue" in cmd -> { settings.setArcReactorColor("#00D4FF"); "blue" }
                "red" in cmd -> { settings.setArcReactorColor("#FF0066"); "red" }
                "green" in cmd -> { settings.setArcReactorColor("#00FF00"); "green" }
                "yellow" in cmd -> { settings.setArcReactorColor("#FFFF00"); "yellow" }
                "orange" in cmd -> { settings.setArcReactorColor("#FF8800"); "orange" }
                "purple" in cmd -> { settings.setArcReactorColor("#9900FF"); "purple" }
                else -> settings.getArcReactorColor()
            }
            "Arc reactor color changed to $color."
        }

        containsAny(cmd, "glow", "intensity", "brightness") -> {
            val intensity = when {
                "increase" in cmd || "brighter" in cmd -> { settings.setGlowIntensity(1.5f); 1.5f }
                "decrease" in cmd || "dimmer" in cmd -> { settings.setGlowIntensity(0.7f); 0.7f }
                else -> settings.getGlowIntensity()
            }
            "Glow intensity set to ${(intensity * 100).toInt()}%."
        }

        // Theme
        containsAny(cmd, "dark mode", "light mode", "change theme") -> {
            val theme = when {
                "dark" in cmd -> { settings.setTheme("dark"); "dark" }
                "light" in cmd -> { settings.setTheme("light"); "light" }
                else -> settings.getTheme()
            }
            "Theme changed to $theme."
        }

        // User name
        cmd.startsWith("my name is ") -> {
            val name = original.substringAfter("is ").trim()
            settings.setUserName(name)
            conversationContext.addUserPreference("name", name)
            "Nice to meet you, $name."
        }

        // Suggestions toggle
        containsAny(cmd, "disable suggestions", "turn off suggestions") -> {
            settings.setSmartSuggestionsEnabled(false)
            "Smart suggestions disabled."
        }
        containsAny(cmd, "enable suggestions", "turn on suggestions") -> {
            settings.setSmartSuggestionsEnabled(true)
            "Smart suggestions enabled."
        }

        // Show current settings
        containsAny(cmd, "show settings", "what are my settings", "settings") -> {
            val userName = settings.getUserName()
            val voiceType = settings.getVoiceType()
            val voiceSpeed = settings.getVoiceSpeed()
            val color = settings.getArcReactorColor()
            val suggestionsOn = if (settings.getSmartSuggestionsEnabled()) "on" else "off"
            "Settings: User is $userName, voice is $voiceType at $voiceSpeed speed, " +
                    "reactor color is $color, suggestions are $suggestionsOn."
        }

        else -> null
    }

    /** General chatting and small talk — warm, close-companion personality (matches the cloud brain). */
    private fun smallTalk(cmd: String): String? = when {
        // Dry, understated wit (not slapstick)
        containsAny(cmd, "tell me a joke", "make me laugh", "tell a joke", "joke") -> {
            listOf(
                "Why don't scientists trust atoms? Because they make up everything!",
                "Why did the robot go on holiday? It needed to recharge.",
                "I told my computer I needed a break — now it won't stop sending me KitKat ads.",
                "What did the zero say to the eight? Nice belt!"
            ).random()
        }

        // Interesting facts, still formal
        containsAny(cmd, "tell me a fact", "interesting fact", "fact", "did you know") -> {
            listOf(
                "Did you know? Honey never spoils — archaeologists found edible honey in ancient Egyptian tombs!",
                "Octopuses have three hearts, and two of them stop beating when they swim.",
                "A group of flamingos is called a flamboyance. How fitting!",
                "Bananas are actually berries, but strawberries aren't. Nature is weird like that."
            ).random()
        }

        containsAny(cmd, "how am i feeling", "what's my mood", "my mood") -> {
            "Lagta hai aaj tum ${conversationContext.getUserMood()} ho — batao, sab theek hai?"
        }

        containsAny(cmd, "what did we talk about", "what have we discussed", "recap") -> {
            val recent = conversationContext.getRecentMessages(3)
                .filter { !it.isUserInput }
                .map { it.text }
            if (recent.isEmpty()) "Abhi tak toh khaas baat nahi hui — batao, kya discuss karein?"
            else "Humne baat ki thi: ${recent.joinToString("; ")}"
        }

        else -> null
    }

    private fun greeting(cmd: String): String? = when {
        cmd == "hey jarvis" || cmd == "hi jarvis" || cmd == "hello jarvis" ||
        cmd == "good morning jarvis" ||
        containsAny(cmd, "brief me", "status report", "full status", "systems check") ->
            "REQUEST_BRIEFING"

        cmd == "hi" || cmd == "hello" || cmd == "hey" || cmd == "yo" ||
        cmd == "jarvis" || containsAny(cmd, "are you there", "you there", "namaste", "namaskar") ->
            listOf(
                "Yes? I'm listening.",
                "Hey! What can I do for you?",
                "I'm here — what's up?",
                "Yes? How can I help?",
                "Hi! Ready when you are."
            ).random()
        containsAny(cmd, "good morning") -> {
            val name = settings.getUserName().ifBlank { "there" }
            "Good morning, $name! It's ${timeFormat().format(Date())}, and my battery is at ${batteryLevel()} percent. " +
                    "What's on the plan today?"
        }
        containsAny(cmd, "good evening") ->
            "Good evening. How may I assist you?"
        containsAny(cmd, "good night") ->
            "Good night. Rest well. I'll keep systems on standby."
        containsAny(cmd, "thank you", "thanks", "thankyou") ->
            listOf("You're welcome.", "Of course.", "Anytime.").random()
        containsAny(cmd, "how are you", "status", "system status", "all systems") ->
            "All systems are nominal. Running at full capacity."
        containsAny(cmd, "goodbye", "bye jarvis", "see you", "shut down", "power down") ->
            "Standing by. Call when you need me."
        else -> null
    }

    private fun toDeviceCommand(cmd: String, original: String): AssistantCommand? {
        // Call — Hindi word order first: "ashu ko call karo", "priya ko call lagao",
        // "priya ko phone karo" ("phone" is safe as a verb ONLY here, because the
        // "ko ... karo" sentence structure makes the verb usage unambiguous).
        // Checked BEFORE the English pattern below, because "ashu ko call karo" also
        // contains "call karo" — matching English-first would wrongly capture "karo"
        // as the contact name instead of "ashu".
        Regex("""(.+?)\s+ko\s+(?:call|phone)\s*(?:karo|kar do|lagao|milao)?\s*$""").find(cmd)?.let { m ->
            return AssistantCommand("call", extractTail(original, m.groupValues[1], fromStart = true))
        }

        // Call — English order: "call X", "please call X", "dial X", "ring X".
        // NOTE: "phone" is deliberately NOT included as a trigger here. In casual
        // Hindi-English speech "phone" is overwhelmingly used as a NOUN ("mujhe
        // phone lena hai" = "I need to buy a phone"), not a verb. Matching it
        // generically caused false positives like treating "sabse best kona h"
        // as a contact name. "call"/"dial"/"ring" don't have this ambiguity.
        Regex("""\b(?:call|dial|ring)\s+(.+)""").find(cmd)?.let { m ->
            val target = extractTail(original, m.groupValues[1])
            // Extra guard: if what follows "call" looks like a question/recommendation
            // rather than a name (contains comparison/help words), don't treat it as
            // a contact — let it fall through to other handlers instead.
            val looksLikeQuestion = containsAny(
                target.lowercase(Locale.getDefault()),
                "best", "sabse", "which", "kaunsa", "kaun sa", "suggest", "recommend", "compare", "acha"
            )
            if (!looksLikeQuestion) {
                return AssistantCommand("call", target)
            }
        }



        // Natural: "message Mom I'm late" / "text Dad that I'll call"
        Regex("""(?i)(?:message|text|sms)\s+(.+?)\s+(?:that\s+|i(?:'|’)m\s+|i am\s+|ki\s+)(.+)""").find(cmd)?.let { m ->
            val target = m.groupValues[1].trim()
            val msg = m.groupValues[2].trim()
            if (target.length in 2..40 && msg.length >= 2) {
                return AssistantCommand("whatsapp_message", target, msg)
            }
        }
        Regex("""(?i)(?:whatsapp|wa)\s+(.+?)\s+(.+)""").find(cmd)?.let { m ->
            val target = m.groupValues[1].trim()
            val msg = m.groupValues[2].trim()
            if (!msg.startsWith("pe") && target.length in 2..40 && msg.length >= 2 &&
                !containsAny(msg, "open", "call", "video")
            ) {
                return AssistantCommand("whatsapp_message", target, msg)
            }
        }

        // WhatsApp — "whatsapp pe NAME ko sms kro MESSAGE"
        Regex("""whatsapp\s*(?:pe|par)?\s+(.+?)\s+ko\s+(?:sms|message|msg|text)?\s*(?:karo|kro|kar do|bhejo|bhej do|bhejna)?\s+(.+)""")
            .find(cmd)?.let { m ->
                val target = original.substring(m.groups[1]!!.range).trim()
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty())
                    return AssistantCommand("whatsapp_message", target, msg)
            }

        // WhatsApp — "NAME ko whatsapp pe sms kro MESSAGE"
        Regex("""(.+?)\s+ko\s+whatsapp\s*(?:pe|par)?\s*(?:sms|message|msg|text)?\s*(?:karo|kro|kar do|bhejo)?\s*(?:ki|saying|bolna|bolo)?\s*(.+)""")
            .find(cmd)?.let { m ->
                val target = original.substring(m.groups[1]!!.range).trim()
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty())
                    return AssistantCommand("whatsapp_message", target, msg)
            }

        // WhatsApp — English
        Regex("""(?:send\s+)?whatsapp\s+(?:to\s+)?(.+?)\s+saying\s+(.+)""").find(cmd)?.let { m ->
            val target = original.substring(m.groups[1]!!.range).trim()
            return AssistantCommand("whatsapp_message", target, m.groupValues[2].trim())
        }
        Regex("""(?:message|send)\s+(.+?)\s+on\s+whatsapp\s+saying\s+(.+)""").find(cmd)?.let { m ->
            val target = original.substring(m.groups[1]!!.range).trim()
            return AssistantCommand("whatsapp_message", target, m.groupValues[2].trim())
        }


        // Telegram — "telegram pe NAME ko sms kro MESSAGE"
        Regex("""telegram\s*(?:pe|par)?\s+(.+?)\s+ko\s+(?:sms|message|msg|text)?\s*(?:karo|kro|kar do|bhejo|bhej do|bhejna)?\s+(.+)""")
            .find(cmd)?.let { m ->
                val target = original.substring(m.groups[1]!!.range).trim()
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty())
                    return AssistantCommand("telegram_message", target, msg)
            }

        // Telegram — "NAME ko telegram pe sms kro MESSAGE"
        Regex("""(.+?)\s+ko\s+telegram\s*(?:pe|par)?\s*(?:sms|message|msg|text)?\s*(?:karo|kro|kar do|bhejo)?\s*(?:ki|saying|bolna|bolo)?\s*(.+)""")
            .find(cmd)?.let { m ->
                val target = original.substring(m.groups[1]!!.range).trim()
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty())
                    return AssistantCommand("telegram_message", target, msg)
            }

        // Telegram — English
        Regex("""(?:send\s+)?telegram\s+(?:to\s+)?(.+?)\s+saying\s+(.+)""").find(cmd)?.let { m ->
            val target = original.substring(m.groups[1]!!.range).trim()
            return AssistantCommand("telegram_message", target, m.groupValues[2].trim())
        }
        Regex("""(?:message|send)\s+(.+?)\s+on\s+telegram\s+saying\s+(.+)""").find(cmd)?.let { m ->
            val target = original.substring(m.groups[1]!!.range).trim()
            return AssistantCommand("telegram_message", target, m.groupValues[2].trim())
        }


        // Message/SMS — Hindi word order first, same reasoning as above.
        Regex("""(.+?)\s+ko\s+(?:message|text|sms)\s*(?:karo|kar do|bhejo|karna)?\s*$""").find(cmd)?.let { m ->
            return AssistantCommand("send_sms", extractTail(original, m.groupValues[1], fromStart = true), null)
        }

        // Message/SMS — English order
        Regex("""\b(?:message|text|sms)\s+(.+)""").find(cmd)?.let { m ->
            val body = extractTail(original, m.groupValues[1])
            val target = body.substringBefore(" saying ").trim()
            val message = if (" saying " in body) body.substringAfter(" saying ").trim() else null
            return AssistantCommand("send_sms", target, message)
        }

        return when {
        containsAny(cmd, "open camera", "camera kholo", "camera on karo") -> AssistantCommand("open_app", "Camera")
        containsAny(cmd, "open gallery", "open photos", "gallery kholo") -> AssistantCommand("open_app", "Gallery")
        containsAny(cmd, "open chrome", "open browser", "browser kholo") -> AssistantCommand("open_app", "Chrome")
        containsAny(cmd, "open youtube", "youtube kholo") -> AssistantCommand("open_app", "YouTube")
        containsAny(cmd, "open whatsapp business", "whatsapp business kholo", "wa business", "business whatsapp") -> AssistantCommand("open_app", "WhatsApp Business")
        containsAny(cmd, "open whatsapp", "whatsapp kholo") -> AssistantCommand("open_app", "WhatsApp")
        containsAny(cmd, "open telegram", "telegram kholo") -> AssistantCommand("open_app", "Telegram")
        containsAny(cmd, "open settings", "settings kholo") -> AssistantCommand("open_app", "Settings")
        containsAny(cmd, "open maps", "maps kholo") -> AssistantCommand("open_app", "Maps")

        containsAny(cmd, "flashlight on", "torch on", "flashlight jalao", "torch jalao") ->
            AssistantCommand("toggle_setting", "flashlight")
        containsAny(cmd, "flashlight off", "torch off", "flashlight band", "torch band") ->
            AssistantCommand("toggle_setting", "flashlight")
        containsAny(cmd, "flashlight", "torch") -> AssistantCommand("toggle_setting", "flashlight")
        containsAny(cmd, "wifi", "wi-fi", "wi fi") -> AssistantCommand("toggle_setting", "wifi")
        containsAny(cmd, "bluetooth") -> AssistantCommand("toggle_setting", "bluetooth")
        containsAny(cmd, "airplane mode", "flight mode") -> AssistantCommand("toggle_setting", "airplane_mode")

        // Volume control (English + Hindi)
        containsAny(cmd, "volume up", "increase volume", "awaaz badhao", "volume badhao") ->
            AssistantCommand("set_volume", "up")
        containsAny(cmd, "volume down", "decrease volume", "awaaz kam karo", "volume kam karo") ->
            AssistantCommand("set_volume", "down")
        containsWord(cmd, "mute") || containsAny(cmd, "silent karo", "awaaz band karo") ->
            AssistantCommand("set_volume", "mute")
        containsAny(cmd, "full volume", "max volume", "volume full") ->
            AssistantCommand("set_volume", "max")

        // Music control (English + Hindi)
        containsAny(cmd, "resume music", "resume song", "continue music") ->
            AssistantCommand("media_control", "play")
        containsAny(cmd, "pause music", "pause song", "gaana roko", "gaana ruko") ->
            AssistantCommand("media_control", "pause")
        containsAny(cmd, "next song", "skip song", "agla gaana", "next track") ->
            AssistantCommand("media_control", "next")
        containsAny(cmd, "previous song", "last song", "pichla gaana", "previous track") ->
            AssistantCommand("media_control", "previous")
        containsAny(cmd, "stop music", "gaana band karo") ->
            AssistantCommand("media_control", "stop")
        containsAny(cmd, "play on spotify", "spotify pe", "spotify par") -> {
            val q = original
                .replace(Regex("(?i)play on spotify|spotify pe|spotify par|on spotify"), "")
                .replace(Regex("(?i)\b(play|chalao|chala|karo)\b"), "")
                .trim()
            AssistantCommand("play_media", q.ifBlank { null }, "spotify")
        }
        containsAny(cmd, "play on youtube music", "youtube music pe", "yt music") -> {
            val q = original
                .replace(Regex("(?i)play on youtube music|youtube music pe|yt music|on youtube music"), "")
                .replace(Regex("(?i)\b(play|chalao|chala|karo)\b"), "")
                .trim()
            AssistantCommand("play_media", q.ifBlank { null }, "youtube music")
        }
        containsAny(cmd, "play on youtube", "youtube pe", "youtube par") -> {
            val q = original
                .replace(Regex("(?i)play on youtube|youtube pe|youtube par|on youtube"), "")
                .replace(Regex("(?i)\b(chalao|chala|karo|play)\b"), "")
                .trim()
            AssistantCommand("play_media", q.ifBlank { null }, "youtube")
        }
        containsAny(cmd, "play music", "play song", "gaana chalao", "gana chalao") ||
            (cmd.startsWith("play ") && "store" !in cmd && "playlist" !in cmd) -> {
            val q = when {
                cmd.startsWith("play song") -> original.substringAfter("play song").trim()
                cmd.startsWith("play music") -> original.substringAfter("play music").trim()
                "gaana chalao" in cmd || "gana chalao" in cmd ->
                    original.replace(Regex("(?i)gaana? chalao?"), "").trim()
                cmd.startsWith("play ") -> original.substringAfter("play ").trim()
                else -> ""
            }.removePrefix("the ").trim()
            val lower = q.lowercase()
            val song: String
            val app: String?
            when {
                " on spotify" in lower -> {
                    song = q.substring(0, lower.indexOf(" on spotify")).trim()
                    app = "spotify"
                }
                " on youtube music" in lower -> {
                    song = q.substring(0, lower.indexOf(" on youtube music")).trim()
                    app = "youtube music"
                }
                " on yt music" in lower -> {
                    song = q.substring(0, lower.indexOf(" on yt music")).trim()
                    app = "youtube music"
                }
                " on youtube" in lower -> {
                    song = q.substring(0, lower.indexOf(" on youtube")).trim()
                    app = "youtube"
                }
                else -> {
                    song = q
                    app = null
                }
            }

            if (song.isBlank()) AssistantCommand("media_control", "play")
            else AssistantCommand("play_media", song, app)
        }

        containsAny(cmd, "open clock", "clock kholo", "show clock") ->
            AssistantCommand("open_clock", "alarm")
        containsAny(cmd, "start stopwatch", "stopwatch start", "stop watch start", "stopwatch chalu") ->
            AssistantCommand("stopwatch", "start")
        containsAny(cmd, "open stopwatch", "stopwatch kholo") ->
            AssistantCommand("open_clock", "stopwatch")
        containsAny(cmd, "open timer", "timer kholo") ->
            AssistantCommand("open_clock", "timer")

        containsAny(cmd, "set alarm", "wake me up", "alarm laga", "alarm set karo") -> {
            // "alarm for 5 minutes" is really a timer
            val mins = Regex("""(\d+)\s*(min|minute|minutes|m)\b""").find(cmd)
            if (mins != null) {
                val sec = (mins.groupValues[1].toIntOrNull() ?: 0) * 60
                if (sec > 0) AssistantCommand("set_timer", sec.toString())
                else AssistantCommand("set_alarm", extractTime(cmd))
            } else {
                AssistantCommand("set_alarm", extractTime(cmd))
            }
        }

        // Timer — "set a timer for 5 minutes" / "5 minute ka timer laga do"
        Regex("""(?i)(?:set\s+a?\s*)?(\d+)\s*(minute|minutes|min|mins|second|seconds|sec|secs)\s*timer""").find(cmd) != null -> {
            val m = Regex("""(?i)(?:set\s+a?\s*)?(\d+)\s*(minute|minutes|min|mins|second|seconds|sec|secs)\s*timer""").find(cmd)!!
            val n = m.groupValues[1].toIntOrNull() ?: 0
            val unit = m.groupValues[2].lowercase()
            val sec = if (unit.startsWith("sec")) n else n * 60
            if (sec > 0) AssistantCommand("set_timer", sec.toString())
            else AssistantCommand("set_timer", extractDurationSeconds(cmd)?.toString())
        }
        Regex("""(?i)timer\s+(?:for\s+)?(\d+)\s*(minute|minutes|min|mins|hour|hours|hr|hrs)?""").find(cmd) != null -> {
            val m = Regex("""(?i)timer\s+(?:for\s+)?(\d+)\s*(minute|minutes|min|mins|hour|hours|hr|hrs)?""").find(cmd)!!
            val n = m.groupValues[1].toIntOrNull() ?: 0
            val unit = m.groupValues[2].lowercase()
            val sec = when {
                unit.startsWith("hour") || unit.startsWith("hr") -> n * 3600
                unit.isBlank() || unit.startsWith("min") -> n * 60
                else -> n * 60
            }
            if (sec > 0) AssistantCommand("set_timer", sec.toString())
            else AssistantCommand("set_timer", extractDurationSeconds(cmd)?.toString())
        }
        containsAny(cmd, "set a timer", "set timer", "start timer", "timer laga") ->
            AssistantCommand("set_timer", extractDurationSeconds(cmd)?.toString())

        // Phase 4 — Vision: OCR / object detection / face detection
        containsAny(cmd, "read this text", "read the text", "scan text", "ocr", "text padho") ->
            AssistantCommand("open_vision", "ocr")
        containsAny(cmd, "what do you see", "detect object", "identify object", "objects pehchano") ->
            AssistantCommand("open_vision", "objects")
        containsAny(cmd, "how many faces", "detect face", "recognize face", "face pehchano") ->
            AssistantCommand("open_vision", "faces")
        containsAny(cmd, "open camera vision", "open vision", "vision mode") ->
            AssistantCommand("open_vision", "ocr")

        // Armor archive — Mark I–XLII
        containsAny(cmd, "unlock my phone", "unlock phone", "phone unlock karo",
            "phone unlock kro", "unlock kar do", "phone kholo") -> {
            AssistantCommand("unlock_phone")
        }

        containsAny(cmd, "show mark", "mark dikhao", "armor mark", "suit mark",
            "show armor", "armor dikhao", "suit dikhao", "iron man mark",
            "silver centurion", "mark 33", "mark 42", "heartbreaker", "starboost") ->
            AssistantCommand("reply", null, "Armor archive was removed.")

        // Phase 5 — Web search
        containsAny(cmd, "search for", "search the web", "web search", "search online", "google search") ||
            cmd.startsWith("search for ") || cmd.startsWith("google ") || cmd.startsWith("search ") -> {
            val q = when {
                "search for" in cmd -> original.substringAfter("search for").trim()
                "google search" in cmd -> original.substringAfter("google search").trim()
                "web search" in cmd -> original.substringAfter("web search").trim()
                "search the web" in cmd -> original.substringAfter("search the web").trim()
                "search online" in cmd -> original.substringAfter("search online").trim()
                cmd.startsWith("google ") -> original.substringAfter("google ").trim()
                cmd.startsWith("search ") -> original.substringAfter("search ").trim()
                else -> original.substringAfter(" ").trim()
            }.trim()
            AssistantCommand("web_search", q.ifBlank { null })
        }

        // Phase 5 — App lock by voice
        cmd.startsWith("set my pin to ") || cmd.startsWith("set pin to ") ->
            AssistantCommand("set_pin", cmd.substringAfterLast(" ").trim())
        cmd.startsWith("lock ") ->
            AssistantCommand("lock_app", original.substringAfter(" ").trim())
        cmd.startsWith("unlock ") ->
            AssistantCommand("unlock_app", original.substringAfter(" ").trim())

        // Phase 5 — PC connect
        containsAny(cmd, "connect to pc", "connect pc", "pc se connect", "start pc bridge") ->
            AssistantCommand("pc_connect", "on")
        containsAny(cmd, "disconnect pc", "stop pc bridge", "pc disconnect") ->
            AssistantCommand("pc_connect", "off")

        // Call — "call X", "please call X", "phone X", "dial X" (English order)
        // (matched earlier, before this when — see top of function)

        // Recent apps
        containsAny(
            cmd,
            "clear recent", "clear recents", "close recent", "close recents",
            "recent apps close", "recent apps clear", "clear recent apps",
            "close recent apps", "recents clear", "recents band",
            "recent band karo", "recent clear karo", "recent apps band"
        ) -> AssistantCommand("clear_recents")

        // Close / kill app
        containsAny(cmd, "close all apps", "close everything", "band karo sab", "sab apps band") ->
            AssistantCommand("close_app", "all")
        cmd.startsWith("close ") ->
            AssistantCommand("close_app", original.substringAfter(" ").trim())
        cmd.startsWith("kill ") ->
            AssistantCommand("close_app", original.substringAfter(" ").trim())
        containsAny(cmd, "band karo", "band kar do") && !cmd.contains("alarm") -> {
            val target = original.replace(Regex("(?i)(band karo|band kar do)"), "").trim()
            AssistantCommand("close_app", target.ifBlank { "all" })
        }

        // Uninstall / delete app
        containsAny(cmd, "uninstall", "delete app", "remove app", "app delete", "app hatao", "uninstall karo") -> {
            val cleaned = original
                .replace(Regex("""(?i)(please\s+)?(uninstall|delete app|remove app|app delete|app hatao|uninstall karo|delete|remove)"""), " ")
                .replace(Regex("""(?i)\bapp\b"""), " ")
                .trim()
            AssistantCommand("uninstall_app", cleaned.ifBlank { null })
        }
        cmd.startsWith("uninstall ") ->
            AssistantCommand("uninstall_app", original.substringAfter(" ").trim())

        // Install from Play Store
        containsAny(cmd, "install", "play store", "download app", "install karo", "app install") -> {
            val cleaned = original
                .replace(Regex("""(?i)(please\s+)?(install|download|get)\s+(the\s+)?(app\s+)?"""), " ")
                .replace(Regex("""(?i)(from\s+)?(the\s+)?play\s*store"""), " ")
                .replace(Regex("""(?i)install karo|download karo|app install"""), " ")
                .trim()
            AssistantCommand("install_app", cleaned.ifBlank { null })
        }
        cmd.startsWith("install ") ->
            AssistantCommand("install_app", original.substringAfter(" ").trim())

        // Hindi word order: SpeechNormalizer turns "instagram kholo" / "paytm khol do"
        // into "<app> open", which the "open " prefix check below never matched — so
        // Hinglish app commands fell through to the cloud. Resolve them locally instead:
        // the executor fuzzy-matches the name against installed app labels.
        cmd.endsWith(" open") && !cmd.startsWith("open ") -> {
            val name = original.trim().split(Regex("\\s+")).dropLast(1).joinToString(" ").trim()
            if (name.isNotBlank() && name.split(" ").size <= 4) {
                AssistantCommand("open_app", name)
            } else null
        }

        cmd.startsWith("open ") -> AssistantCommand("open_app", original.substringAfter(" ").trim())
        cmd.startsWith("launch ") -> AssistantCommand("open_app", original.substringAfter(" ").trim())
        cmd.startsWith("start ") -> AssistantCommand("open_app", original.substringAfter(" ").trim())

        else -> null
        }
    }

    /**
     * Pulls the matching span back out of the original (non-lowercased) text so contact
     * names keep their real casing, instead of using the lowercased match directly.
     * [fromStart] = true means the captured group was the leading part of the phrase
     * (Hindi "X ko call karo" order); false means it was the trailing part ("call X").
     */
    private fun extractTail(original: String, matchedLower: String, fromStart: Boolean = false): String {
        val words = matchedLower.trim().split(Regex("\\s+")).size
        val originalWords = original.trim().split(Regex("\\s+"))
        if (words <= 0 || words > originalWords.size) return matchedLower.trim()
        return if (fromStart) {
            originalWords.take(words).joinToString(" ").trim()
        } else {
            originalWords.takeLast(words).joinToString(" ").trim()
        }
    }

    /** Extracts "HH:mm" from phrases like "set alarm for 7:30", "alarm at 7 am", "alarm for 6". */
    private fun extractTime(cmd: String): String? {
        val hm = Regex("""(\d{1,2}):(\d{2})""").find(cmd)
        if (hm != null) {
            var h = hm.groupValues[1].toInt()
            val m = hm.groupValues[2].toInt()
            if (Regex("""\bpm\b""").containsMatchIn(cmd) && h < 12) h += 12
            if (Regex("""\bam\b""").containsMatchIn(cmd) && h == 12) h = 0
            return String.format(Locale.US, "%02d:%02d", h.coerceIn(0, 23), m.coerceIn(0, 59))
        }
        val hourOnly = Regex("""\b(\d{1,2})\s*(am|pm)?\b""").find(cmd) ?: return null
        var h = hourOnly.groupValues[1].toIntOrNull() ?: return null
        val suffix = hourOnly.groupValues[2]
        if (suffix == "pm" && h < 12) h += 12
        if (suffix == "am" && h == 12) h = 0
        return String.format(Locale.US, "%02d:00", h.coerceIn(0, 23))
    }

    /** Extracts a duration in seconds from phrases like "5 minutes", "30 seconds", "1 hour". */
    private fun extractDurationSeconds(cmd: String): Int? {
        var total = 0
        var found = false
        Regex("""(\d+)\s*hour""").find(cmd)?.let { total += it.groupValues[1].toInt() * 3600; found = true }
        Regex("""(\d+)\s*min""").find(cmd)?.let { total += it.groupValues[1].toInt() * 60; found = true }
        Regex("""(\d+)\s*sec""").find(cmd)?.let { total += it.groupValues[1].toInt(); found = true }
        return if (found) total else null
    }

    private fun batteryLevel(): Int {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun solveMath(cmd: String): String? {
        val regex = Regex(
            "(-?\\d+(?:\\.\\d+)?)\\s*(plus|minus|times|multiplied by|divided by|\\+|-|\\*|x|/)\\s*(-?\\d+(?:\\.\\d+)?)"
        )
        val match = regex.find(cmd) ?: return null
        val (aStr, op, bStr) = match.destructured
        val a = aStr.toDoubleOrNull() ?: return null
        val b = bStr.toDoubleOrNull() ?: return null

        val result = when (op) {
            "plus", "+" -> a + b
            "minus", "-" -> a - b
            "times", "multiplied by", "*", "x" -> a * b
            "divided by", "/" -> if (b != 0.0) a / b else return "Zero se divide nahi kar sakte."
            else -> return null
        }
        val formatted = if (result == result.toLong().toDouble()) result.toLong().toString() else result.toString()
        return "Nateeja: $formatted."
    }

    private fun timeFormat() = SimpleDateFormat("hh:mm a", Locale.getDefault())
    private fun dateFormat() = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault())

    private fun containsAny(text: String, vararg needles: String) = needles.any { text.contains(it) }

    /** Whole-word match, so short words like "mute" don't false-positive inside "commute". */
    private fun containsWord(text: String, word: String) =
        Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text)

    private fun extractReplyMessage(text: String): String {
        val t = text.trim()
        val patterns = listOf(
            Regex("(?i).*\\b(?:reply|jawab)\\s+(?:bol\\s*do|kar\\s*do|bhej\\s*do|kardo|send\\s*karo|likh\\s*do)\\s*(?:ki|ke|that)?\\s*(.+)"),
            Regex("(?i).*\\busko\\s+(?:reply|jawab)\\s+(?:karo|kar\\s*do|bhej\\s*do)\\s*(?:ki|ke|that)?\\s*(.+)"),
            Regex("(?i)^\\s*reply\\s+(?:to\\s+\\S+\\s+)?(.+)")
        )
        for (p in patterns) {
            val m = p.find(t)
            if (m != null) {
                val msg = m.groupValues[1].trim().trim('"', '\'')
                if (msg.isNotBlank()) return msg
            }
        }
        val cleaned = t.replace(Regex("(?i)^(?:please\\s+)?(?:usko\\s+)?(?:reply|jawab)\\s*(?:bol\\s*do|kar\\s*do|bhej\\s*do|kardo|send\\s*karo)?\\s*(?:ki|ke|that)?\\s*"), "").trim()
        return cleaned.trim('"', '\'')
    }
}
