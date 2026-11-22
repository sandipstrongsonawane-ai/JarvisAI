package com.jarvis.assistant.service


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
import com.jarvis.assistant.brain.BrainState
import com.jarvis.assistant.brain.OfflineBrain
import com.jarvis.assistant.executor.CommandExecutor
import com.jarvis.assistant.executor.MultiStepExecutor
import com.jarvis.assistant.executor.MultiActionPlanner
import com.jarvis.assistant.executor.ActionQueueInterruption
import com.jarvis.assistant.executor.ActionQueueInterruptionParser
import com.jarvis.assistant.executor.RiskConfirmGate
import com.jarvis.assistant.network.PcBridgeServer
import com.jarvis.assistant.util.FileFinder
import com.jarvis.assistant.util.LocationHelper
import com.jarvis.assistant.util.NetworkStatusManager
import com.jarvis.assistant.util.WeatherClient
import com.jarvis.assistant.util.PersistentMemory
import com.jarvis.assistant.util.SettingsManager
import com.jarvis.assistant.voice.SpeechToText
import com.jarvis.assistant.voice.TextToSpeechHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import com.jarvis.assistant.ai.DeepSeekClient
import com.jarvis.assistant.ai.BrainRouteDecider
import com.jarvis.assistant.util.ConversationContext
import com.jarvis.assistant.util.LearningPartner
import com.jarvis.assistant.util.EmotionalIntelligence

/**
 * Always-alive foreground service. The on-device wake detector calls
 * startListeningCycle() on wake, rather than this service polling continuously —
 * continuous SpeechRecognizer usage will drain battery fast and Android will kill it.
 *
 * Command routing is offline-first: OfflineBrain handles supported device actions.
 * Natural conversation uses DeepSeek online; already-configured Groq then Gemini
 * are optional, time-bounded fallbacks only when local inference is unavailable.
 */
class AssistantForegroundService : Service() {

    private lateinit var stt: SpeechToText
    private var callAnnouncer: com.jarvis.assistant.util.IncomingCallAnnouncer? = null
    private lateinit var tts: TextToSpeechHelper
    private lateinit var executor: CommandExecutor
    private lateinit var deepSeekClient: DeepSeekClient
    private lateinit var groqClient: com.jarvis.assistant.ai.JarvisLlmClient
    private lateinit var geminiClient: com.jarvis.assistant.ai.GeminiClient
    private lateinit var aiProviderManager: com.jarvis.assistant.ai.AiProviderManager
    private val conversationContext = ConversationContext()
    private lateinit var offlineBrain: OfflineBrain
    private lateinit var networkStatus: NetworkStatusManager
    private lateinit var weatherClient: WeatherClient
    private lateinit var locationHelper: LocationHelper
    private lateinit var pcBridge: PcBridgeServer
    private lateinit var voiceAuth: com.jarvis.assistant.voice.VoiceAuthManager
    private var voicuteWake: com.voicute.wakeword.VoicuteWakeWordEngine? = null
    private var voiceSessionVerified = false
    @Volatile private var awaitingScreenChoice = false
    @Volatile private var activeActionQueueCancellation: AtomicBoolean? = null
    @Volatile private var activeActionQueueCompletion: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private val scope = CoroutineScope(Dispatchers.Main)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var proactive: com.jarvis.assistant.util.ProactiveAlertManager? = null
    private val proactiveTick = object : Runnable {
        override fun run() {
            proactive?.tick()
            mainHandler.postDelayed(this, 5 * 60_000L)
        }
    }
    var listener: AssistantListener? = null
    private var lastListenCycleMs = 0L
    private var listenCycleRunning = false
    @Volatile private var externalMicSessionActive = false
    private var wakeRetryAttempt = 0
    private var wakeRetryPosted = false
    private var wakeStartGeneration = 0
    // Invalidates delayed mic-release/rearm callbacks when a newer session takes ownership.
    private var wakeResumeGeneration = 0
    @Volatile private var wakeStartInProgress = false
    private var wakeCpuLock: android.os.PowerManager.WakeLock? = null
    private val wakeRetryRunnable = Runnable {
        wakeRetryPosted = false
        if (!externalMicSessionActive && !listenCycleRunning && !wakeStartInProgress) startWakeWordListening()
    }

    interface AssistantListener {
        fun onStateChanged(state: BrainState)
        fun onTranscript(text: String)
        fun onResponse(text: String, fromCloud: Boolean)
    }

    companion object {
        const val CHANNEL_ID = "jarvis_channel"
        const val NOTIF_ID = 101
        const val ACTION_EXECUTE_DEFERRED_COMMAND = "com.jarvis.assistant.EXECUTE_DEFERRED_COMMAND"
        const val ACTION_PAUSE_WAKE_FOR_EXTERNAL_MIC = "com.jarvis.assistant.PAUSE_WAKE_FOR_EXTERNAL_MIC"
        const val ACTION_RESUME_WAKE_AFTER_EXTERNAL_MIC = "com.jarvis.assistant.RESUME_WAKE_AFTER_EXTERNAL_MIC"
    }

    override fun onCreate() {
        super.onCreate()
        stt = SpeechToText(this)
        // Hard stop any residual continuous STT from previous process death
        try { stt.stopContinuous() } catch (_: Exception) {}
        tts = TextToSpeechHelper(this)
        callAnnouncer = com.jarvis.assistant.util.IncomingCallAnnouncer(this) { tts }
        try { callAnnouncer?.start() } catch (_: Exception) {}
        executor = CommandExecutor(this)
        // OfflineBrain is the only local command brain. DeepSeek is the primary online reasoning brain.
        // API keys are read only from encrypted runtime storage and are never embedded in the APK.
        deepSeekClient = DeepSeekClient(
            apiKeyProvider = { SettingsManager(this).getDeepSeekApiKey() }
        )
        // Keep existing optional Groq/Gemini providers as fallbacks.
        groqClient = com.jarvis.assistant.ai.JarvisLlmClient(
            apiKeyProvider = { SettingsManager(this).getGroqApiKey() }
        )
        geminiClient = com.jarvis.assistant.ai.GeminiClient(
            apiKeyProvider = { SettingsManager(this).getGeminiApiKey() }
        )
        val providerRegistry = com.jarvis.assistant.ai.AiProviderRegistry()
        providerRegistry.register(com.jarvis.assistant.ai.FunctionalAiProvider("deepseek", "DeepSeek") { prompt, history ->
            val result = deepSeekClient.chat(prompt, history)
            com.jarvis.assistant.ai.ProviderReply(result.ok, result.text, result.error)
        })
        providerRegistry.register(com.jarvis.assistant.ai.FunctionalAiProvider("groq", "Groq") { prompt, history ->
            val result = groqClient.chat(prompt, history)
            com.jarvis.assistant.ai.ProviderReply(result.ok, result.text, result.error)
        })
        providerRegistry.register(com.jarvis.assistant.ai.FunctionalAiProvider("gemini", "Gemini") { prompt, _ ->
            val command = geminiClient.getCommand(prompt)
            val responseText = when {
                command.action == "multi_step" && !command.steps.isNullOrEmpty() -> {
                    org.json.JSONObject().put("steps", org.json.JSONArray().apply {
                        command.steps.forEach { step ->
                            put(org.json.JSONObject()
                                .put("action", step.action)
                                .put("target", step.target)
                                .put("message", step.message))
                        }
                    }).toString()
                }
                command.action == "reply" && !command.message.isNullOrBlank() -> command.message.orEmpty()
                command.action != "reply" && command.action != "unknown" -> org.json.JSONObject()
                    .put("action", command.action)
                    .put("target", command.target)
                    .put("message", command.message)
                    .toString()
                else -> ""
            }
            com.jarvis.assistant.ai.ProviderReply(
                responseText.isNotBlank(),
                responseText,
                if (responseText.isBlank()) "Gemini returned no usable plan or reply" else null
            )
        })
        providerRegistry.register(com.jarvis.assistant.ai.OpenAiCompatibleProvider(
            id = "custom",
            displayName = "Custom AI",
            apiKey = { SettingsManager(this).getCustomAiApiKey() },
            baseUrl = { SettingsManager(this).getCustomAiBaseUrl() },
            model = { SettingsManager(this).getCustomAiModel() }
        ))
        aiProviderManager = com.jarvis.assistant.ai.AiProviderManager(providerRegistry)

        networkStatus = NetworkStatusManager(this)
        weatherClient = WeatherClient(SettingsManager(this).getOpenWeatherApiKey())
        locationHelper = LocationHelper(this)
        pcBridge = PcBridgeServer(this) { speech -> processSpeech(speech) }
        voiceAuth = com.jarvis.assistant.voice.VoiceAuthManager(this)
        voicuteWake = com.voicute.wakeword.VoicuteWakeWordEngine(applicationContext)
        offlineBrain = OfflineBrain(this, executor) { turnOn ->
            if (turnOn) pcBridge.start() else pcBridge.stop()
        }
        createNotificationChannel()
        scheduleDailySummary()
        proactive = com.jarvis.assistant.util.ProactiveAlertManager(this) { msg ->
            mainHandler.post {
                try { try { com.jarvis.assistant.ui.HudController.speaking() } catch (_: Exception) {}
                    tts.speakQueued(msg) } catch (_: Exception) {}
            }
        }
        proactive?.start()
        mainHandler.postDelayed(proactiveTick, 60_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            android.util.Log.w("JarvisService", "Microphone permission missing; refusing microphone foreground service start")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification("J.A.R.V.I.S. online — say Hey Jarvis"))
        when (intent?.action) {
            ACTION_PAUSE_WAKE_FOR_EXTERNAL_MIC -> {
                externalMicSessionActive = true
                wakeResumeGeneration++
                wakeStartGeneration++
                listenCycleRunning = false
                releaseAllMics()
                releaseWakeCpuLock()
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                android.util.Log.i("JarvisService", "Wake microphone paused for an external capture session")
                return START_STICKY
            }
            ACTION_RESUME_WAKE_AFTER_EXTERNAL_MIC -> {
                externalMicSessionActive = false
                wakeStartGeneration++
                wakeRetryAttempt = 0
                wakeRetryPosted = false
                mainHandler.removeCallbacks(wakeRetryRunnable)
                android.util.Log.i("JarvisService", "Wake microphone resume requested after external capture session")
                // AudioRecord release can lag behind the enrollment Activity/TTS teardown.
                mainHandler.postDelayed({ startWakeWordListening() }, 700L)
                return START_STICKY
            }
        }
        if (intent?.action == ACTION_EXECUTE_DEFERRED_COMMAND) {
            releaseAllMics()
            val action = intent.getStringExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_ACTION).orEmpty()
            val target = intent.getStringExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_TARGET)
            val message = intent.getStringExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_MESSAGE)
            val commandJson = intent.getStringExtra(com.jarvis.assistant.RuntimePermissionActivity.EXTRA_COMMAND_JSON)
            scope.launch {
                val command = commandJson?.let { raw ->
                    try { commandFromJson(org.json.JSONObject(raw)) } catch (_: Exception) { null }
                } ?: com.jarvis.assistant.model.AssistantCommand(action, target, message)
                val result = try {
                    executeAssistantCommand(command, confirmed = true)
                } catch (e: Exception) {
                    android.util.Log.e("JarvisService", "Deferred action failed", e)
                    "The action failed after permission was granted: ${e.message ?: "unknown error"}."
                }
                listener?.onStateChanged(BrainState.SPEAKING)
                listener?.onResponse(result, false)
                tts.speak(result)
                resumeWakeSoon(2500L)
            }
            return START_STICKY
        }
        // Siri-style: on-device KWS only (not continuous Google STT).
        try { stt.stopContinuous() } catch (_: Exception) {}
        startWakeWordListening()
        val action = intent?.action
        if (action == com.jarvis.assistant.widget.JarvisWidgetActionReceiver.ACTION_START_LISTENING) {
            startListeningCycle()
        }
        return START_STICKY
    }


    /** Voicute is the only standby wake engine; STT owns the mic only after detection. */
    private fun releaseAllMics() {
        try { voicuteWake?.stop() } catch (_: Exception) {}
        try { stt.stopContinuous() } catch (_: Exception) {}
    }

    private fun startWakeWordListening() {
        if (externalMicSessionActive) {
            android.util.Log.i("JarvisService", "Voicute wake start blocked: external microphone session active")
            return
        }
        if (listenCycleRunning || wakeStartInProgress) {
            android.util.Log.d("JarvisService", "Voicute wake start deferred: command mic or startup already owns the pipeline")
            return
        }
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (!sm.getBackgroundListen() && !sm.getWakeWordEnabled()) {
            try { voicuteWake?.stop() } catch (_: Exception) {}
            releaseWakeCpuLock()
            try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
            android.util.Log.i("JarvisService", "Wake off in settings")
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            android.util.Log.w("JarvisService", "Voicute wake start skipped: microphone permission missing")
            try { voicuteWake?.stop() } catch (_: Exception) {}
            releaseWakeCpuLock()
            return
        }

        holdWakeCpuLock()
        val generation = ++wakeStartGeneration
        try { stt.stopContinuous() } catch (_: Exception) {}
        try { voicuteWake?.stop() } catch (_: Exception) {}
        val detector = voicuteWake
            ?: com.voicute.wakeword.VoicuteWakeWordEngine(applicationContext).also { voicuteWake = it }

        // AudioCapture.start() waits for AudioRecord RECORDSTATE_RECORDING.
        // Run blocking startup off-main and verify it remains the current mic owner.
        wakeStartInProgress = true
        scope.launch(Dispatchers.IO) {
            val started = try {
                detector.start(
                    onWake = {
                        mainHandler.post {
                            if (voicuteWake === detector &&
                                generation == wakeStartGeneration &&
                                !listenCycleRunning &&
                                !externalMicSessionActive
                            ) {
                                wakeRetryAttempt = 0
                                wakeRetryPosted = false
                                mainHandler.removeCallbacks(wakeRetryRunnable)
                                android.util.Log.i("JarvisService", "Hey Jarvis detected by Voicute on-device KWS")
                                try { detector.stop() } catch (_: Exception) {}
                                try { com.jarvis.assistant.ui.HudController.listening() } catch (_: Exception) {}
                                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.show(this@AssistantForegroundService) } catch (_: Exception) {}
                                startListeningCycle(acknowledgeWake = true)
                            }
                        }
                    },
                    onError = {
                        mainHandler.post {
                            if (voicuteWake === detector && generation == wakeStartGeneration) {
                                wakeStartInProgress = false
                                try { detector.stop() } catch (_: Exception) {}
                                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                                android.util.Log.e("JarvisService", "Voicute microphone/inference failed; scheduling recovery")
                                scheduleWakeResumeRetry()
                            }
                        }
                    }
                ) && detector.isRunning()
            } catch (error: Throwable) {
                android.util.Log.e("JarvisService", "Voicute wake startup failed", error)
                // Match the native-initialization safety guard: clean up any partially
                // initialized wake resources without allowing cleanup failure to kill the service.
                try {
                    detector.stop()
                } catch (cleanupError: Throwable) {
                    android.util.Log.w("JarvisService", "Voicute wake cleanup after startup failure also failed", cleanupError)
                }
                false
            }
            mainHandler.post {
                if (generation != wakeStartGeneration || externalMicSessionActive || listenCycleRunning) {
                    try { detector.stop() } catch (_: Exception) {}
                    if (voicuteWake === detector) wakeStartInProgress = false
                    return@post
                }
                wakeStartInProgress = false
                if (started) {
                    wakeRetryAttempt = 0
                    wakeRetryPosted = false
                    mainHandler.removeCallbacks(wakeRetryRunnable)
                    android.util.Log.i("JarvisService", "Voicute wake standby active; AudioRecord confirmed ready")
                    try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                    listener?.onStateChanged(BrainState.IDLE)
                } else {
                    try { detector.stop() } catch (_: Exception) {}
                    android.util.Log.e("JarvisService", "Voicute microphone/model unavailable; scheduling retry")
                    scheduleWakeResumeRetry()
                }
            }
        }
    }

    private fun holdWakeCpuLock() {
        try {
            val power = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val lock = wakeCpuLock ?: power.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:VoicuteWake"
            ).also {
                it.setReferenceCounted(false)
                wakeCpuLock = it
            }
            if (!lock.isHeld) {
                lock.acquire()
                android.util.Log.i("JarvisService", "Partial CPU wake lock acquired for always-on Voicute inference")
            }
        } catch (error: Exception) {
            android.util.Log.e("JarvisService", "Could not acquire CPU wake lock; Android may suspend standby inference", error)
        }
    }

    private fun releaseWakeCpuLock() {
        try {
            wakeCpuLock?.let { if (it.isHeld) it.release() }
        } catch (error: Exception) {
            android.util.Log.w("JarvisService", "CPU wake lock release failed", error)
        }
    }

    private fun scheduleWakeResumeRetry() {
        if (externalMicSessionActive || wakeRetryPosted || listenCycleRunning || wakeStartInProgress) return
        val sm = com.jarvis.assistant.util.SettingsManager(this)
        if (!sm.getBackgroundListen() && !sm.getWakeWordEnabled()) return
        val delays = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
        val delayMs = delays[wakeRetryAttempt.coerceIn(0, delays.lastIndex)]
        wakeRetryAttempt = (wakeRetryAttempt + 1).coerceAtMost(delays.lastIndex)
        wakeRetryPosted = true
        android.util.Log.w("JarvisService", "Scheduling Voicute recovery retry #$wakeRetryAttempt in ${delayMs}ms")
        mainHandler.postDelayed(wakeRetryRunnable, delayMs)
    }

    /** Text chat — command-aware path shared with voice input. */
    fun submitText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        handleUserSpeech(trimmed, requireVoiceAuth = false)
    }

    /** Direct local-AI path for already-read attachments; skips filename command detection. */
    fun submitChatText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        listener?.onTranscript(trimmed)
        listener?.onStateChanged(BrainState.THINKING)
        scope.launch {
            val settings = SettingsManager(this@AssistantForegroundService)
            val memory = PersistentMemory(this@AssistantForegroundService)
            val history = conversationContext.getRecentMessages(8).map { message ->
                (if (message.isUserInput) "user" else "assistant") to message.text
            }
            conversationContext.addMessage(trimmed, isUserInput = true)
            val result = try {
                deepSeekClient.chat(
                    userMessage = trimmed,
                    history = history,
                    memoryContext = memory.buildMemoryContext(settings.getUserName()),
                    emotionalGuidance = EmotionalIntelligence.guidanceFor(trimmed)
                )
            } catch (error: Exception) {
                android.util.Log.e("JarvisService", "DeepSeek attachment chat failed", error)
                DeepSeekClient.Result(false, error = error.message ?: "DeepSeek request failed")
            }
            val reply = if (result.ok) result.text else
                "Jarvis could not process this attachment. ${result.error ?: "Add a DeepSeek API key in Settings and check internet access."}"
            conversationContext.addMessage(reply, isUserInput = false)
            listener?.onStateChanged(BrainState.SPEAKING)
            listener?.onResponse(reply, result.ok)
            tts.speak(
                if (reply.contains(96.toChar().toString().repeat(3)) || reply.length > 400)
                    "I've displayed the full details on screen for your review."
                else reply
            )
        }
    }


    private fun forceReleaseCommandMic() {
        try { stt.stopContinuous() } catch (_: Exception) {}
        try { voicuteWake?.stop() } catch (_: Exception) {}

        listenCycleRunning = false
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
    }

    private fun resumeWakeSoon(delayMs: Long = 1800L) {
        val generation = ++wakeResumeGeneration
        mainHandler.postDelayed({
            // A newer manual/STT/external-mic session owns the microphone now.
            if (generation != wakeResumeGeneration || externalMicSessionActive || listenCycleRunning) return@postDelayed
            try {
                // Critical: Google STT must be fully stopped before the wake detector reacquires AudioRecord
                forceReleaseCommandMic()
                // Small gap so AudioRecord is free
                mainHandler.postDelayed({
                    if (generation != wakeResumeGeneration || externalMicSessionActive || listenCycleRunning) return@postDelayed
                    try {
                        startWakeWordListening()
                        android.util.Log.i("JarvisService", "Hey Jarvis wake armed")
                    } catch (e: Exception) {
                        android.util.Log.w("JarvisService", "resume wake: " + e.message)
                    }
                }, 350L)
            } catch (e: Exception) {
                android.util.Log.w("JarvisService", "resume wake: " + e.message)
            }
        }, delayMs)
    }





    private fun startFollowUpListen() {
        if (externalMicSessionActive) return
        wakeResumeGeneration++
        mainHandler.postDelayed({
            if (externalMicSessionActive) return@postDelayed
            if (listenCycleRunning) return@postDelayed

            try { voicuteWake?.stop() } catch (_: Exception) {}
            try { stt.stopContinuous() } catch (_: Exception) {}
            listenCycleRunning = true
            lastListenCycleMs = System.currentTimeMillis()
            try { com.jarvis.assistant.ui.HudController.listening() } catch (_: Exception) {}
            try { com.jarvis.assistant.ui.ActivationEdgeOverlay.show(this@AssistantForegroundService) } catch (_: Exception) {}
            listener?.onStateChanged(BrainState.LISTENING)
            try {
                stt.listenOnce(
                    onResult = { speech ->
                        listenCycleRunning = false
                        try { stt.stopContinuous() } catch (_: Exception) {}
                        val s = speech.trim()
                        val cancel = s.equals("stop", true) || s.equals("cancel", true) ||
                            s.equals("never mind", true) || s.equals("nevermind", true) ||
                            s.equals("bas", true) || s.equals("cancel karo", true)
                        if (s.isNotBlank() && cancel) {
                            val interrupted = interruptActiveActionQueue()
                            val reply = if (interrupted) "Theek hai. Remaining actions cancel kar diye." else "Theek hai."
                            listener?.onResponse(reply, false)
                            tts.speak(reply)
                        } else if (s.isNotBlank()) {
                            handleUserSpeech(s)
                        } else {
                            try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                            try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                            listener?.onStateChanged(BrainState.IDLE)
                            resumeWakeSoon(600L)
                        }
                    },
                    onError = {
                        listenCycleRunning = false
                        try { stt.stopContinuous() } catch (_: Exception) {}
                        try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                        listener?.onStateChanged(BrainState.IDLE)
                        resumeWakeSoon(600L)
                    }
                )
            } catch (_: Exception) {
                listenCycleRunning = false
                resumeWakeSoon(600L)
            }
        }, 2200L) // after reply TTS starts
    }

    private fun interruptActiveActionQueue(): Boolean {
        val cancellation = activeActionQueueCancellation ?: return false
        cancellation.set(true)
        android.util.Log.i("JarvisService", "Active action queue cancellation requested")
        return true
    }

    fun startListeningCycle(acknowledgeWake: Boolean = false) {
        if (externalMicSessionActive) {
            android.util.Log.i("JarvisService", "Listening cycle blocked: external microphone session active")
            return
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            android.util.Log.w("JarvisService", "Listening cycle blocked: microphone permission missing")
            listenCycleRunning = false
            listener?.onStateChanged(BrainState.ERROR)
            return
        }
        interruptActiveActionQueue() // a manual mic takeover interrupts the remaining queued actions
        wakeResumeGeneration++ // invalidate any stale delayed standby re-arm
        val now = System.currentTimeMillis()
        // Allow re-tap after 1.5s (old 8s gate blocked reactor retries)
        if (listenCycleRunning && now - lastListenCycleMs < 1500L) {
            android.util.Log.d("JarvisService", "listen cycle busy")
            return
        }
        wakeStartGeneration++ // cancel any delayed standby start before taking command mic
        try { voicuteWake?.stop() } catch (_: Exception) {}
        lastListenCycleMs = now
        listenCycleRunning = true

        // A manual tap interrupts any current TTS reply and takes control immediately.
        try { tts.stop() } catch (_: Exception) {}
        // Hold wake engines OFF for entire command window
                        
        try { stt.stopContinuous() } catch (_: Exception) {}
        // Note: do not removeCallbacksAndMessages(null) — that kills proactive timers.

        try { com.jarvis.assistant.ui.HudController.listening() } catch (_: Exception) {}
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.show(this) } catch (_: Exception) {}
        listener?.onStateChanged(BrainState.LISTENING)
        try {
            android.widget.Toast.makeText(this, "Listening…", android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}

        // Start command recognition directly after the wake phrase. No spoken
        // acknowledgement or activation tone should be injected into the mic handoff.

        // Safety timeout (longer session)
        mainHandler.postDelayed({
            if (listenCycleRunning && System.currentTimeMillis() - lastListenCycleMs >= 20000L) {
                listenCycleRunning = false
                try { stt.stopContinuous() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                listener?.onStateChanged(BrainState.IDLE)
                android.util.Log.w("JarvisService", "listen cycle timed out — reset")
                resumeWakeSoon(800L)
            }
        }, 20000L)

        fun beginStt(retry: Boolean = false) {
            try {
                                        
                stt.listenOnce(
                    onResult = { speech ->
                        listenCycleRunning = false
                        try { stt.stopContinuous() } catch (_: Exception) {}
                        val s = speech.trim()
                        val echo = s.equals("ji sagar", true) ||
                            s.equals("jee sagar", true) ||
                            s.equals("yes sir", true) ||
                            s.equals("yes ma'am", true) ||
                            s.equals("yes mam", true) ||
                            s.equals("yes", true) ||
                            s.equals("listening", true)
                        android.util.Log.i("JarvisService", "STT result: [$s] echo=$echo")
                        if (s.isNotBlank() && !echo) {
                            handleUserSpeech(s)
                        } else if (!retry) {
                            // Empty/echo recognition is common right after wake. Retry once
                            // while keeping this command session alive before returning to standby.
                            listenCycleRunning = true
                            android.util.Log.w("JarvisService", "STT blank/echo result — retrying once")
                            val sessionStartedAt = lastListenCycleMs
                            mainHandler.postDelayed({
                                if (listenCycleRunning && lastListenCycleMs == sessionStartedAt) {
                                    beginStt(retry = true)
                                }
                            }, 450L)
                        } else {
                            try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                            try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                            listener?.onStateChanged(BrainState.IDLE)
                            resumeWakeSoon(1200L)
                        }
                    },
                    onError = {
                        // One automatic retry (speech timeout / no-match is common)
                        if (!retry && listenCycleRunning) {
                            android.util.Log.w("JarvisService", "STT error — retry once")
                            mainHandler.postDelayed({ beginStt(retry = true) }, 400L)
                        } else {
                            listenCycleRunning = false
                            try { stt.stopContinuous() } catch (_: Exception) {}
                            try { com.jarvis.assistant.ui.HudController.idle() } catch (_: Exception) {}
                            try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
                            listener?.onStateChanged(BrainState.IDLE)
                            android.util.Log.w("JarvisService", "STT onError final")
                            resumeWakeSoon(1200L)
                        }
                    }
                )
            } catch (e: Exception) {
                listenCycleRunning = false
                android.util.Log.e("JarvisService", "listenOnce failed: ${e.message}")
                listener?.onStateChanged(BrainState.IDLE)
                resumeWakeSoon(1200L)
            }
        }

        // A wake-word activation gets a short spoken acknowledgement. Wait for TTS
        // to finish before opening SpeechRecognizer so both engines never compete for mic.
        if (acknowledgeWake) {
            tts.speak("Ji Sagar, boliye.")
            scope.launch {
                val deadline = System.currentTimeMillis() + 3500L
                while (listenCycleRunning && tts.isSpeaking() &&
                    System.currentTimeMillis() < deadline
                ) {
                    delay(100L)
                }
                if (listenCycleRunning) {
                    delay(200L) // let the final audio buffer leave the speaker
                    if (listenCycleRunning) beginStt(false)
                }
            }
        } else {
            // Manual Listen remains immediate and does not add an acknowledgement.
            beginStt(false)
        }
    }


    private fun handleUserSpeech(speech: String, requireVoiceAuth: Boolean = true) {
        interruptActiveActionQueue() // a new/corrected request supersedes the active sequence
        listener?.onTranscript(speech)
        try { com.jarvis.assistant.ui.ActivationEdgeOverlay.hide() } catch (_: Exception) {}
        listener?.onStateChanged(BrainState.THINKING)

        scope.launch {
            // A replacement command waits for the currently executing device action
            // to return; cancellation prevents the next queued step from starting.
            activeActionQueueCompletion?.await()
            val (resultText, fromCloud) = processSpeech(speech, requireVoiceAuth)
            conversationContext.addMessage(speech, isUserInput = true)
            conversationContext.addMessage(resultText, isUserInput = false)

            listener?.onStateChanged(BrainState.SPEAKING)
            listener?.onResponse(resultText, fromCloud)

            // A full code listing read aloud is useless and slow — speak a short line
            // instead when the reply is a code block or unusually long, while the full
            // text still reaches the screen via onResponse() above.
            val speechText = if (resultText.contains("```") || resultText.length > 400) {
                "I've displayed the full details on screen for your review, sir."
            } else {
                resultText
            }
            tts.speak(speechText)
            // Wait for the selected voice (cloud or Android) to finish before
            // reopening the microphone. This prevents TTS echo and clipped replies.
            val speechFinished = withTimeoutOrNull(45_000L) {
                while (tts.isSpeaking()) delay(100L)
                true
            } ?: false
            if (!speechFinished) {
                android.util.Log.w("JarvisService", "TTS completion timed out; stopping playback before listening")
                tts.stop()
            }
            // Preserve the proven #456 post-reply follow-up window.
            // Voicute remains the only standby wake engine; the one-shot STT
            // follow-up closes on result/timeout/error and then re-arms Voicute.
            if (!listenCycleRunning && !externalMicSessionActive) {
                android.util.Log.i("JarvisService", "Reply complete; opening #456-style follow-up window")
                startFollowUpListen()
            }
        }
    }

    /**
     * Shared reasoning pipeline used both by on-device voice input and by the PC bridge
     * (Phase 5). Order: weather (needs network+location, handled specially since it doesn't
     * fit the pure offline/cloud split) → file lookup (if a filename was mentioned) →
     * offline brain → DeepSeek online brain → optional Groq/Gemini fallback.
     */
    
    private suspend fun buildMorningBriefing(): String {
        val sb = StringBuilder()
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val hello = when {
            hour < 12 -> "Good morning"
            hour < 17 -> "Good afternoon"
            else -> "Good evening"
        }
        val name = try {
            SettingsManager(this).getUserName().let {
                if (it.isBlank() || it == "User") "sir" else it
            }
        } catch (_: Exception) {
            "sir"
        }
        sb.append("$hello, $name. ")

        val time = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
            .format(java.util.Date())
        sb.append("The time is $time. ")

        try {
            val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
            val bat = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            sb.append("Power levels are at $bat percent. ")
        } catch (_: Exception) {
        }

        val online = try {
            networkStatus.isOnline()
        } catch (_: Exception) {
            false
        }
        sb.append(if (online) "Network is online. " else "Network is offline. ")

        // Calendar (next events)
        try {
            val cal = com.jarvis.assistant.util.CalendarHelper(this).formatBrief(2)
            if (!cal.contains("permission is not granted") && !cal.contains("No upcoming")) {
                sb.append("Calendar: ").append(cal).append(" ")
            } else if (cal.contains("No upcoming")) {
                sb.append("No upcoming calendar events. ")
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
                sb.append("Notification access is off. ")
            }
        } catch (_: Exception) {
        }

        if (online) {
            try {
                val loc = locationHelper.getCurrentLocation()
                if (loc != null) {
                    val w = weatherClient.getWeather(loc.lat, loc.lon)
                    if (w != null) {
                        sb.append("Weather in ${loc.cityName}: ${w.tempCelsius} degrees, ${w.condition}. ")
                    }
                }
            } catch (_: Exception) {
            }
            try {
                val headlines = com.jarvis.assistant.util.NewsClient().topHeadlines(3)
                if (headlines.isNotEmpty()) {
                    sb.append("Top headlines: ")
                    sb.append(headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString(" "))
                    sb.append(" ")
                }
            } catch (_: Exception) {
            }
        } else {
            sb.append("Weather and news unavailable offline. ")
        }

        sb.append("All systems are nominal. How may I assist you?")
        return sb.toString()
    }


    private fun executeAssistantCommand(
        command: com.jarvis.assistant.model.AssistantCommand,
        confirmed: Boolean = false
    ): String {
        if (command.action == "pc_connect") {
            return when (command.target?.trim()?.lowercase()) {
                "on", "start", "enable", "connect" -> pcBridge.start()
                "off", "stop", "disable", "disconnect" -> pcBridge.stop()
                else -> "Say connect PC or disconnect PC."
            }
        }
        // CommandExecutor owns the permission preflight so offline, Groq, Gemini,
        // and deferred actions all follow the same permission + retry path.
        return if (confirmed) executor.executeConfirmed(command) else executor.execute(command)
    }

    private fun commandFromJson(json: org.json.JSONObject): com.jarvis.assistant.model.AssistantCommand {
        val extra = linkedMapOf<String, String>()
        json.optJSONObject("extra")?.let { values ->
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                extra[key] = values.optString(key)
            }
        }
        val steps = json.optJSONArray("steps")?.let { array ->
            (0 until array.length()).map { commandFromJson(array.getJSONObject(it)) }
        }
        return com.jarvis.assistant.model.AssistantCommand(
            action = json.optString("action"),
            target = json.optString("target").takeUnless { it.isBlank() || it == "null" },
            message = json.optString("message").takeUnless { it.isBlank() || it == "null" },
            extra = extra,
            steps = steps
        )
    }

    private fun requiredRuntimePermissions(command: com.jarvis.assistant.model.AssistantCommand): List<String> {
        val permissions = linkedSetOf<String>()
        fun collect(cmd: com.jarvis.assistant.model.AssistantCommand) {
            when (com.jarvis.assistant.model.ActionType.fromKey(cmd.action)) {
                com.jarvis.assistant.model.ActionType.CALL -> {
                    if (cmd.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                    permissions += android.Manifest.permission.CALL_PHONE
                }
                com.jarvis.assistant.model.ActionType.SEND_SMS -> {
                    permissions += android.Manifest.permission.SEND_SMS
                    if (cmd.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                }
                com.jarvis.assistant.model.ActionType.WHATSAPP_CALL,
                com.jarvis.assistant.model.ActionType.WHATSAPP_MESSAGE,
                com.jarvis.assistant.model.ActionType.TELEGRAM_MESSAGE -> {
                    if (cmd.target?.filter { it.isDigit() }.orEmpty().length < 8) {
                        permissions += android.Manifest.permission.READ_CONTACTS
                    }
                }
                com.jarvis.assistant.model.ActionType.MULTI_STEP -> cmd.steps.orEmpty().forEach(::collect)
                else -> Unit
            }
        }
        collect(command)
        return permissions.toList()
    }

    /**
     * Voice lock verifies phrase and speaker from the exact same PCM capture.
     * This prevents mixing a spoken challenge from one person with a replayed
     * enrolled-speaker sample from another. It is not a full anti-spoof/liveness proof.
     */
    private suspend fun authenticateVoiceForCommand(): Boolean {
        if (!voiceAuth.isEnabled()) return true
        if (!voiceAuth.isEnrolled()) return false

        val phrase = com.jarvis.assistant.voice.VoiceChallenge.create()
        withContext(Dispatchers.Main) {
            tts.speak("Voice security check. Say these four words: $phrase")
        }
        val promptFinished = withTimeoutOrNull(20_000L) {
            while (tts.isSpeaking()) delay(100L)
            true
        } ?: false
        if (!promptFinished) {
            android.util.Log.w("JarvisService", "Voice challenge prompt did not finish; refusing to capture during playback")
            tts.stop()
            return false
        }

        // One microphone recording feeds both the offline ASR and CAM++ speaker model.
        val sample = withContext(Dispatchers.IO) {
            voiceAuth.captureSample(6500)
        } ?: return false

        val transcript = withContext(Dispatchers.Default) {
            com.jarvis.assistant.voice.VoiceChallengeRecognizer(applicationContext)
                .recognize(sample)
        } ?: return false

        if (!com.jarvis.assistant.voice.VoiceChallenge.matches(phrase, transcript)) return false
        return voiceAuth.verify(sample)
    }

    private fun dailyTaskReply(speech: String): String? {
        val text = speech.trim()
        val lower = text.lowercase()
        val manager = com.jarvis.assistant.util.TaskListManager(this)

        val addMatch = Regex(
            "^(?:add task|task add|add a task|task jodo|kaam add karo)\\s*[:,-]?\\s*(?:(today|tomorrow)\\s+)?(?:(high|normal|low)\\s+)?(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (addMatch != null) {
            val dueLabel = addMatch.groupValues[1].lowercase()
            val priority = addMatch.groupValues[2].lowercase().ifBlank { "normal" }
            val title = addMatch.groupValues[3].trim()
            val dueAt = when (dueLabel) {
                "today" -> java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 23); set(java.util.Calendar.MINUTE, 59)
                    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                "tomorrow" -> java.util.Calendar.getInstance().apply {
                    add(java.util.Calendar.DAY_OF_YEAR, 1); set(java.util.Calendar.HOUR_OF_DAY, 23)
                    set(java.util.Calendar.MINUTE, 59); set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                else -> null
            }
            val task = manager.add(title, dueAt, priority) ?: return "Task ka naam batao, phir main add kar dunga."
            val dueText = when (dueLabel) { "today" -> " due today"; "tomorrow" -> " due tomorrow"; else -> "" }
            val priorityText = if (priority == "normal") "" else ", $priority priority"
            return if (task.title.equals(title, true)) "Task added: ${task.title}$dueText$priorityText." else "Ye task pehle se pending hai: ${task.title}."
        }

        if (lower in setOf("my tasks", "show tasks", "list tasks", "pending tasks", "mere tasks", "mere pending tasks", "tasks dikhao", "kaam dikhao")) {
            val pending = manager.pending()
            if (pending.isEmpty()) return "Abhi koi pending task nahi hai."
            val dateFormat = java.text.SimpleDateFormat("dd MMM", java.util.Locale.getDefault())
            return "Pending tasks: " + pending.take(10).mapIndexed { index, task ->
                val due = task.dueAt?.let { " (due ${dateFormat.format(java.util.Date(it))})" }.orEmpty()
                val priority = if (task.priority == "normal") "" else " [${task.priority} priority]"
                "${index + 1}. ${task.title}$due$priority"
            }.joinToString("; ")
        }

        val rescheduleMatch = Regex(
            "^(?:reschedule task|postpone task|task reschedule|task kal karo)\\s+(.+?)\\s+(?:to|for)\\s+(today|tomorrow)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (rescheduleMatch != null) {
            val reference = rescheduleMatch.groupValues[1].trim()
            val dueLabel = rescheduleMatch.groupValues[2].lowercase()
            val dueAt = java.util.Calendar.getInstance().apply {
                if (dueLabel == "tomorrow") add(java.util.Calendar.DAY_OF_YEAR, 1)
                set(java.util.Calendar.HOUR_OF_DAY, 23)
                set(java.util.Calendar.MINUTE, 59)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            val result = manager.reschedule(reference, dueAt)
            return when {
                result.task != null -> "Rescheduled ${result.task.title} to $dueLabel."
                result.ambiguous -> "Ek se zyada tasks match hue. Number se batao, jaise: reschedule task 1 to tomorrow."
                else -> "Matching pending task nahi mila. My tasks bolo to list dekh sakte ho."
            }
        }

        val completeMatch = Regex(
            "^(?:complete task|task complete|task done|mark task done|kaam complete karo)\\s*[:,-]?\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (completeMatch != null) {
            val reference = completeMatch.groupValues[1].trim()
            val result = manager.complete(reference)
            return when {
                result.task != null -> "Completed: ${result.task.title}."
                result.ambiguous -> "Ek se zyada tasks match hue. Task number se batao, jaise: complete task 1."
                else -> "Matching pending task nahi mila. My tasks bolo to list dekh sakte ho."
            }
        }

        val deleteMatch = Regex(
            "^(?:delete task|remove task|task delete|task hatao|kaam hatao)\\s*[:,-]?\\s*(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (deleteMatch != null) {
            val result = manager.delete(deleteMatch.groupValues[1].trim())
            return when {
                result.task != null -> "Deleted pending task: ${result.task.title}."
                result.ambiguous -> "Ek se zyada tasks match hue. Number se batao, jaise: delete task 1."
                else -> "Matching pending task nahi mila. My tasks bolo to list dekh sakte ho."
            }
        }

        if (lower in setOf("clear completed tasks", "delete completed tasks", "completed tasks saaf karo")) {
            val removed = manager.clearCompleted()
            return "Completed tasks mein se ${removed} remove kiye."
        }
        return null
    }

    private suspend fun processSpeech(speech: String, requireVoiceAuth: Boolean = true): Pair<String, Boolean> {

        // Authenticate before confirmation, cancellation, routing, or any action execution.
        if (requireVoiceAuth && !authenticateVoiceForCommand()) {
            return "Voice verification failed. No command was executed. Please try again." to false
        }

        // Handle explicit confirmation before OfflineBrain or any cloud model can consume it.
        if (RiskConfirmGate.hasPending()) {
            when {
                RiskConfirmGate.isCancelSpeech(speech) -> {
                    RiskConfirmGate.cancel()
                    return "Cancelled. No action was executed." to false
                }
                RiskConfirmGate.isConfirmSpeech(speech) -> {
                    val pending = RiskConfirmGate.takeIfConfirm(speech)
                    if (pending != null) {
                        return try {
                            executeAssistantCommand(pending, confirmed = true) to false
                        } catch (e: Exception) {
                            "The confirmed action failed: ${e.message ?: "unknown error"}" to false
                        }
                    }
                    RiskConfirmGate.cancel()
                    return "The confirmation expired. Please repeat the command." to false
                }
                else -> RiskConfirmGate.cancel() // New request cancels the previous pending action.
            }
        }

        // After a screen-reading question, accept only a visible exact result label from the user.
        if (awaitingScreenChoice) {
            val choice = speech.trim()
            if (choice.equals("cancel", true) || choice.equals("stop", true) ||
                choice.equals("nahi", true) || choice.equals("rehne do", true)
            ) {
                awaitingScreenChoice = false
                return "Theek hai, selection cancel kar diya." to false
            }
            val selectedLabel = Regex("^(?:select|choose|click|play|open|ye|this)\\s+(.+)$", RegexOption.IGNORE_CASE)
                .find(choice)?.groupValues?.get(1)?.trim() ?: choice
            val accessibility = com.jarvis.assistant.accessibility.JarvisAccessibilityService.instance
            if (accessibility?.clickVisibleText(selectedLabel) == true) {
                awaitingScreenChoice = false
                return "Visible result '$selectedLabel' select kar diya. App ka response check kar lo." to false
            }
            val looksLikeSelection = choice.length <= 100 &&
                (choice.matches(Regex("(?i)^(?:first|second|third|fourth|1|2|3|4)(?:\\s+one)?$")) ||
                    Regex("(?i)^(?:select|choose|click|play|open|ye|this)\\s+").containsMatchIn(choice))
            if (looksLikeSelection) {
                return "Ye exact label screen par nahi mila. Jo title ya contact screen par dikh raha hai, wahi bolkar select karo." to false
            }
            awaitingScreenChoice = false
        }

        // Daily Life Manager task commands stay fully on-device; no LLM or network call.
        dailyTaskReply(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        // Explicit memory commands are handled locally and never sent to a model.
        memoryReplyIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        weatherReplyIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        // Checked before the offline brain so a filename like "upi_osint.py" isn't
        // misread as a "check <contact>"-style command.
        fileCommandReplyIfAsked(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        // Personal Learning Partner is opt-in and uses DeepSeek online; its progress stays on this device.
        // It stores topic progress locally; ordinary conversation is left untouched.
        LearningPartner(this, deepSeekClient).handle(speech)?.let {
            offlineBrain.recordInteraction()
            return it to false
        }

        // Explicit multi-action requests are planned by DeepSeek and fully validated before
        // the first device action. Unsupported/sensitive plans fail closed; no partial plan runs.
        val planningProviderPriority = configuredAiProviderPriority()
        val multiActionPlanner = MultiActionPlanner { prompt ->
            aiProviderManager.complete(prompt, planningProviderPriority)
        }
        if (multiActionPlanner.looksLikeMultiActionRequest(speech)) {
            val plan = multiActionPlanner.plan(speech)
            if (!plan.ok) {
                return "I couldn't safely build that action sequence. ${plan.error ?: "Please say the steps more clearly."}" to false
            }
            val cancellation = AtomicBoolean(false)
            val queueCompletion = kotlinx.coroutines.CompletableDeferred<Unit>()
            activeActionQueueCancellation = cancellation
            activeActionQueueCompletion = queueCompletion
            val monitorLock = Any()
            var queueFinished = false
            var interruption: ActionQueueInterruption? = null
            var consecutiveMonitorErrors = 0
            var queueMonitorRearm: Runnable? = null

            // Keep a one-shot recognizer armed while the queue runs. Only explicit
            // stop/cancel or correction cues can interrupt, avoiding random room audio.
            fun armQueueVoiceMonitor() {
                val canListen = synchronized(monitorLock) { !queueFinished && interruption == null && !cancellation.get() }
                if (!canListen || consecutiveMonitorErrors >= 8) return
                try {
                    stt.listenOnce(
                        onResult = { heard ->
                            val parsed = ActionQueueInterruptionParser.parse(heard)
                            val accepted = synchronized(monitorLock) {
                                if (queueFinished || interruption != null || cancellation.get() || parsed == null) false
                                else {
                                    interruption = parsed
                                    cancellation.set(true)
                                    true
                                }
                            }
                            if (accepted) {
                                android.util.Log.i("JarvisService", "Live action-queue voice interruption accepted")
                            } else if (parsed == null) {
                                consecutiveMonitorErrors = 0
                                queueMonitorRearm?.let { mainHandler.postDelayed(it, 250L) }
                            }
                        },
                        onError = {
                            consecutiveMonitorErrors++
                            if (consecutiveMonitorErrors < 8) {
                                queueMonitorRearm?.let { mainHandler.postDelayed(it, 500L) }
                            }
                        }
                    )
                } catch (error: Exception) {
                    consecutiveMonitorErrors++
                    android.util.Log.w("JarvisService", "Queue voice monitor unavailable: ${error.message}")
                    if (consecutiveMonitorErrors < 8) {
                        queueMonitorRearm?.let { mainHandler.postDelayed(it, 700L) }
                    }
                }
            }

            queueMonitorRearm = Runnable { armQueueVoiceMonitor() }
            val report = try {
                armQueueVoiceMonitor()
                withContext(Dispatchers.IO) {
                    MultiStepExecutor(this@AssistantForegroundService) { step ->
                        executeAssistantCommand(step)
                    }.execute(plan.steps, paceMs = 900L, cancellation = cancellation)
                }
            } finally {
                synchronized(monitorLock) { queueFinished = true }
                // Stop the monitor before any corrected command or follow-up session
                // takes microphone ownership.
                try { stt.stopContinuous() } catch (_: Exception) {}
                queueMonitorRearm?.let { mainHandler.removeCallbacks(it) }
                if (activeActionQueueCancellation === cancellation) {
                    activeActionQueueCancellation = null
                }
                queueCompletion.complete(Unit)
                if (activeActionQueueCompletion === queueCompletion) {
                    activeActionQueueCompletion = null
                }
            }
            val queueInterruption = synchronized(monitorLock) { interruption }
            when (queueInterruption) {
                is ActionQueueInterruption.Cancel -> {
                    return "Theek hai. Remaining actions cancel kar diye." to false
                }
                is ActionQueueInterruption.Correct -> {
                    val correctedSpeech = queueInterruption.command
                    listener?.onTranscript(correctedSpeech)
                    android.util.Log.i("JarvisService", "Replanning after live voice correction")
                    return processSpeech(correctedSpeech, requireVoiceAuth)
                }
                null -> Unit
            }
            val screenText = if (report.ok && plan.steps.lastOrNull()?.action == com.jarvis.assistant.model.ActionType.READ_SCREEN.key) {
                report.stepResults.lastOrNull()?.takeIf {
                    it.isNotBlank() && !it.startsWith("No screen") && !it.startsWith("Screen appears") && !it.startsWith("Accessibility is off")
                }
            } else null
            if (screenText != null) awaitingScreenChoice = true
            val userFacingReport = if (screenText != null) {
                val prompt = "Read this visible phone screen and help the user choose. If it is YouTube search results, list the distinct song/video titles you can identify and ask one concise question about which exact result to play. If it is a contact search, list matching names and ask which contact is intended. Do not click or send anything. Screen text:\\n" + screenText.take(5000)
                val answer = aiProviderManager.complete(prompt, planningProviderPriority)
                if (answer.ok && answer.text.isNotBlank()) answer.text
                else "Maine screen par ye results dekhe: ${screenText.take(700)}. Kaunsa result select karna hai?"
            } else report.summary
            offlineBrain.recordInteraction()
            return userFacingReport to (screenText != null && SettingsManager(this).getDeepSeekApiKey().isNotBlank())
        }

        // Complex reasoning goes to the configured AI brain first; direct phone/device
        // commands remain offline-first. If AI is unavailable, continue through OfflineBrain.
        val priorityForReasoning = configuredAiProviderPriority()
        var aiFirstAttemptFailed = false
        if (priorityForReasoning.isNotEmpty() &&
            BrainRouteDecider.decide(speech) == BrainRouteDecider.Route.AI_FIRST
        ) {
            val settings = SettingsManager(this)
            val memoryContext = PersistentMemory(this).buildMemoryContext(settings.getUserName())
            val history = conversationContext.getRecentMessages(8).map { message ->
                (if (message.isUserInput) "user" else "assistant") to message.text
            }
            val prompt = buildString {
                append(speech)
                append("\n\nDevice action protocol: Only when the user's request explicitly asks you to perform a phone/device action, return exactly one JSON object with keys action, target, message. Use a supported Jarvis action key; target and message must be strings or null. Do not use Markdown fences. For questions, explanations, research, and ordinary conversation, answer in natural language instead. Never claim an action has completed.")
                if (memoryContext.isNotBlank()) append("\n\nRelevant memory:\n").append(memoryContext.take(3000))
                val guidance = EmotionalIntelligence.guidanceFor(speech)
                if (guidance.isNotBlank()) append("\n\nConversation guidance:\n").append(guidance)
            }
            val aiReply = aiProviderManager.complete(prompt, priorityForReasoning, history)
            if (aiReply.ok && aiReply.text.isNotBlank()) {
                when (val parsed = com.jarvis.assistant.ai.AiActionResponseParser.parse(aiReply.text)) {
                    is com.jarvis.assistant.ai.AiActionResponseParser.Result.Valid -> {
                        offlineBrain.recordInteraction()
                        val command = parsed.command
                        if (command.action == com.jarvis.assistant.model.ActionType.REPLY.key) {
                            return command.message.orEmpty() to true
                        }
                        val actionResult = try {
                            executeAssistantCommand(command)
                        } catch (error: Exception) {
                            android.util.Log.e("JarvisService", "AI-proposed action failed", error)
                            "Action failed: ${error.message ?: "unknown error"}. It was not confirmed as complete."
                        }
                        return actionResult to false
                    }
                    is com.jarvis.assistant.ai.AiActionResponseParser.Result.Invalid -> {
                        android.util.Log.w("JarvisService", "Rejected AI action response: ${parsed.reason}")
                        return "AI ne action ko valid format mein nahi diya, isliye koi action execute nahi hua. Dobara clearly bolo." to false
                    }
                    com.jarvis.assistant.ai.AiActionResponseParser.Result.NotStructured -> {
                        offlineBrain.recordInteraction()
                        return aiReply.text to true
                    }
                }
            }
            aiFirstAttemptFailed = true
            android.util.Log.i("JarvisService", "AI-first route unavailable; falling back to OfflineBrain")
        }

        val offlineReply = try {
            offlineBrain.handle(speech)
        } catch (e: SecurityException) {
            "I don't have permission to do that. Please grant it in the app's settings."
        } catch (e: Exception) {
            "Something went wrong running that command."
        }

        val result = if (offlineReply == "REQUEST_BRIEFING") {
            try {
                val b = com.jarvis.assistant.util.BriefingHelper(this).build(includeWeather = networkStatus.isOnline())
                b.text to true
            } catch (_: Exception) {
                buildMorningBriefing() to true
            }
        } else if (offlineReply != null) {
            offlineReply to false
        } else if (aiFirstAttemptFailed) {
            // The reasoning route already exhausted every configured provider. Do not
            // repeat the same network calls after OfflineBrain reports it cannot answer.
            android.util.Log.w("JarvisService", "AI providers already exhausted on AI-first route")
            "Offline Brain is request ko handle nahi kar paya, aur configured AI providers unavailable hain. Internet/provider settings check karo." to false
        } else {
            val settings = SettingsManager(this)
            val memory = PersistentMemory(this)
            val history = conversationContext.getRecentMessages(8).map { message ->
                (if (message.isUserInput) "user" else "assistant") to message.text
            }
            val providerPriority = configuredAiProviderPriority()
            val memoryContext = memory.buildMemoryContext(settings.getUserName())
            val prompt = buildString {
                append(speech)
                if (memoryContext.isNotBlank()) append("\\n\\nRelevant memory:\\n").append(memoryContext.take(3000))
                val guidance = EmotionalIntelligence.guidanceFor(speech)
                if (guidance.isNotBlank()) append("\\n\\nConversation guidance:\\n").append(guidance)
            }
            val aiReply = aiProviderManager.complete(prompt, providerPriority, history)
            if (aiReply.ok) aiReply.text to true
            else {
                android.util.Log.w("JarvisService", "All configured AI providers unavailable: ${aiReply.error}")
                "Online AI abhi available nahi hai. Settings mein provider key aur internet check karo." to false
            }
        }

        offlineBrain.recordInteraction()
        return result
    }

    /** Only providers with a saved key are attempted; preserves the configured fallback order. */
    private fun configuredAiProviderPriority(): List<String> {
        val settings = SettingsManager(this)
        return buildList {
            if (settings.getDeepSeekApiKey().isNotBlank()) add("deepseek")
            if (settings.getGroqApiKey().isNotBlank()) add("groq")
            if (settings.getGeminiApiKey().isNotBlank()) add("gemini")
            if (settings.getCustomAiApiKey().isNotBlank()) add("custom")
        }
    }

    /**
     * If the user mentioned a filename (e.g. "upi_osint.py padho" or "fix errors in main.py"),
     * finds it on shared storage, reads it, and hands it to DeepSeek along with the
     * user's original phrasing. Returns null if no filename was mentioned so the normal
     * pipeline continues untouched.
     */
    private suspend fun fileCommandReplyIfAsked(speech: String): String? {
        val fileName = FileFinder.extractFileName(speech) ?: return null

        if (!FileFinder.hasStorageAccess()) {
            return "I need storage access to read files, sir. Please grant \"All files access\" " +
                "for Jarvis in Settings, then try again."
        }
        val file = withContext(Dispatchers.IO) { FileFinder.findFile(fileName) }
            ?: return "I couldn't find a file named \"$fileName\" on this device, sir."

        val content = withContext(Dispatchers.IO) { FileFinder.readTextCapped(file) }
            ?: return "I found \"$fileName\" but couldn't read it, sir — it may not be a text file."

        val combined = buildString {
            append("The user said: \"").append(speech).append("\"\n\n")
            append("Attached file \"").append(fileName).append("\" (path: ").append(file.absolutePath).append("):\n\n")
            append("```\n").append(content).append("\n```\n\n")
            append("Respond to their request about this file.")
        }

        val settings = SettingsManager(this)
        val result = try {
            deepSeekClient.chat(
                userMessage = combined,
                history = conversationContext.getRecentMessages(8).map { message ->
                    (if (message.isUserInput) "user" else "assistant") to message.text
                },
                memoryContext = PersistentMemory(this).buildMemoryContext(settings.getUserName())
            )
        } catch (error: Exception) {
            android.util.Log.e("JarvisService", "Local file analysis failed", error)
            null
        }

        return if (result != null && result.ok && result.text.isNotBlank()) {
            result.text
        } else {
            "I found the file, but DeepSeek could not process it. ${result?.error ?: "Add a DeepSeek API key in Jarvis Settings and check internet access."}"
        }
    }

    /** Phase 5 — "Live weather aur location". Returns null if the speech isn't a weather question. */
    /**
     * Explicit, user-directed memory controls. No automatic personal-data harvesting.
     * Memory is stored only in the app's private on-device preferences.
     */
    private fun memoryReplyIfAsked(speech: String): String? {
        val text = speech.trim()
        val lower = text.lowercase()

        val forgetAll = listOf(
            "forget everything you remember about me",
            "forget all my memories",
            "clear my memory",
            "delete my memories",
            "sab kuch bhool jao",
            "meri saari memory delete karo",
            "meri sab baatein bhool jao"
        ).any { lower.contains(it) }
        if (forgetAll) {
            PersistentMemory(this).clear()
            return "The personal memories stored by Jarvis on this device have been cleared."
        }

        val recall = listOf(
            "what do you remember about me",
            "what do you know about me",
            "meri kya kya baatein yaad hain",
            "tumhe mere baare mein kya yaad hai",
            "maine kya yaad rakhne ko kaha tha"
        ).any { lower.contains(it) }
        if (recall) {
            val facts = PersistentMemory(this).getFacts(20)
            return if (facts.isEmpty()) {
                "Abhi maine tumhare baare mein koi personal fact save nahi kiya hai."
            } else {
                "Mujhe ye baatein yaad hain:\\n" + facts.joinToString("\\n") { "• $it" }
            }
        }

        val prefixes = listOf(
            "remember that ", "remember this ", "remember ",
            "yaad rakhna ", "yaad rakh ", "isko yaad rakhna "
        )
        val prefix = prefixes.firstOrNull { lower.startsWith(it) } ?: return null
        val fact = text.substring(prefix.length).trim().trimEnd('.', '!')
        if (fact.isBlank()) return "Kya yaad rakhna hai? Baat batao."
        PersistentMemory(this).rememberFact(fact)
        return "Theek hai, maine ye baat sirf is device par save kar li: $fact"
    }

    private suspend fun weatherReplyIfAsked(speech: String): String? {
        val lower = speech.lowercase()
        val isWeatherQuestion = listOf("weather", "temperature", "mausam", "kitni garmi", "kitni thand")
            .any { lower.contains(it) }
        if (!isWeatherQuestion) return null

        if (!networkStatus.isOnline()) return "I need an internet connection to check the weather."

        val location = locationHelper.getCurrentLocation()
            ?: return "I couldn't get your current location. Make sure location permission is granted."
        val weather = weatherClient.getWeather(location.lat, location.lon)
            ?: return "I couldn't reach the weather service just now."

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
        // Prevent late IO/start callbacks or command coroutines from reviving work
        // after Android has destroyed this foreground service.
        scope.cancel()
        try { callAnnouncer?.stop() } catch (_: Exception) {}
        mainHandler.removeCallbacksAndMessages(null)
        proactive?.stop()
        proactive = null
        wakeStartGeneration++
        wakeStartInProgress = false
        try { voicuteWake?.release() } catch (_: Exception) {}
        releaseWakeCpuLock()
        stt.stopContinuous()
        stt.destroy()
        tts.shutdown()
        if (pcBridge.isRunning) pcBridge.stop()
        super.onDestroy()
    }
}
