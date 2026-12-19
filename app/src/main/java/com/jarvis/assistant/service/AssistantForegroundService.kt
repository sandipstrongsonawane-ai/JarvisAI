package com.jarvis.assistant.service

import com.jarvis.assistant.BuildConfig

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.ai.GeminiClient
import com.jarvis.assistant.brain.BrainState
import com.jarvis.assistant.brain.OfflineBrain
import com.jarvis.assistant.executor.CommandExecutor
import com.jarvis.assistant.network.PcBridgeServer
import com.jarvis.assistant.util.FileFinder
import com.jarvis.assistant.util.LocationHelper
import com.jarvis.assistant.util.NetworkStatusManager
import com.jarvis.assistant.util.WeatherClient
import com.jarvis.assistant.util.PersistentMemory
import com.jarvis.assistant.util.SettingsManager
import java.util.Locale
import com.jarvis.assistant.voice.SpeechToText
import com.jarvis.assistant.voice.TextToSpeechHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.jarvis.assistant.agent.AgentLoop
import kotlinx.coroutines.withContext
import java.util.Calendar
import com.jarvis.assistant.ai.JarvisLlmClient
import com.jarvis.assistant.model.ActionType

/**
 * Always-alive foreground service. Wake-word detection (Porcupine) should call
 * startListeningCycle() on wake, rather than this service polling continuously —
 * continuous SpeechRecognizer usage will drain battery fast and Android will kill it.
 *
 * Command routing: Gemini is the brain when a key is set (chat + phone control, Groq as
 * same-persona fallback); OfflineBrain still answers locally when there is no key/network.
 * OfflineBrain tries to answer locally (app
 * control, settings, time/date/battery, math, notes, small talk — all on-device).
 * Gemini is only ever contacted when the offline brain doesn't recognize the
 * command AND NetworkStatusManager confirms there's an actual internet path.
 */
class AssistantForegroundService : Service() {

    private lateinit var stt: SpeechToText
    private lateinit var clapDetector: com.jarvis.assistant.voice.ClapDetector
    private var callAnnouncer: com.jarvis.assistant.util.IncomingCallAnnouncer? = null
    private lateinit var tts: TextToSpeechHelper
    private lateinit var executor: CommandExecutor
    private lateinit var gemini: GeminiClient
    private lateinit var offlineBrain: OfflineBrain
    private lateinit var networkStatus: NetworkStatusManager
    private lateinit var weatherClient: WeatherClient
    private lateinit var locationHelper: LocationHelper
    private lateinit var pcBridge: PcBridgeServer
    private lateinit var voiceAuth: com.jarvis.assistant.voice.VoiceAuthManager
    private lateinit var porcupine: com.jarvis.assistant.voice.PorcupineWakeWord
    private var openWake: com.jarvis.assistant.voice.OpenWakeWordEngine? = null
    private var voiceSessionVerified = false
    private val scope = CoroutineScope(Dispatchers.Main)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var proactive: com.jarvis.assistant.util.ProactiveAlertManager? = null
    private var lastLearnSuggestMs = 0L
    @Volatile private var translateMode = false
    private var translateTarget: String? = null
    @Volatile private var pendingChargingAskMs = 0L
    private val alertedLimits = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var powerReceiver: android.content.BroadcastReceiver? = null
    private val proactiveTick = object : Runnable {
        override fun run() {
            proactive?.tick()
            maybeSpeakLearnedSuggestion()
            checkGeoFences()
            checkAppLimits()
            mainHandler.postDelayed(this, 5 * 60_000L)
        }
    }

    /**
     * AutoLearn suggestion — every ~6h, if a learned habit matches the current
     * hour/day ("you usually open Instagram at 9 AM"), Gemini phrases it as one
     * warm Hindi line and Jarvis says it. Silent when offline / asleep / no data.
     */
    private fun maybeSpeakLearnedSuggestion() {
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (sm.getAsleep() || !sm.getProactiveAlertsEnabled()) return
        val now = System.currentTimeMillis()
        if (now - lastLearnSuggestMs < 6 * 60 * 60 * 1000L) return
        val suggestion = try {
            com.jarvis.assistant.util.AutoLearnEngine(this).suggestBasedOnLearning()
        } catch (_: Exception) { null } ?: return
        lastLearnSuggestMs = now
        scope.launch {
            val line = try {
                gemini.quickSituationalReply(
                    "A learned habit of the user just matched the current time: \"$suggestion\". " +
                    "Gently offer it as a suggestion in natural spoken Hindi, max 12 words, " +
                    "like a caring friend. No 'sir', no urgency."
                )
            } catch (_: Exception) { null }
            val text = line?.takeIf { it.isNotBlank() } ?: return@launch
            if (!com.jarvis.assistant.util.SettingsManager(this@AssistantForegroundService).getAsleep()) {
                try { tts.speak(text) } catch (_: Exception) {}
            }
        }
    }

    var listener: AssistantListener? = null
    private var lastListenCycleMs = 0L
    @Volatile private var listenCycleRunning = false
    @Volatile private var listenCycleId: Long = 0L
    @Volatile private var voskDisabledUntilMs: Long = 0L
    @Volatile private var lastTtsEndedAtMs: Long = 0L
    @Volatile private var lastSpokenForEcho: String = ""
    @Volatile private var isSpeakingNow: Boolean = false

    interface AssistantListener {
        fun onStateChanged(state: BrainState)
        fun onTranscript(text: String)
        fun onResponse(text: String, fromCloud: Boolean)
    }

    companion object {
        const val CHANNEL_ID = "jarvis_channel"
        const val NOTIF_ID = 101

        /** First run after the Gemini key is saved: greet once, then open the mic. */
        const val ACTION_ONBOARD_START = "com.jarvis.assistant.action.ONBOARD_START"
    }

    override fun onCreate() {
        super.onCreate()
        stt = SpeechToText(this)
        // Hard stop any residual continuous STT from previous process death
        try { stt.stopContinuous() } catch (_: Exception) {}
        clapDetector = com.jarvis.assistant.voice.ClapDetector()
        val smBoot = com.jarvis.assistant.util.SettingsManager(this)
        // Mic must NOT open until clap / Porcupine wake / explicit Listen button.
        // Clap wake is OFF by default so AudioRecord does not hold the mic at boot.
        // Clap wake disabled — continuous mic not allowed in background
        android.util.Log.i("JarvisService", "Clap wake skipped (no background mic)")
        try { clapDetector.stop() } catch (_: Exception) {}
        tts = TextToSpeechHelper(this)
        // Maya-style barge-in: talking over Jarvis interrupts the reply and opens the mic.
        tts.onBargeIn = bargeIn@{
            if (!com.jarvis.assistant.util.SettingsManager(this).getBargeIn()) return@bargeIn
            android.util.Log.i("JarvisService", "Barge-in — reply interrupted, listening")
            mainHandler.post {
                if (listenCycleRunning) return@post
                try { com.jarvis.assistant.ui.HudController.listening() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.LISTENING)
                startListeningCycle()
            }
        }
        callAnnouncer = com.jarvis.assistant.util.IncomingCallAnnouncer(this) { tts }
        try { callAnnouncer?.start() } catch (_: Exception) {}
        // Charging ritual — plugged in at night? offer DND ("raat ka DND on karoon?").
        powerReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action == android.content.Intent.ACTION_POWER_CONNECTED) onChargerPlugged()
            }
        }
        try {
            registerReceiver(powerReceiver, android.content.IntentFilter(android.content.Intent.ACTION_POWER_CONNECTED))
        } catch (_: Exception) {}
        // Announce incoming messages/calls when a notification arrives (voice-first).
        // Local promo filter only (no slow network classification). Off by default.
        com.jarvis.assistant.notifications.JarvisNotificationListener.onIncomingMessage =
            { appLabel, from, body, _pkg ->
                val sm = com.jarvis.assistant.util.SettingsManager(this)
                if (sm.getAnnounceNotifications() && !sm.getAsleep() && !looksPromo(body) && !listenCycleRunning) {
                    val short = if (body.length > 140) body.take(140) + "…" else body
                    val who = from.ifBlank { appLabel }
                    val msg = "$appLabel pe $who ka message aaya: $short"
                    scope.launch {
                        if (listenCycleRunning) return@launch
                        forceReleaseCommandMic()
                        try {
                            listener?.onStateChanged(BrainState.SPEAKING)
                            tts.speakAwait(msg)
                        } catch (_: Exception) {
                            try { tts.speak(msg) } catch (_: Exception) {}
                        } finally {
                            listener?.onStateChanged(BrainState.IDLE)
                        }
                        // Keep conversation flowing: open mic so user can reply without "Hey Jarvis".
                        val sm2 = com.jarvis.assistant.util.SettingsManager(this@AssistantForegroundService)
                        if (!sm2.getAsleep() && sm2.getAutoFollowUpListen() && !listenCycleRunning) {
                            mainHandler.postDelayed({ if (!listenCycleRunning) startListeningCycle() }, 250L)
                        } else {
                            val wakeOn = sm2.getWakeWordEnabled() && sm2.getBackgroundListen()
                            if (wakeOn) resumeWakeSoon(300L)
                        }
                    }
                }
            }
        executor = CommandExecutor(this)
        gemini = GeminiClient(
            apiKey = BuildConfig.GEMINI_API_KEY,
            runtimeApiKeyProvider = { SettingsManager(this).getGeminiApiKey() },
            personaProvider = { SettingsManager(this).getPersona() }
        )
        networkStatus = NetworkStatusManager(this)
        weatherClient = WeatherClient(BuildConfig.OPENWEATHER_API_KEY)
        locationHelper = LocationHelper(this)
        pcBridge = PcBridgeServer(this) { speech -> processSpeech(speech) }
        voiceAuth = com.jarvis.assistant.voice.VoiceAuthManager(this)
        porcupine = com.jarvis.assistant.voice.PorcupineWakeWord(this)
        openWake = com.jarvis.assistant.voice.OpenWakeWordEngine(this)
        offlineBrain = OfflineBrain(this, executor) { turnOn ->
            if (turnOn) pcBridge.start() else pcBridge.stop()
        }
        createNotificationChannel()
        scheduleDailySummary()
        proactive = com.jarvis.assistant.util.ProactiveAlertManager(this) { msg ->
            mainHandler.post {
                try { try { com.jarvis.assistant.ui.HudController.speaking() } catch (_: Exception) {}
                    tts.speak(msg) } catch (_: Exception) {}
            }
        }
        proactive?.start()
        mainHandler.postDelayed(proactiveTick, 60_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        startForeground(NOTIF_ID, buildNotification("J.A.R.V.I.S. online — tap Listen or say Hey Jarvis"))
        val action = intent?.action
        when (action) {
            com.jarvis.assistant.widget.JarvisWidgetActionReceiver.ACTION_START_LISTENING -> {
                // Explicit mic request: do not start wake race; just open command listen.
                startListeningCycle()
                return START_STICKY
            }
            ACTION_ONBOARD_START -> {
                scope.launch { startOnboarding() }
                return START_STICKY
            }
        }

        // Normal service (re)start: never kill an active command capture.
        if (listenCycleRunning) {
            android.util.Log.i("JarvisService", "onStartCommand: listen cycle active, skipping mic reset")
            return START_STICKY
        }

        releaseAllMics()
        if (sm.getWakeWordEnabled() && sm.getBackgroundListen()) {
            startWakeWordListening()
        } else {
            android.util.Log.i("JarvisService", "Wake listening disabled (no auto mic).")
        }
        return START_STICKY
    }


    /** Stop every continuous mic owner (OpenWakeWord, Porcupine, Google STT continuous). */
    private fun releaseAllMics() {
        try { openWake?.stop() } catch (_: Exception) {}
        try { porcupine.stop() } catch (_: Exception) {}
        try { stt.cancelCapture() } catch (_: Exception) {}
        try { stt.stopContinuous() } catch (_: Exception) {}
        try { clapDetector.stop() } catch (_: Exception) {}
    }

    private fun startWakeWordListening() {
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (!sm.getWakeWordEnabled() || !sm.getBackgroundListen()) {
            android.util.Log.i("JarvisService", "Wake off in settings")
            if (!listenCycleRunning) releaseAllMics()
            return
        }
        if (listenCycleRunning) {
            android.util.Log.i("JarvisService", "Wake start skipped: command listen active")
            return
        }
        releaseAllMics()
        // Async gap so AudioRecord frees up — no Thread.sleep on main thread (ANR risk).
        mainHandler.postDelayed({
            if (listenCycleRunning) {
                android.util.Log.i("JarvisService", "Delayed wake arm skipped: command listen active")
                return@postDelayed
            }
            val sm2 = com.jarvis.assistant.util.SettingsManager(this)
            if (!sm2.getWakeWordEnabled() || !sm2.getBackgroundListen() || sm2.getAsleep()) return@postDelayed
            // Maya-style on-device cascade: Porcupine (if key) -> OpenWakeWord (onnx, no key)
            // -> STT continuous fallback (beep-prone, battery heavy — last resort).
            if (startPorcupineWake()) return@postDelayed
            if (startOpenWakeWordWake()) return@postDelayed
            android.util.Log.w("JarvisService", "On-device wake unavailable — STT continuous wake — say Hey Jarvis")
            startSttWakeFallback()
        }, 350L)
    }

    /** Picovoice Porcupine wake ("Jarvis") — only when PICOVOICE_ACCESS_KEY is set. */
    private fun startPorcupineWake(): Boolean {
        if (!porcupine.isAvailable) return false
        return try {
            porcupine.start(onWake = {
                mainHandler.post {
                    if (listenCycleRunning) return@post
                    releaseAllMics()
                    startListeningCycle()
                }
            }, onError = { err ->
                android.util.Log.w("JarvisService", "Porcupine error: $err")
            })
        } catch (e: Exception) {
            android.util.Log.e("JarvisService", "Porcupine start failed: ${e.message}")
            false
        }
    }

    /** OpenWakeWord on-device wake ("Hey Jarvis") — bundled hey_jarvis.onnx, no API key. */
    private fun startOpenWakeWordWake(): Boolean {
        val engine = openWake ?: return false
        return try {
            val started = engine.start(onWake = {
                mainHandler.post {
                    if (listenCycleRunning) return@post
                    releaseAllMics()
                    startListeningCycle()
                }
            })
            if (started) android.util.Log.i("JarvisService", "OpenWakeWord listening — say Hey Jarvis")
            started
        } catch (e: Exception) {
            android.util.Log.e("JarvisService", "OpenWakeWord start failed: ${e.message}")
            false
        }
    }

    private fun startSttWakeFallback() {
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (!sm.getWakeWordEnabled() || !sm.getBackgroundListen() || sm.getAsleep() || listenCycleRunning) {
            android.util.Log.i("JarvisService", "Background/STT wake off — no continuous mic")
            if (!listenCycleRunning) releaseAllMics()
            return
        }
        android.util.Log.i("JarvisService", "STT continuous wake (Hey Jarvis)")
        try {
            stt.listenContinuous { trailing ->
                mainHandler.post {
                    if (listenCycleRunning) return@post
                    // stop continuous wake recognizer before command mic/session takes over
                    releaseAllMics()
                    if (trailing.isNotBlank()) {
                        handleUserSpeech(trailing)
                    } else {
                        startListeningCycle()
                    }
                    // No blind re-arm here: handleUserSpeech()/startListeningCycle()
                    // owns the next state and will re-arm wake only when appropriate.
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("JarvisService", "STT wake failed: ${e.message}")
            if (!listenCycleRunning) releaseAllMics()
        }
    }







    /** Text chat — same offline-first pipeline as voice. */
    fun submitText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        handleUserSpeech(trimmed)
    }


    private fun forceReleaseCommandMic() {
        listenCycleRunning = false
        listenCycleId += 1L
        try { stt.cancelCapture() } catch (_: Exception) {}
        try { stt.stopContinuous() } catch (_: Exception) {}
        try { openWake?.stop() } catch (_: Exception) {}
        try { porcupine.stop() } catch (_: Exception) {}
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
    }

    private fun resumeWakeSoon(delayMs: Long = 800L) {
        mainHandler.postDelayed({
            try {
                forceReleaseCommandMic()
                val sm = com.jarvis.assistant.util.SettingsManager(this)
                if (!sm.getWakeWordEnabled() || !sm.getBackgroundListen()) {
                    android.util.Log.i("JarvisService", "Wake re-arm skipped (disabled)")
                    return@postDelayed
                }
                mainHandler.postDelayed({
                    try {
                        startWakeWordListening()
                        android.util.Log.i("JarvisService", "Hey Jarvis wake armed")
                    } catch (e: Exception) {
                        android.util.Log.w("JarvisService", "resume wake: " + e.message)
                    }
                }, 150L)  // Reduced for faster response
            } catch (e: Exception) {
                android.util.Log.w("JarvisService", "resume wake: " + e.message)
            }
        }, delayMs)
    }





    /**
     * Siri-style: after answering, keep a short follow-up window so the user can
     * speak the next command without saying "Hey Jarvis" again.
     */
    /**
     * Siri-style: after answering, keep a short follow-up window so the user can
     * speak the next command without saying "Hey Jarvis" again.
     */
    private fun startFollowUpListen() {
        // Follow-up now uses the normal listen cycle (handles timeouts/Deepgram/retry consistently).
        if (listenCycleRunning) return
        val sm = com.jarvis.assistant.util.SettingsManager(this@AssistantForegroundService)
        if (sm.getAsleep() || !sm.getAutoFollowUpListen()) {
            val wakeOn = sm.getWakeWordEnabled() && sm.getBackgroundListen()
            if (wakeOn) resumeWakeSoon(500L)
            return
        }
        startListeningCycle()
    }

    /**
     * Runs once, right after the Gemini key is saved: one warm greeting, then the mic
     * opens so the user can talk. Later wake-ups stay quiet (no repeated prompt).
     */
    private suspend fun startOnboarding() {
        try { SettingsManager(this).setAsleep(false) } catch (_: Exception) {}
        try {
            tts.speakAwait(
                "Hey! Main ready hoon. Bahut khush hoon ki aap yahin hain. " +
                    "Main hamesha sunne wali hoon, koi bhi sawal bolo. " +
                    "Cheerio, chalo kuch karo!"
            )
        } catch (_: Exception) {}
        // Start listening immediately in background - TTS can finish while mic warms up
        mainHandler.post { startListeningCycle() }
    }

    fun startListeningCycle(fromAuto: Boolean = false) {
        // An explicit listen (wake word, mic button) also pulls Jarvis out of sleep.
        try { SettingsManager(this).setAsleep(false) } catch (_: Exception) {}
        val now = System.currentTimeMillis()
        if (isSpeakingNow) {
            android.util.Log.i("JarvisService", "Deferring listen cycle: TTS speaking")
            mainHandler.postDelayed({ if (!listenCycleRunning && !isSpeakingNow) startListeningCycle(fromAuto) }, 500L)
            return
        }
        val sinceTts = now - lastTtsEndedAtMs
        val cooldownMs = if (fromAuto) 2600L else 1800L
        if (sinceTts in 0 until cooldownMs) {
            android.util.Log.i("JarvisService", "Deferring listen cycle: echo cooldown ${cooldownMs - sinceTts}ms auto=$fromAuto")
            mainHandler.postDelayed({ if (!listenCycleRunning && !isSpeakingNow) startListeningCycle(fromAuto) }, cooldownMs - sinceTts)
            return
        }
        // Allow re-tap after 1.5s (old 8s gate blocked reactor retries)
        if (listenCycleRunning && now - lastListenCycleMs < 1500L) {
            android.util.Log.d("JarvisService", "listen cycle busy")
            return
        }
        // Invalidate any in-flight STT/capture from previous cycle.
        listenCycleId += 1L
        val cycleId = listenCycleId
        lastListenCycleMs = now
        listenCycleRunning = true

        // Hold wake engines OFF for entire command window. One mic owner only.
        try { tts.stop() } catch (_: Exception) {} // stops playback + barge-in mic
        try { openWake?.stop() } catch (_: Exception) {}
        try { porcupine.stop() } catch (_: Exception) {}
        try { stt.cancelCapture() } catch (_: Exception) {}
        try { stt.stopContinuous() } catch (_: Exception) {}

        try { com.jarvis.assistant.ui.HudController.listening() } catch (_: Exception) {}
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.show(this) } catch (_: Exception) {}
        listener?.onStateChanged(BrainState.LISTENING)
        try {
            android.widget.Toast.makeText(this, "Listening…", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}

        // Safety timeout (longer session, matches Deepgram capture + network)
        mainHandler.postDelayed({
            if (listenCycleRunning && cycleId == listenCycleId && System.currentTimeMillis() - lastListenCycleMs >= 60000L) {
                listenCycleRunning = false
                try { stt.cancelCapture() } catch (_: Exception) {}
                try { stt.stopContinuous() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.IDLE)
                android.util.Log.w("JarvisService", "listen cycle timed out — reset")
                com.jarvis.assistant.util.JarvisLog.d("STT", "timeout cycle=$cycleId")
                resumeWakeSoon(800L)
            }
        }, 60000L)

        fun isCurrentCycle(): Boolean = listenCycleRunning && cycleId == listenCycleId

        fun handleSttSpeech(speech: String) {
            if (!isCurrentCycle()) {
                android.util.Log.i("JarvisService", "Ignoring stale STT result: [$speech]")
                return
            }
            listenCycleRunning = false
            try { stt.stopContinuous() } catch (_: Exception) {}
            val s = speech.trim()
            val echo = s.equals("yes sir", true) ||
                s.equals("yes ma'am", true) ||
                s.equals("yes mam", true) ||
                s.equals("listening", true)
            android.util.Log.i("JarvisService", "STT result: [$s] echo=$echo cycle=$cycleId")
            com.jarvis.assistant.util.JarvisLog.d("STT", "result='$s' echo=$echo cycle=$cycleId")

            val justSpoke = System.currentTimeMillis() - lastTtsEndedAtMs < 4000L
            val selfEcho = !echo && s.isNotBlank() && looksLikeSelfEcho(s)
            if (s.isNotBlank() && !echo && (isSpeakingNow || (selfEcho && justSpoke))) {
                android.util.Log.i("JarvisService", "Ignored self-echo STT: $s speaking=$isSpeakingNow justSpoke=$justSpoke")
                com.jarvis.assistant.util.JarvisLog.d("STT", "ignored self-echo speaking=$isSpeakingNow justSpoke=$justSpoke: $s")
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.IDLE)
                resumeWakeSoon(1200L)
                return
            }
            // Stop-word detection: if user says "chup" or similar, stop TTS and close mic
            val stopWords = mutableSetOf("chup", "bas", "ruk", "ruko", "stop", "quiet", "chup jao")
            if (s.isNotBlank() && !echo && stopWords.contains(s.lowercase(Locale.getDefault()))) {
                android.util.Log.i("JarvisService", "Stop word detected: $s — stopping TTS and closing mic")
                try { tts.stop() } catch (_: Exception) {}
                releaseAllMics()
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.IDLE)
                resumeWakeSoon(1200L)
                return
            }
            if (s.isNotBlank() && !echo && !selfEcho) {
                handleUserSpeech(s)
            } else {
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.IDLE)
                resumeWakeSoon(1200L)
            }
        }

        fun handleSttErrorFinal() {
            if (cycleId != listenCycleId) return
            listenCycleRunning = false
            try { stt.stopContinuous() } catch (_: Exception) {}
            try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
            try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
            listener?.onStateChanged(BrainState.IDLE)
            android.util.Log.w("JarvisService", "STT onError final cycle=$cycleId")
            com.jarvis.assistant.util.JarvisLog.d("STT", "final error cycle=$cycleId")
            resumeWakeSoon(1200L)
        }

        fun beginStt(retry: Boolean = false, fallbackToGoogle: Boolean = false, triedVosk: Boolean = false, languageTag: String = "hi-IN") {
            if (!isCurrentCycle()) return
            try {
                try { tts.stopBargeInOnly() } catch (_: Exception) {}
                try { openWake?.stop() } catch (_: Exception) {}
                try { porcupine.stop() } catch (_: Exception) {}

                val sm = SettingsManager(this)
                val deepgramKey = sm.getDeepgramApiKey().trim()

                // Maya-style on-device "ears": Vosk offline STT first when model present.
                // If setting was never enabled but model exists, still try Vosk (reliable offline).
                val voskPrefOn = sm.getUseVoskStt()
                val voskAvailable = stt.isVoskModelAvailable()
                val voskBlocked = System.currentTimeMillis() < voskDisabledUntilMs
                if (!triedVosk && !voskBlocked && voskAvailable && (voskPrefOn || !sm.wasVoskSttConfigured())) {
                    stt.listenOnceVosk(
                        apiKey = "",
                        onResult = { speech -> if (isCurrentCycle()) handleSttSpeech(speech) },
                        onError = {
                            if (!isCurrentCycle()) return@listenOnceVosk
                            android.util.Log.w("JarvisService", "Vosk STT failed — cloud fallback")
                            val reason = stt.lastError.ifBlank { "unknown" }
                            com.jarvis.assistant.util.JarvisLog.d("STT", "vosk failed: $reason")
                            voskDisabledUntilMs = System.currentTimeMillis() + 120_000L
                            mainHandler.postDelayed({
                                if (isCurrentCycle()) beginStt(retry = retry, fallbackToGoogle = fallbackToGoogle, triedVosk = true, languageTag = languageTag)
                            }, 400L)
                        }
                    )
                    return
                }

                if (!fallbackToGoogle && sm.getUseDeepgramStt() && deepgramKey.isNotBlank()) {
                    // Deepgram cloud ASR — better Hinglish accuracy; falls back to Google STT on error.
                    stt.listenOnceDeepgram(
                        apiKey = deepgramKey,
                        onResult = { speech -> if (isCurrentCycle()) handleSttSpeech(speech) },
                        onError = { err ->
                            if (!isCurrentCycle()) return@listenOnceDeepgram
                            android.util.Log.w("JarvisService", "Deepgram STT failed ($err) — Google fallback")
                            com.jarvis.assistant.util.JarvisLog.d("STT", "deepgram failed: $err")
                            beginStt(retry = retry, fallbackToGoogle = true, triedVosk = triedVosk, languageTag = languageTag)
                        }
                    )
                    return
                }

                stt.listenOnce(
                    languageTag = languageTag,
                    onResult = { speech -> if (isCurrentCycle()) handleSttSpeech(speech) },
                    onErrorCode = { code ->
                        if (!isCurrentCycle()) return@listenOnce
                        android.util.Log.w("JarvisService", "STT error code=$code lang=$languageTag retry=$retry")
                        com.jarvis.assistant.util.JarvisLog.d("STT", "google err=$code lang=$languageTag retry=$retry")
                        // Retry once; on retry also switch hi-IN <-> en-IN for Hinglish devices.
                        if (!retry) {
                            val nextLang = if (languageTag == "hi-IN") "en-IN" else "hi-IN"
                            mainHandler.postDelayed({
                                if (isCurrentCycle()) beginStt(retry = true, fallbackToGoogle = fallbackToGoogle, triedVosk = true, languageTag = nextLang)
                            }, 450L)
                        } else {
                            handleSttErrorFinal()
                        }
                    }
                )
            } catch (e: Exception) {
                if (cycleId != listenCycleId) return
                listenCycleRunning = false
                android.util.Log.e("JarvisService", "listenOnce failed: ${e.message}")
                com.jarvis.assistant.util.JarvisLog.d("STT", "listenOnce exception: ${e.message ?: "unknown"}")
                listener?.onStateChanged(BrainState.IDLE)
                resumeWakeSoon(1200L)
            }
        }

        beginStt(false)
    }

    private fun normalizeEchoText(text: String): String {
        return text.lowercase(Locale.getDefault())
            .replace("[^a-z0-9\\u0900-\\u097f ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
    }

    private fun looksLikeSelfEcho(heard: String): Boolean {
        val h = normalizeEchoText(heard)
        if (h.length < 3) return false
        val recent = normalizeEchoText(lastSpokenForEcho)
        if (recent.isBlank()) return false
        if (recent.contains(h) || h.contains(recent)) return true
        val hTokens = h.split(" ").filter { it.length > 2 }.toSet()
        val rTokens = recent.split(" ").filter { it.length > 2 }.toSet()
        if (hTokens.isEmpty() || rTokens.isEmpty()) return false
        val overlap = hTokens.count { it in rTokens }.toDouble() / hTokens.size.toDouble()
        return overlap >= 0.45
    }

    /**
     * Robust TTS with fallbacks so voice always speaks. SUSPENDS until playback
     * finishes, so callers don't re-open the mic / re-arm wake while Jarvis is
     * still talking (that caused echo + interrupted replies).
     */
    private suspend fun speakSafely(text: String) {
        if (text.isBlank()) {
            android.util.Log.w("JarvisService", "Empty speech text")
            return
        }
        try {
            isSpeakingNow = true
            lastSpokenForEcho = ((lastSpokenForEcho + " " + text).trim()).takeLast(1200)
            // Primary: speakAwait serializes and waits for playback to complete.
            tts.speakAwait(text)
        } catch (e: Exception) {
            // Fallback 1: fire-and-forget speak if await fails.
            android.util.Log.w("JarvisService", "speakAwait failed: ${e.message}")
            try {
                tts.speak(text)
            } catch (e2: Exception) {
                android.util.Log.e("JarvisService", "speak fallback failed: ${e2.message}")
            }
        } finally {
            lastTtsEndedAtMs = System.currentTimeMillis()
            isSpeakingNow = false
        }
    }

    private fun handleUserSpeech(speech: String) {
        listener?.onTranscript(speech)
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
        listener?.onStateChanged(BrainState.THINKING)
        rememberTurn("User", speech)
        com.jarvis.assistant.util.JarvisLog.d("FLOW", "user='$speech'")

        scope.launch {
            val streamed = try {
                tryGeminiStreamingReply(speech)
            } catch (e: Exception) {
                com.jarvis.assistant.util.JarvisLog.d("FLOW", "stream err=${e.message ?: "unknown"}")
                null
            }

            val (resultText, fromCloud) = if (streamed != null) {
                streamed
            } else {
                val r = processSpeech(speech)
                rememberTurn("Jarvis", r.first)
                com.jarvis.assistant.util.JarvisLog.d("FLOW", "reply cloud=${r.second} len=${r.first.length}")
                r
            }
            if (streamed != null) {
                rememberTurn("Jarvis", resultText)
                com.jarvis.assistant.util.JarvisLog.d("FLOW", "streamed reply len=${resultText.length}")
            }

            listener?.onStateChanged(BrainState.SPEAKING)
            listener?.onResponse(resultText, fromCloud)

            if (streamed == null) {
                // Keep voice natural: speak full short replies; for long/code replies speak
                // a short spoken summary while full text stays on screen.
                val speechText = when {
                    resultText.contains("```") -> {
                        val plain = resultText
                            .replace("```[a-zA-Z]*".toRegex(), " ")
                            .replace("```", " ")
                            .replace("`", "")
                            .replace("\\s+".toRegex(), " ")
                            .trim()
                        val summary = plain.take(220).trim()
                        if (summary.isBlank()) "Maine details screen par dikha di hain."
                        else "$summary. Baaki details screen par hain."
                    }
                    resultText.length > 420 -> {
                        val trimmed = resultText.replace("\\s+".toRegex(), " ").trim()
                        trimmed.take(320).trimEnd() + "..."
                    }
                    else -> resultText
                }

                // Always speak something - with multiple fallback strategies
                speakSafely(speechText)
            }
            listener?.onStateChanged(BrainState.IDLE)
            // Follow-up: keep mic open briefly so user can reply without "Hey Jarvis".
            mainHandler.postDelayed({
                val sm = SettingsManager(this@AssistantForegroundService)
                if (sm.getAsleep()) {
                    resumeWakeSoon(1200L)
                    return@postDelayed
                }
                val sinceTts = System.currentTimeMillis() - lastTtsEndedAtMs
                val waitMs = if (sinceTts in 0 until 1400L) 1400L - sinceTts else 0L
                mainHandler.postDelayed({
                    val sm2 = SettingsManager(this@AssistantForegroundService)
                    if (sm2.getAsleep()) {
                        resumeWakeSoon(1200L)
                    } else if (sm2.getAutoFollowUpListen() && !listenCycleRunning) {
                        startListeningCycle(fromAuto = true)
                    } else {
                        val wakeOn = sm2.getWakeWordEnabled() && sm2.getBackgroundListen()
                        if (wakeOn) resumeWakeSoon(300L)
                    }
                }, waitMs)
            }, 300L)
        }
    }

    /**
     * Shared reasoning pipeline used both by on-device voice input and by the PC bridge
     * (Phase 5). Order: weather (needs network+location, handled specially since it doesn't
     * fit the pure offline/cloud split) → file lookup (if a filename was mentioned) →
     * offline brain → Gemini cloud fallback.
     */
    
    private val recentTurns = ArrayDeque<String>(20)

    private fun rememberTurn(role: String, text: String) {
        val clean = text.replace("\\s+".toRegex(), " ").trim()
        if (clean.isBlank()) return
        val clipped = if (clean.length > 220) clean.take(220) + "..." else clean
        synchronized(recentTurns) {
            recentTurns.addLast("$role: $clipped")
            while (recentTurns.size > 12) recentTurns.removeFirst()
        }
    }

    private fun recentTurnsBlock(): String {
        val lines = synchronized(recentTurns) { recentTurns.toList() }
        if (lines.isEmpty()) return "No recent conversation turns."
        return lines.joinToString("\n")
    }

    /** MCU-style context: long-term memory + current utterance for smarter cloud replies. */
    private fun buildJarvisContext(currentSpeech: String): String {
        val mem = PersistentMemory(this).buildMemoryContext(
            SettingsManager(this).getUserName()
        )
        val notifCtx = try {
            val recent = com.jarvis.assistant.notifications.JarvisNotificationListener
                .summaryOrHelp(limit = 6)
            val call = com.jarvis.assistant.notifications.JarvisNotificationListener.lastCallSummary()
            "\nRECENT NOTIFICATIONS:\n$recent\nLAST CALL: $call"
        } catch (_: Exception) { "" }
        val learnCtx = try {
            val al = com.jarvis.assistant.util.AutoLearnEngine(this)
            val apps = al.getTopApps(3).joinToString(", ") { "${it.first} (${it.second}x)" }
            val contacts = al.getTopContacts(2).joinToString(", ") { it.first }
            val insight = al.suggestBasedOnLearning()
            buildString {
                append("\nLEARNED HABITS (real usage, on device): ")
                if (apps.isNotBlank()) append("Top apps: $apps. ")
                if (contacts.isNotBlank()) append("Frequent contacts: $contacts. ")
                if (!insight.isNullOrBlank()) append("Current pattern insight: $insight. ")
                append("Use these to personalize and proactively offer help when natural.")
            }
        } catch (_: Exception) { "" }
        return buildString {
            append(mem)
            append(notifCtx)
            append(learnCtx)
            append("\n\nRECENT CONVERSATION (latest last):\n")
            append(recentTurnsBlock())
            append("\n\nCurrent user utterance: ")
            append(currentSpeech)
            append("\nRespond as Jarvis: friendly, warm, caring, natural spoken language. " +
                "DEFAULT LANGUAGE IS HINDI — mirror the user's language (Marathi -> Marathi, " +
                "English -> English, Hinglish -> Hinglish). No 'sir'. No urgency. " +
                "Keep replies short and speakable unless user asked for detail.")
        }
    }

    // ------------------------------------------------------------ screen context

    /**
     * Screen context auto — "screen pe kya hai", "ye kya hai", "kya likha hai" ->
     * Jarvis actually looks at the screen (accessibility OCR text, or a screenshot
     * + vision summary when it's a "what is this" question). Works even offline.
     */
    private suspend fun screenIfAsked(speech: String): String? {
        val s = speech.lowercase()
        val wantsText = listOf(
            "screen pe kya likha", "screen par kya likha", "screen pe kya hai",
            "screen par kya hai", "read screen", "screen padho", "kya likha hai",
            "screen pe kya", "screen par kya", "what's on my screen", "what is on my screen"
        ).any { s.contains(it) }
        val wantsVision = listOf(
            "ye kya hai", "yeh kya hai", "kya dikh raha", "kya dikh rahi",
            "screen analyze", "screen samjho", "is screen ko samjho", "what am i looking at"
        ).any { s.contains(it) }
        if (!wantsText && !wantsVision) return null
        val cmd = com.jarvis.assistant.model.AssistantCommand(
            action = if (wantsVision) "analyze_screen" else "read_screen"
        )
        return try { executor.execute(cmd) } catch (e: Exception) {
            android.util.Log.e("JarvisService", "Screen read failed: ${e.message}")
            "Screen abhi read nahi ho pa rahi — accessibility on hai na?"
        }
    }

    // ------------------------------------------------------------ charging ritual

    /** Charger plugged in -> one warm Hindi question: night DND on? Then open the mic. */
    private fun onChargerPlugged() {
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (sm.getAsleep() || !sm.getChargingRitual()) return
        scope.launch {
            val time = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                .format(java.util.Date())
            val line = try {
                gemini.quickSituationalReply(
                    "The user just plugged in their charger at $time. Ask in natural spoken " +
                    "Hindi (max 12 words): should night DND mode be turned on? Warm and caring, " +
                    "like a close friend. No 'sir', no urgency."
                )
            } catch (_: Exception) { null } ?: return@launch
            pendingChargingAskMs = System.currentTimeMillis()
            try { tts.speak(line) } catch (_: Exception) {}
            kotlinx.coroutines.delay(1400)
            try { startListeningCycle() } catch (_: Exception) {}
        }
    }

    /** "haan" -> DND on, "nahi" -> leave it. Only within 60s of the charging question. */
    private fun chargingAnswerIfAsked(speech: String): String? {
        if (System.currentTimeMillis() - pendingChargingAskMs > 60_000L) return null
        pendingChargingAskMs = 0L
        val s = speech.lowercase().trim()
        val yes = s in setOf("haan", "han", "yes", "ji", "haan karo", "chalu karo", "on karo",
            "karo", "laga do", "lagado", "dnd on") ||
            s.contains("dnd") || s.contains("night mode") || s.contains("focus mode")
        val no = s in setOf("nahi", "na", "no", "nahi karo", "rehne do", "rehan do", "mat karo")
        return when {
            yes -> try {
                com.jarvis.assistant.util.FocusModeHelper(this).enableDnd()
                "DND on kar diya. Ab chain se so jao — subah utha dungi."
            } catch (e: Exception) { "DND on nahi ho pa raha." }
            no -> "Theek hai, rehne do. Good night."
            else -> null
        }
    }

    // ---------------------------------------------------------- translate mode

    /**
     * Live interpreter — "translate mode on (to English)" puts every utterance
     * through the brain and speaks only the translation, until "translate mode off".
     */
    private suspend fun translateIfAsked(speech: String): String? {
        // Always allow turning translate mode OFF (even if toggle later disabled),
        // so the mode can never get stuck on. Gate only the rest via the UI toggle.
        val s = speech.lowercase()
        val allowOff = listOf("translate mode off", "translation off", "translate band", "translation band")
            .any { it in s }
        if (!allowOff && !SettingsManager(this).getLiveTranslateEnabled()) return null  // gated by UI toggle
        if (allowOff) {
            translateMode = false
            translateTarget = null
            return "Translate mode band kar diya."
        }
        if (listOf("translate mode on", "translate on", "translation on", "start translating",
                "translate karo shuru", "translation start").any { s.contains(it) }) {
            translateMode = true
            translateTarget = Regex("""(?:to|me)\s+(english|hindi|marathi|tamil|telugu|gujarati|punjabi|bengali|kannada|malayalam)""")
                .find(s)?.groupValues?.get(1)
            val t = translateTarget ?: "the other language (Hindi <-> English)"
            return "Translate mode on — ab jo bolo uska $t me translation bolungi. " +
                "Band karne ke liye bolo: translate mode off."
        }
        if (!translateMode) return null
        val target = translateTarget
        val prompt = buildString {
            append("Translate this spoken line")
            if (target != null) append(" to $target")
            else append(" to the other language (Hindi input -> English reply; English input -> Hindi reply)")
            append(". Reply with ONLY the translation, natural spoken style, nothing else. Line: ")
            append(speech)
        }
        val out = try { gemini.generateText(prompt, 200) } catch (_: Exception) { null }
        return out?.takeIf { it.isNotBlank() }?.replace("\n", " ") ?: "Translation nahi mil pa rahi."
    }

    // ------------------------------------------------------------------ diary

    /** "aaj ka diary" -> write+save from the day's real log; "kal ka diary" -> recall. */
    private suspend fun diaryIfAsked(speech: String): String? {
        if (!SettingsManager(this).getVoiceDiaryEnabled()) return null  // gated by UI toggle
        val s = speech.lowercase()
        if (!s.contains("diary") && !s.contains("aaj ka din") && !s.contains("din bhar")) return null
        val store = com.jarvis.assistant.util.DiaryStore(this)
        val recall = listOf("kal ka", "pichhla", "last diary", "yaad hai").any { s.contains(it) } ||
            (s.contains("kya") && s.contains("kiya") && !s.contains("likh"))
        if (recall) {
            val key = if (s.contains("kal")) com.jarvis.assistant.util.DiaryStore.dayKey(-1)
            else com.jarvis.assistant.util.DiaryStore.dayKey(0)
            return store.get(key) ?: "Us din ka diary nahi mila."
        }
        if (!networkStatus.isOnline()) return "Diary likhne ke liye cloud brain chahiye — abhi offline hoon."
        val history = try { com.jarvis.assistant.util.CommandHistoryStore(this).list().take(12) }
        catch (_: Exception) { emptyList() }
        val notifs = try {
            com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(limit = 5)
        } catch (_: Exception) { "" }
        val call = try {
            com.jarvis.assistant.notifications.JarvisNotificationListener.lastCallSummary()
        } catch (_: Exception) { "" }
        val material = buildString {
            append("Today's activity log:\n")
            history.forEach { append("- ").append(it).append("\n") }
            append("Notifications: ").append(notifs).append("\nLast call: ").append(call)
        }
        val text = try {
            gemini.generateText(
                "Write today's diary entry for the user in natural spoken Hindi (Hinglish fine). " +
                "Warm caring friend tone, 4-6 short lines, mention what the user actually did " +
                "based on this log. No 'sir', no emoji, no headings. If the log is thin, keep it " +
                "gentle and short.\n\n" + material,
                400
            )
        } catch (_: Exception) { null }
        val entry = text?.takeIf { it.isNotBlank() } ?: "Aaj ka diary abhi likh nahi pa rahi."
        store.save(com.jarvis.assistant.util.DiaryStore.dayKey(0), entry)
        return entry
    }

    // ------------------------------------------------- location reminders

    /** Save a place ("ghar ki location yahan save karo") / arm a fence ("ghar pahunch ke reminder ..."). */
    private suspend fun geoIfAsked(speech: String): String? {
        if (!SettingsManager(this).getLocationRemindersEnabled()) return null  // gated by UI toggle
        val s = speech.lowercase()
        val store = com.jarvis.assistant.util.GeoReminderStore(this)
        val placeWords = listOf("ghar", "home", "office", "college", "school", "mandir", "gym", "market")
        val wantSave = (s.contains("location") || s.contains("jagah")) &&
            listOf("save", "set", "yaad rakh", "add", "karo").any { s.contains(it) }
        if (wantSave) {
            val place = placeWords.firstOrNull { s.contains(it) }
                ?: return "Kis jagah ki location save karun? Bolo: ghar ki location yahan save karo."
            val loc = locationHelper.getCurrentLocation()
                ?: return "Location nahi mil pa rahi — GPS on hai na?"
            store.savePlace(place, loc.lat, loc.lon)
            return "Theek hai — $place ki location yahan yaad rakh li. Ab wahan pahunch ke reminder bolo."
        }
        if (listOf("pahunch ke", "pahunchte", "pahunch kar", "pahuncho", "reach karke",
                "pahunchne pe").any { s.contains(it) }) {
            val place = placeWords.firstOrNull { s.contains(it) }
                ?: return "Kahan pahunch ke reminder chahiye? Pehle jagah bolo (ghar, office...)."
            if (store.getPlace(place) == null)
                return "$place ki location save nahi hai. Bolo: $place ki location yahan save karo."
            val marker = listOf("reminder", "yaad dilana", "yaad dila do", "yaad rakhna")
                .firstOrNull { s.contains(it) }
            var msg = marker?.let { s.substringAfter(it) } ?: ""
            msg = msg.filter { it.isLetterOrDigit() || it.isWhitespace() || it in ".,!? " }.trim()
            if (msg.isBlank()) msg = "$place pahunch gaye — bolo kya karna hai"
            store.addFence(place, msg)
            return "Theek hai — $place pahunch ke yaad dilaungi: $msg."
        }
        return null
    }

    /** Fires pending geofence reminders when the user actually arrives (checked on tick). */
    private fun checkGeoFences() {
        if (!SettingsManager(this).getLocationRemindersEnabled()) return  // gated by UI toggle
        val store = com.jarvis.assistant.util.GeoReminderStore(this)
        if (store.fenceCount() == 0) return
        scope.launch {
            val loc = try { locationHelper.getCurrentLocation() } catch (_: Exception) { null }
                ?: return@launch
            val place = store.nearestPlace(loc.lat, loc.lon) ?: return@launch
            val msg = store.removeFencesAt(place) ?: return@launch
            if (!com.jarvis.assistant.util.SettingsManager(this@AssistantForegroundService).getAsleep()) {
                try { tts.speak("$place pahunch gaye! $msg") } catch (_: Exception) {}
            }
        }
    }

    // ------------------------------------------------------------ app limits

    /** Speaks a break alert when a limited app crossed its daily minutes in foreground. */
    private fun checkAppLimits() {
        if (!SettingsManager(this).getAppLimitsEnabled()) return  // gated by UI toggle
        val limits = com.jarvis.assistant.util.AppLimitStore(this).getAll()
        if (limits.isEmpty()) return
        val pkg = com.jarvis.assistant.accessibility.JarvisAccessibilityService.foregroundPkg ?: return
        val since = com.jarvis.assistant.accessibility.JarvisAccessibilityService.foregroundSinceMs
        if (since <= 0L) return
        val now = System.currentTimeMillis()
        for ((app, mins) in limits) {
            if (!pkg.contains(app, ignoreCase = true)) continue
            if (now - since < mins * 60_000L) continue
            val last = alertedLimits[app] ?: 0L
            if (now - last < 30 * 60_000L) continue
            alertedLimits[app] = now
            if (com.jarvis.assistant.util.SettingsManager(this).getAsleep()) continue
            try { tts.speak("$app ka ${mins} minute limit ho gaya — ab thoda break le lo.") }
            catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------ podcast

    /** "news sunao / podcast chalao" -> short Hindi podcast from live headlines via the brain. */
    private suspend fun podcastIfAsked(speech: String): String? {
        if (!SettingsManager(this).getHindiPodcastEnabled()) return null  // gated by UI toggle
        val s = speech.lowercase()
        if (!listOf("podcast", "khabar", "news sunao", "headlines", "news chalao", "kya chal raha hai duniya")
                .any { s.contains(it) }) return null
        if (!networkStatus.isOnline()) return "News ke liye internet chahiye — abhi offline hoon."
        val headlines = try { com.jarvis.assistant.util.NewsClient().topHeadlines(6) }
        catch (_: Exception) { emptyList() }
        if (headlines.isEmpty()) return "Abhi news headlines nahi mil pa rahi."
        val notifs = try {
            com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(limit = 4)
        } catch (_: Exception) { "" }
        val text = try {
            gemini.generateText(
                "Record a short Hindi news podcast segment for the user. Natural spoken Hindi " +
                "(Hinglish fine), warm friendly host vibe, 6-10 lines: one intro line, each " +
                "headline covered briefly with a tiny personal touch, one closing line. " +
                "No 'sir', no emoji, no headings, no stiff news-anchor tone.\n\n" +
                "HEADLINES:\n" + headlines.joinToString("\n") { "- $it" } +
                "\n\nUser's recent context: " + notifs,
                700
            )
        } catch (_: Exception) { null }
        return text?.takeIf { it.isNotBlank() } ?: "Podcast abhi nahi ban pa raha."
    }

    // ---------------------------------------------------------------- sleep/wake

    /**
     * "so jao" -> sleep (conversation mic off, on-device "Hey Jarvis" wake stays
     * armed so the battery still gets a break). "uth jao" -> wake. Any other
     * input while asleep (e.g. typing in the app) also wakes it up.
     */
    private fun sleepWakeIfAsked(speech: String): String? {
        val s = speech.lowercase()
        val sm = SettingsManager(this)
        val wakeWords = listOf("uth jao", "jaag jao", "jaag gayi", "wake up", "utha do", "utth ja", "jaag")
        val sleepWords = listOf(
            "so jao", "so ja", "ja sone", "sona hai", "sleep karo", "good night",
            "goodnight", "sone do", "so jao jarvis"
        )
        if (sm.getAsleep()) {
            return if (wakeWords.any { s.contains(it) }) {
                sm.setAsleep(false)
                "Haan, jaag gayi hoon. Bolo, kya karna hai?"
            } else {
                // Any other speech/text means the user is back — wake silently
                // and let the normal pipeline handle the request.
                sm.setAsleep(false)
                null
            }
        }
        if (sleepWords.any { s.contains(it) }) {
            sm.setAsleep(true)
            // Keep the light wake engine alive so "Hey Jarvis" can wake it up.
            mainHandler.post {
                try {
                    if (SettingsManager(this).getWakeWordEnabled() &&
                        SettingsManager(this).getBackgroundListen()
                    ) startWakeWordListening()
                } catch (_: Exception) {}
            }
            return "Theek hai, so rahi hoon. Uthne ke liye bolo \"Hey Jarvis\" ya app khol do."
        }
        return null
    }

    // ----------------------------------------------------------- personalities

    /** One-line persona switch: "GF mode", "professional mode", "funny mode", "friend mode". */
    private fun personaIfAsked(speech: String): String? {
        val s = speech.lowercase()
        val sm = SettingsManager(this)
        val target = when {
            listOf("gf mode", "girlfriend mode", "gf wali", "girlfriend wali", "pyaar wali baat")
                .any { s.contains(it) } -> "girlfriend"
            listOf("professional mode", "official mode", "formal mode", "business mode")
                .any { s.contains(it) } -> "professional"
            listOf("funny mode", "mazedaar mode", "joke mode", "comedy mode", "hasao mode")
                .any { s.contains(it) } -> "funny"
            listOf("friend mode", "normal mode", "apna purana wala", "normal wala baat")
                .any { s.contains(it) } -> "friend"
            else -> return null
        }
        sm.setPersona(target)
        return when (target) {
            "girlfriend" -> "Theek hai jaan, ab GF mode me hoon — thoda pyaar se baat karenge."
            "professional" -> "Professional mode on. Crisp aur to the point — bolo."
            "funny" -> "Arre wah, funny mode! Ab thodi masti bhi hogi."
            else -> "Wapas normal friend mode. Bolo, kya karna hai?"
        }
    }

    // --------------------------------------------------------------- routines

    /**
     * Save / run / list / delete named routines ("subah ka routine").
     * Saving needs the Gemini brain to turn the sentence into steps; running is
     * fully local from the saved store.
     */
    private suspend fun routineIfAsked(speech: String): String? {
        val s = speech.lowercase().trim()
        if (!s.contains("routine")) return null
        val store = com.jarvis.assistant.util.RoutineStore(this)

        val isDelete = listOf("bhool jao", "bhool ja", "delete", "hata do", "mita do", "remove")
            .any { s.contains(it) }
        val isList = listOf("kaun sa", "kaun se", "kaun sa sa", "list", "sabhi routine", "kya kya")
            .any { s.contains(it) }
        val isSave = listOf("yaad rakh", "yaad karo", "save", "remember", "bana do", "yaad rakhna")
            .any { s.contains(it) }
        val isRun = listOf("chalao", "chala do", "chala de", "chalau", "run", "chala")
            .any { s.contains(it) }

        if (isDelete) {
            val name = routineName(s) ?: return null
            return if (store.delete(name)) "Routine '$name' bhool gayi."
            else "Asa koi routine save nahi hai."
        }
        if (isList) {
            val names = store.list()
            return if (names.isEmpty()) "Abhi koi saved routine nahi hai. Bolo: yaad rakh <naam> routine — steps."
            else "Saved routines: ${names.joinToString(", ")}."
        }
        if (isSave) {
            val name = routineName(s)?.takeIf { it.isNotBlank() } ?: "my routine"
            val cmd = try { gemini.getCommand(speech, buildJarvisContext(speech)) } catch (_: Exception) { null }
            val steps = when {
                cmd?.action == "multi_step" && !cmd.steps.isNullOrEmpty() -> cmd.steps!!
                cmd != null && cmd.action.isNotBlank() && cmd.action != "reply" &&
                    ActionType.fromKey(cmd.action) != ActionType.UNKNOWN -> listOf(cmd)
                else -> null
            }
            if (steps == null) {
                return "Routine samajh nahi aaya. Aise bolo: yaad rakh subah ka routine — " +
                    "flashlight on, phir volume 50, phir weather batao."
            }
            store.save(name, steps)
            return "Routine '$name' yaad rakh liya — ${steps.size} step. " +
                "Chalane ke liye bolo: $name routine chalao."
        }
        if (isRun) {
            val name = routineName(s) ?: return null
            val steps = store.load(name)
                ?: com.jarvis.assistant.util.MacroStore(this).findMatch(name)?.steps?.map {
                    com.jarvis.assistant.model.AssistantCommand(
                        action = it.action, target = it.target, message = it.message
                    )
                }
                ?: return "Aisa routine nahi mila: $name. Pehle bolo — yaad rakh $name routine."
            val out = try {
                executor.execute(
                    com.jarvis.assistant.model.AssistantCommand(action = "multi_step", steps = steps)
                )
            } catch (e: Exception) {
                android.util.Log.e("JarvisService", "Routine failed: ${e.message}")
                "Routine me ek step fail ho gaya."
            }
            return out.ifBlank { "Routine chala diya: $name." }
        }
        return null
    }

    /** "subah ka routine chalao" / "yaad rakh subah ka routine: ..." -> "subah ka" */
    private fun routineName(s: String): String? {
        val idx = s.indexOf("routine")
        if (idx < 0) return null
        val drop = setOf(
            "yaad", "rakh", "rakhna", "karo", "kar", "save", "karo.", "remember", "mera", "apna",
            "is", "iska", "us", "wo", "wah", "ye", "yeh", "ka", "ki", "ke", "ko", "se", "me",
            "chalao", "chala", "do", "de", "chala do", "run", "bhool", "jao", "delete", "hata",
            "mita", "remove", "list", "kaun", "sa", "se", "sabhi", "kya", "the", "aaj", "kal"
        )
        fun clean(part: String): String = part
            .replace(Regex("[:\\-–,]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in drop }
            .joinToString(" ")
            .trim()

        val before = clean(s.substring(0, idx))
        if (before.isNotBlank()) return before
        val after = clean(s.substring(idx + "routine".length))
        return after.ifBlank { null }
    }

    /**
     * Local fallback when the brain is unreachable: never announce obvious
     * promotions/ads; everything else is treated as worth speaking.
     */
    private fun looksPromo(body: String): Boolean {
        val b = body.lowercase()
        val markers = listOf(
            "offer", "sale", "discount", "coupon", "unsubscribe", "click here",
            "limited time", "flat rs", "% off", "use code", "shop now", "buy now",
            "free recharge", "win a", "winner", "congratulations you", "claim now",
            "apply now", "download the app", "install now"
        )
        return markers.any { b.contains(it) }
    }

    /**
     * Wake-word greeting: ask Gemini for a short situational line (time/day/battery),
     * otherwise fall back to a local friendly line. Never formal.
     */
    private suspend fun situationalWakeAck(): String {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val day = java.text.SimpleDateFormat("EEEE", java.util.Locale.getDefault()).format(java.util.Date())
        val time = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date())
        val bat = try {
            val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
            bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) { -1 }
        val low = bat in 0..20
        val late = hour >= 23 || hour < 5

        // Try Gemini for a natural, situation-aware line.
        try {
            val prompt = buildString {
                append("User just said your wake word. It is $day $time. ")
                if (bat >= 0) append("Battery is $bat%. ")
                if (low) append("Battery is low. ")
                if (late) append("It is late night. ")
                append("Greet them warmly and ask how you can help. Keep it one short spoken line.")
            }
            val line = gemini.quickSituationalReply(prompt)
            if (!line.isNullOrBlank()) return line
        } catch (_: Exception) { }

        // Local fallback (no key / no network) — still warm.
        return when {
            low -> "Haan, main hoon. Battery thodi low hai, batao kya karna hai?"
            late -> "Haan, main sun rahi hoon. Itni raat ko kya madad karun?"
            hour < 12 -> "Subah bakhair! Batao, main kya karun?"
            hour < 17 -> "Haan, bol na. Main yahin hoon."
            else -> "Hi! Batao, kya help chahiye?"
        }
    }

    
    private suspend fun buildMorningBriefing(): String {
        val sb = StringBuilder()
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val hello = when {
            hour < 12 -> "Subah bakhair"
            hour < 17 -> "Namaste, dupahar ho gayi"
            else -> "Shubh sandhya"
        }
        val name = try {
            SettingsManager(this).getUserName().let {
                if (it.isBlank() || it == "User") "dost" else it
            }
        } catch (_: Exception) {
            "dost"
        }
        sb.append("$hello, $name. ")

        val time = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
            .format(java.util.Date())
        sb.append("Samay $time. ")

        try {
            val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
            val bat = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            sb.append("Battery $bat percent hai. ")
        } catch (_: Exception) {
        }

        val online = try {
            networkStatus.isOnline()
        } catch (_: Exception) {
            false
        }
        sb.append(if (online) "Network chal raha hai. " else "Network nahi hai. ")

        // Calendar (next events)
        try {
            val cal = com.jarvis.assistant.util.CalendarHelper(this).formatBrief(2)
            if (!cal.contains("permission is not granted") && !cal.contains("No upcoming")) {
                sb.append("Calendar: ").append(cal).append(" ")
            } else if (cal.contains("No upcoming")) {
                sb.append("Aage koi meeting nahi hai. ")
            }
        } catch (_: Exception) {
        }

        // Notifications summary (short)
        try {
            val notifs = com.jarvis.assistant.notifications.JarvisNotificationListener.summaryOrHelp(5)
            if (!notifs.contains("Notification access is off") && !notifs.contains("No active")) {
                // Keep briefing shorter
                val short = if (notifs.length > 350) notifs.take(350) + "…" else notifs
                sb.append(short).append(" ")
            } else if (notifs.contains("Notification access is off")) {
                sb.append("Notification access band hai. ")
            }
        } catch (_: Exception) {
        }

        if (online) {
            try {
                val loc = locationHelper.getCurrentLocation()
                if (loc != null) {
                    val w = weatherClient.getWeather(loc.lat, loc.lon)
                    if (w != null) {
                        sb.append("Mausam ${loc.cityName}: ${w.tempCelsius} degree, ${w.condition}. ")
                    }
                }
            } catch (_: Exception) {
            }
            try {
                val headlines = com.jarvis.assistant.util.NewsClient().topHeadlines(3)
                if (headlines.isNotEmpty()) {
                    sb.append("Top khabrein: ")
                    sb.append(headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString(" "))
                    sb.append(" ")
                }
            } catch (_: Exception) {
            }
        } else {
            sb.append("Offline me weather aur news nahi mil pa rahe. ")
        }

        sb.append("Everything's all set. What would you like to do?")
        return sb.toString()
    }


    private fun extractSpeakableSentences(buffer: String): Pair<List<String>, String> {
        val out = mutableListOf<String>()
        var remaining = buffer
        val re = Regex("(.+?[.!?\\n\u0964])(\\s+|$)", RegexOption.DOT_MATCHES_ALL)
        while (true) {
            val m = re.find(remaining) ?: break
            val sentence = m.groupValues[1].trim()
            val endIdx = m.range.last + 1
            if (sentence.length >= 8) out += sentence
            remaining = remaining.substring(endIdx)
        }
        if (remaining.length > 180) {
            val cut = remaining.lastIndexOf(' ', 180).let { if (it > 60) it else 180 }
            val chunk = remaining.substring(0, cut).trim()
            if (chunk.isNotBlank()) out += chunk
            remaining = remaining.substring(cut).trim()
        }
        return out to remaining
    }

    private suspend fun tryGeminiStreamingReply(speech: String): Pair<String, Boolean>? {
        val sm = SettingsManager(this)
        val geminiKey = sm.getGeminiApiKey().ifBlank { BuildConfig.GEMINI_API_KEY }
        if (geminiKey.isBlank() || !networkStatus.isOnline()) return null

        val lower = speech.lowercase(Locale.getDefault())
        val likelyCommand = listOf(
            "open ", "kholo", "khol ", "call ", "sms ", "message ", "whatsapp", "alarm",
            "timer", "volume ", "brightness", "wifi", "bluetooth", "flashlight", "torch",
            "screenshot", "photo", "video", "camera", "setting", "settings", "play ",
            "search ", "google ", "youtube ", "navigate", "direction", "remind", "yaad",
            "note ", "save ", "turn on", "turn off", "band karo", "chalu karo"
        ).any { lower.contains(it) }
        if (likelyCommand) return null

        val pending = StringBuilder()
        val pendingLock = Any()
        val sentenceQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        var looksJson: Boolean? = null
        var jsonMode = false
        val spokenAll = StringBuilder()
        val maxSpokenChars = 360

        try { com.jarvis.assistant.ui.HudController.speaking() } catch (_: Exception) {}
        listener?.onStateChanged(BrainState.SPEAKING)

        val speakerJob = scope.launch {
            while (!done.get() || sentenceQueue.isNotEmpty()) {
                val sentence = sentenceQueue.poll()
                if (sentence.isNullOrBlank()) {
                    kotlinx.coroutines.delay(60)
                    continue
                }
                if (spokenAll.length >= maxSpokenChars) continue
                val clean = sentence.replace("\\s+".toRegex(), " ").trim()
                if (clean.isBlank()) continue
                val remaining = (maxSpokenChars - spokenAll.length).coerceAtLeast(0)
                val toSpeak = if (clean.length <= remaining) clean else clean.take(remaining).trimEnd() + "..."
                spokenAll.append(toSpeak).append(" ")
                speakSafely(toSpeak)
                if (spokenAll.length >= maxSpokenChars) {
                    while (sentenceQueue.poll() != null) { /* drain */ }
                }
            }
        }

        val full = gemini.streamChat(speech, buildJarvisContext(speech)) { delta ->
            if (jsonMode) return@streamChat
            val snapshot = synchronized(pendingLock) {
                pending.append(delta)
                val trimmed = pending.toString().trimStart()
                if (looksJson == null && trimmed.isNotEmpty()) {
                    looksJson = trimmed.startsWith("{") || trimmed.startsWith("[")
                }
                if (looksJson == true) {
                    jsonMode = true
                    return@streamChat
                }
                val (sentences, rest) = extractSpeakableSentences(pending.toString())
                if (sentences.isNotEmpty()) {
                    pending.clear()
                    pending.append(rest)
                }
                sentences
            }
            if (snapshot.isNotEmpty()) snapshot.forEach { sentenceQueue.offer(it) }
        }

        done.set(true)
        speakerJob.join()

        val raw = (full ?: "").trim()
        if (raw.isBlank()) return null

        if (raw.startsWith("{") || raw.startsWith("[")) {
            val cmd = try { gemini.parseCommandJson(raw) } catch (_: Exception) { null }
            val action = cmd?.action?.trim()?.lowercase().orEmpty()
            val actionable = action.isNotEmpty() && action != "reply" && ActionType.fromKey(action) != ActionType.UNKNOWN
            if (cmd != null && actionable) {
                val spokenResult = try { executor.execute(cmd) } catch (e: Exception) { "Ye kar nahi payi." }
                if (spokenResult.isNotBlank()) {
                    speakSafely(spokenResult)
                    return spokenResult to true
                }
            }
            val msg = cmd?.message?.takeIf { it.isNotBlank() } ?: raw
            speakSafely(msg)
            return msg to true
        }

        val tail = synchronized(pendingLock) { pending.toString().trim() }
        if (tail.isNotBlank() && spokenAll.length < maxSpokenChars) {
            val remaining = (maxSpokenChars - spokenAll.length).coerceAtLeast(0)
            val toSpeak = if (tail.length <= remaining) tail else tail.take(remaining).trimEnd() + "..."
            speakSafely(toSpeak)
            spokenAll.append(toSpeak)
        }

        val finalText = spokenAll.toString().trim().ifBlank { raw }
        return finalText to true
    }

    private suspend fun processSpeech(speech: String): Pair<String, Boolean> {

        // Agentic mode: only explicit triggers. Normal conversation must go to the
        // regular Gemini/offline brain; broad Hindi phrases used to hijack replies.
        val lower = speech.lowercase(Locale.getDefault()).trim()
        val explicitAgentTriggers = listOf(
            "agent mode on",
            "autonomous mode on",
            "jarvis agent mode",
            "agent mode chalu",
            "autonomous mode chalu"
        )
        val isGoalRequest = explicitAgentTriggers.any { lower == it || lower.startsWith("$it ") || lower.contains(it) }

        if (isGoalRequest) {
            val agentLoop = AgentLoop(
                this,
                gemini,
                executor,
                com.jarvis.assistant.executor.RiskConfirmGate
            )
            return agentLoop.startAgentLoopDirect(
                userSpeech = speech,
                cloudReply = { prompt -> cloudReply(prompt) },
                offlineReply = {
                    try { offlineBrain.handle(speech) } catch (_: Exception) { null }
                }
            )
        }

        // Multi-command: try offline first for speed; cloud multi-step only as fallback.
        val segments = com.jarvis.assistant.util.CommandChainSplitter.split(speech)
        if (segments != null && segments.size >= 2 && segments.size <= 5) {
            val offlineReplies = mutableListOf<String>()
            var allOffline = true
            for ((i, seg) in segments.withIndex()) {
                val result = try { offlineBrain.handle(seg, commandsOnly = true) } catch (_: Exception) { null }
                if (result.isNullOrBlank()) {
                    allOffline = false
                    break
                }
                offlineReplies += result.trim()
                if (i < segments.lastIndex) kotlinx.coroutines.delay(120)
            }
            if (allOffline && offlineReplies.isNotEmpty()) {
                val summary = "Kiya gaya: ${offlineReplies.joinToString(". ")}."
                return summary to true
            }

            val geminiKey = SettingsManager(this).getGeminiApiKey().ifBlank { BuildConfig.GEMINI_API_KEY }
            val cloudCmd = if (geminiKey.isNotBlank() && networkStatus.isOnline()) {
                try { gemini.getCommand(speech, buildJarvisContext(speech)) } catch (_: Exception) { null }
            } else null
            if (cloudCmd?.action == "multi_step" && !cloudCmd.steps.isNullOrEmpty()) {
                val steps = cloudCmd.steps!!
                val replies = mutableListOf<String>()
                for ((i, step) in steps.withIndex()) {
                    val result = try { executor.execute(step) } catch (e: Exception) { "Step ${i+1} fail ho gaya" }
                    replies += result.ifBlank { "Done" }
                    if (i < steps.lastIndex) kotlinx.coroutines.delay(120)
                }
                val summary = "Kiya gaya: ${replies.joinToString(". ")}."
                return summary to true
            }

            // Last fallback: run each segment through normal offline handling (allows conversational/offline replies).
            val fallbackReplies = mutableListOf<String>()
            for ((i, seg) in segments.withIndex()) {
                val result = try { offlineBrain.handle(seg) } catch (_: Exception) { null }
                fallbackReplies += (result ?: seg.take(20)).trim()
                if (i < segments.lastIndex) kotlinx.coroutines.delay(120)
            }
            val summary = "Kiya gaya: ${fallbackReplies.joinToString(". ")}."
            return summary to true
        }

        // Voice authentication — checked at most once per service session (not per command),
        // so it's a one-time gate rather than repeated friction. Once it passes, it stays
        // passed until the service restarts.
        if (voiceAuth.isEnabled() && voiceAuth.isEnrolled() && !voiceSessionVerified) {
            val sample = withContext(Dispatchers.IO) { voiceAuth.captureSample() }
            val passed = sample != null && voiceAuth.verify(sample)
            if (!passed) {
                return "Voice authentication fail hua. Command nahi chala. Dobara try karo." to false
            }
            voiceSessionVerified = true
        }

        weatherReplyIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        // Checked before the offline brain so a filename like "upi_osint.py" isn't
        // misread as a "check <contact>"-style command.
        fileCommandReplyIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to true
        }

        sleepWakeIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }
        personaIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }
        chargingAnswerIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }
        translateIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }
        routineIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to true
        }
        screenIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to true
        }
        diaryIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to true
        }
        geoIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }
        podcastIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to true
        }

        suspend fun callOffline(): String? = try {
            offlineBrain.handle(speech)
        } catch (e: SecurityException) {
            "Iske liye permission chahiye. App ki settings me allow kar do."
        } catch (e: Exception) {
            "Ye command chalate waqt kuch gadbad ho gaya."
        }

        suspend fun finishOffline(offlineReply: String?): Pair<String, Boolean> {
            return if (offlineReply == "REQUEST_BRIEFING") {
                try {
                    val b = com.jarvis.assistant.util.BriefingHelper(this).build(includeWeather = networkStatus.isOnline())
                    b.text to true
                } catch (_: Exception) {
                    buildMorningBriefing() to true
                }
            } else if (offlineReply != null) {
                offlineReply to false
            } else if (networkStatus.isOnline()) {
                ("Abhi online brain se connect nahi ho paya. Offline cheezein — app kholna, " +
                    "alarms, volume, flashlight — still work. Mind trying again?") to true
            } else {
                "I'm currently offline and lack a local protocol for that request." to false
            }
        }

        // Gemini is THE brain: with a Gemini key + network it decides (chat AND phone
        // control), Groq acts as the same-persona fallback, and the hardcoded offline
        // brain only runs when both clouds are unavailable. Without a Gemini key the
        // old offline-first order is kept so simple commands stay instant.
        val geminiKey = SettingsManager(this).getGeminiApiKey().ifBlank { BuildConfig.GEMINI_API_KEY }
        val geminiFirst = networkStatus.isOnline() && geminiKey.isNotBlank()

        val result = if (geminiFirst) {
            // Reliable OFFLINE commands first (app launch, volume, wifi, alarms, time,
            // settings, on-device NLU). commandsOnly mode skips small-talk so real
            // conversation still falls through to the cloud brain. This guarantees
            // device-control actions actually execute even when the cloud is slow/down.
            val offlineCmd = try { offlineBrain.handle(speech, commandsOnly = true) }
                catch (_: Exception) { null }
            when {
                offlineCmd == "REQUEST_BRIEFING" -> finishOffline(offlineCmd)  // build the real briefing
                offlineCmd != null -> offlineCmd to false                      // offline command executed
                else -> cloudReply(speech) ?: finishOffline(null)              // conversation/complex -> cloud
            }
        } else {
            val offlineFirst = callOffline()
            if (offlineFirst != null || !networkStatus.isOnline()) {
                finishOffline(offlineFirst)
            } else {
                cloudReply(speech) ?: finishOffline(null)
            }
        }

        offlineBrain.recordInteraction()
        return result
    }

    /**
     * The online half of the pipeline: Gemini is the brain that turns a spoken sentence
     * into an ACTION, so it runs first and its action is executed for real.
     *
     * Groq used to run first and only returns prose, which meant a Gemini key never got
     * a chance to act: "open PhonePe" (not in the hardcoded offline patterns) was answered
     * with a friendly sentence and nothing opened. Now:
     *   Gemini action  -> execute via CommandExecutor -> speak the real outcome
     *   Gemini "reply" -> speak its answer (already written in Jarvis tone)
     *   Gemini down    -> Groq in ACT mode (same schema, same persona — it can execute
     *                     commands too), then the offline brain, then a polite line
     *   No Gemini key  -> offline brain first (instant, no network), then Groq act
     */
    private suspend fun cloudReply(speech: String): Pair<String, Boolean>? {
        val geminiKey = SettingsManager(this).getGeminiApiKey().ifBlank { BuildConfig.GEMINI_API_KEY }
        val groqKey = SettingsManager(this).getGroqApiKey().ifBlank { BuildConfig.GROQ_API_KEY }
        val online = networkStatus.isOnline()

        if (!online) return null

        // Cloud brain order: Gemini parses commands into ACTIONS (and chats); Groq
        // (act mode, same schema) is a fast fallback that can ALSO execute actions.
        // IMPORTANT: never use Groq CHAT mode here — it returns prose without executing
        // anything, which silently broke every command. Real actions run via Gemini
        // below, or Groq act further down.
        val command = if (geminiKey.isNotBlank() && online) {
            try {
                gemini.getCommand(speech, buildJarvisContext(speech))
                    .takeIf { !gemini.lastCallFailed }
            } catch (e: Exception) {
                android.util.Log.w("JarvisService", "Gemini failed: ${e.message}")
                null
            }
        } else null

        val action = command?.action?.trim()?.lowercase().orEmpty()
        val actionable = action.isNotEmpty() &&
            action != "reply" &&
            ActionType.fromKey(action) != ActionType.UNKNOWN

        if (command != null && actionable) {
            try { com.jarvis.assistant.ui.HudController.executing() } catch (_: Exception) {}
            val spoken = try {
                executor.execute(command)
            } catch (e: Exception) {
                android.util.Log.w("JarvisService", "Command failed: ${e.message}")
                "Ye kar nahi payi."
            }
            if (spoken.isNotBlank()) return spoken to true
        }

        // Pure conversation, or Gemini already explained a failure — use its own words
        // instead of paying for a second network round trip.
        command?.message?.takeIf { it.isNotBlank() }?.let { return it to true }

        // Groq fallback (ACT mode, same schema): fast, and can execute phone commands
        // too — not just chat. Uses gemini.systemPrompt for the command schema.
        val groq = if (groqKey.isNotBlank()) try {
            JarvisLlmClient(
                apiKeyProvider = { SettingsManager(this).getGroqApiKey().ifBlank { BuildConfig.GROQ_API_KEY } }
            ).act(
                speech,
                memoryContext = buildJarvisContext(speech),
                systemPrompt = gemini.systemPrompt
            )
        } catch (e: Exception) {
            null
        } else null
        if (groq != null && groq.ok && groq.text.isNotBlank()) {
            val raw = groq.text.trim()
            if (raw.startsWith("{") || raw.startsWith("[")) {
                val gcmd = try { gemini.parseCommandJson(raw) } catch (_: Exception) { null }
                val gact = gcmd?.action?.trim()?.lowercase().orEmpty()
                if (gcmd != null && gact.isNotEmpty() && gact != "reply" &&
                    ActionType.fromKey(gact) != ActionType.UNKNOWN
                ) {
                    try { com.jarvis.assistant.ui.HudController.executing() } catch (_: Exception) {}
                    val spoken = try {
                        executor.execute(gcmd)
                    } catch (e: Exception) {
                        android.util.Log.e("JarvisService", "Groq command failed: ${e.message}")
                        "Ye kar nahi payi."
                    }
                    if (spoken.isNotBlank()) return spoken to true
                }
                gcmd?.message?.takeIf { it.isNotBlank() }?.let { return it to true }
            }
            return raw to true
        }

        // Both clouds down — caller falls back to the offline brain.
        return null
    }

    /**
     * If the user mentioned a filename (e.g. "upi_osint.py padho" or "fix errors in main.py"),
     * finds it on shared storage, reads it, and hands it to the cloud LLM along with the
     * user's original phrasing. Returns null if no filename was mentioned so the normal
     * pipeline continues untouched.
     */
    private suspend fun fileCommandReplyIfAsked(speech: String): String? {
        val fileName = FileFinder.extractFileName(speech) ?: return null

        if (!FileFinder.hasStorageAccess()) {
            return "File padhne ke liye storage access chahiye. \"All files access\" " +
                "for Jarvis in Settings, then try again."
        }
        if (!networkStatus.isOnline()) {
            return "Lagta hai file ka naam hai, par file padhne ke liye cloud brain chahiye aur abhi offline hoon."
        }

        val file = withContext(Dispatchers.IO) { FileFinder.findFile(fileName) }
            ?: return "Is device me \"$fileName\" naam ki file nahi mili."

        val content = withContext(Dispatchers.IO) { FileFinder.readTextCapped(file) }
            ?: return "I found \"$fileName\" but couldn't read it — it may not be a text file."

        val combined = buildString {
            append("The user said: \"").append(speech).append("\"\n\n")
            append("Attached file \"").append(fileName).append("\" (path: ").append(file.absolutePath).append("):\n\n")
            append("```\n").append(content).append("\n```\n\n")
            append("Respond to their request about this file.")
        }

        val result = try {
            JarvisLlmClient(apiKeyProvider = { SettingsManager(this).getGroqApiKey().ifBlank { BuildConfig.GROQ_API_KEY } }).chat(combined)
        } catch (e: Exception) {
            null
        }

        return if (result != null && result.ok && result.text.isNotBlank()) {
            result.text
        } else {
            "I found the file but couldn't process it right now."
        }
    }

    /** Phase 5 — "Live weather aur location". Returns null if the speech isn't a weather question. */
    private suspend fun weatherReplyIfAsked(speech: String): String? {
        val lower = speech.lowercase()
        val isWeatherQuestion = listOf("weather", "temperature", "mausam", "kitni garmi", "kitni thand")
            .any { lower.contains(it) }
        if (!isWeatherQuestion) return null

        if (!networkStatus.isOnline()) return "I need an internet connection to check the weather."

        val location = locationHelper.getCurrentLocation()
            ?: return "Current location nahi mil pa rahi. Location permission de do."
        val weather = weatherClient.getWeather(location.lat, location.lon)
            ?: return "Abhi weather service se baat nahi ho payi."

        return "It's ${weather.tempCelsius}°C and ${weather.condition} in ${location.cityName}."
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Jarvis Assistant", NotificationManager.IMPORTANCE_DEFAULT
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    /** Phase 5 — "Daily activity summary", scheduled once for ~8 PM every day. */
    private fun scheduleDailySummary() {
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        val receiverIntent = Intent(this, DailySummaryReceiver::class.java).apply {
            action = DailySummaryReceiver.ACTION_DAILY_SUMMARY
        }
        val pendingIntent = PendingIntent.getBroadcast(
            this, 0, receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerTime = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 20)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            if (before(Calendar.getInstance())) add(Calendar.DAY_OF_YEAR, 1)
        }

        try {
            alarmManager.setInexactRepeating(
                AlarmManager.RTC,
                triggerTime.timeInMillis,
                AlarmManager.INTERVAL_DAY,
                pendingIntent
            )
        } catch (e: SecurityException) {
            // SCHEDULE_EXACT_ALARM not granted on some OEMs — daily summary just won't fire;
            // "my routine" by voice still works on demand regardless.
        }
    }

    private fun buildNotification(text: String): android.app.Notification {
        val listenIntent = Intent(this, com.jarvis.assistant.widget.JarvisWidgetActionReceiver::class.java).apply {
            action = com.jarvis.assistant.widget.JarvisWidgetActionReceiver.ACTION_START_LISTENING
        }
        val listenPendingIntent = PendingIntent.getBroadcast(
            this, 0, listenIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openApp = Intent(this, com.jarvis.assistant.MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 2, openApp, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S")
            .setContentText(text.ifBlank { "Standing by · tap Listen" })
            .setSmallIcon(R.drawable.ic_mic)
            .setColor(0xFF00D9FF.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPi)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(text.ifBlank { "Standing by. Use Listen for voice commands without unlocking." })
            )
            .addAction(R.drawable.ic_mic, "Listen", listenPendingIntent)
            .build()
    }

    inner class LocalBinder : Binder() {
        fun getService(): AssistantForegroundService = this@AssistantForegroundService
    }
    private val binder = LocalBinder()
    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        try { openWake?.stop() } catch (_: Exception) {}
        try { callAnnouncer?.stop() } catch (_: Exception) {}
        try { powerReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        mainHandler.removeCallbacksAndMessages(null)
        proactive?.stop()
        proactive = null
        if (::porcupine.isInitialized) porcupine.stop()
        stt.stopContinuous()
        stt.destroy()
        tts.shutdown()
        if (pcBridge.isRunning) pcBridge.stop()
        super.onDestroy()
    }
}
