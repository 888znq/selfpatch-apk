package com.selfpatch.app.fastvoice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Internet-ONLY Zero-Shot Onboarding & Learning Path.
 * Never invoked during offline fast-path matches. Holds unknown utterance PCM + embedding,
 * streams Accessibility node tree + on-demand screenshot to Gemini, executes/records steps,
 * and hot-injects confirmed commands directly into the live RAM Hot Cache + local storage.
 */
object GeminiLearnerService {

    private const val TAG = "GeminiLearner"
    private val MODELS = listOf(
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite"
    )
    private const val COOLDOWN_MS = 150L
    private const val MAX_AUTO_REST_TURNS = 5
    private const val AUTO_COMMIT_DELAY_MS = 4000L
    private const val ROLLBACK_WINDOW_MS = 12_000L

    data class LearningSession(
        var triggerName: String,
        val bufferedVectors: MutableList<FloatArray>,
        val recordedSteps: MutableList<MacroStep>,
        var candidateDirect: ActionSpec.DirectSystemAction?,
        var geminiPrompt: String,
        val rawPcm: ShortArray,
        val aliases: MutableList<String> = mutableListOf(),
        var liveBadge: String = "GEMINI 4 LIVE",
        var lastUserText: String = "",
        var restFallbackMode: Boolean = false,
        var announcedLocally: Boolean = false,
        var longSession: Boolean = false,
        var hasUnclaimedPreSteps: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    private val longSessionStarting = AtomicBoolean(false)
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(22, TimeUnit.SECONDS)
        .build()

    @Volatile private var workingModel: String? = null
    @Volatile private var lastTriggerAtMs = 0L
    @Volatile var activeSession: LearningSession? = null
        private set
    @Volatile var lastStatus: String = "ready (local O(1) + IR Hot Cache)"
        private set
    @Volatile var isSpeaking: Boolean = false
        private set
    @Volatile var onSessionUpdated: ((LearningSession?, String) -> Unit)? = null

    @Volatile var suppressAutoCommit: Boolean = false
    @Volatile private var lastAutoCommittedIds: List<String> = emptyList()
    @Volatile private var lastAutoCommittedTrigger: String = ""
    @Volatile private var lastAutoCommittedAtMs: Long = 0L
    private val autoCommitRunnable = Runnable { autoCommitActiveSession() }

    @Volatile private var appCtxRef: Context? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var disambigPlayer: android.media.MediaPlayer? = null
    private var disambigUnlockRunnable: Runnable? = null
    private val speakUnlockRunnable = Runnable {
        isSpeaking = false
        if (!GeminiLiveVoiceSession.isActive) {
            FastVoiceService.resumeFromLiveSession()
        }
    }

    fun bindContext(ctx: Context) {
        appCtxRef = ctx.applicationContext
    }

    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        appCtxRef = appCtx
        if (tts != null) return
        mainHandler.post {
            if (tts != null) return@post
            runCatching {
                tts = TextToSpeech(appCtx) { status ->
                    ttsReady = (status == TextToSpeech.SUCCESS)
                    if (ttsReady) {
                        runCatching {
                            val hiIn = Locale("hi", "IN")
                            val res = tts?.isLanguageAvailable(hiIn) ?: TextToSpeech.LANG_NOT_SUPPORTED
                            tts?.language = if (res >= TextToSpeech.LANG_AVAILABLE) hiIn else Locale.getDefault()
                            tts?.setSpeechRate(1.12f)
                            tts?.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    isSpeaking = true
                                }
                                override fun onDone(utteranceId: String?) {
                                    mainHandler.postDelayed({ isSpeaking = false }, 220L)
                                }
                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    isSpeaking = false
                                }
                            })
                        }
                        Log.i(TAG, "Main-speaker TTS pre-warmed (USAGE_MEDIA)")
                    }
                }
            }.onFailure { Log.w(TAG, "TTS init skipped: ${it.message}") }
        }
    }

    private fun routeToMainSpeaker() {
        val am = appCtxRef?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) am.setCommunicationDevice(speaker)
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        }
    }

    fun isSessionActive(): Boolean = activeSession != null

    fun isContinuousModeActive(): Boolean = activeSession?.longSession == true

    fun isRestLongSessionActive(): Boolean =
        activeSession?.let { it.longSession && it.restFallbackMode && !GeminiLiveVoiceSession.isActive } == true

    fun isOnline(ctx: Context): Boolean {
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    private fun speak(text: String, allowDuringLiveInit: Boolean = false): Boolean {
        val mute = true // never speak
        if (mute) return false
        if (!allowDuringLiveInit && GeminiLiveVoiceSession.isActive) return false
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (!ttsReady || tts == null) return false
        isSpeaking = true
        FastVoiceService.pauseForLiveSession()
        mainHandler.post {
            routeToMainSpeaker()
            mainHandler.removeCallbacks(speakUnlockRunnable)
            mainHandler.postDelayed(speakUnlockRunnable, 6500L)
            runCatching {
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                    }
                    override fun onDone(utteranceId: String?) {
                        mainHandler.removeCallbacks(speakUnlockRunnable)
                        mainHandler.postDelayed({
                            isSpeaking = false
                            if (!GeminiLiveVoiceSession.isActive) FastVoiceService.resumeFromLiveSession()
                        }, 240L)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.removeCallbacks(speakUnlockRunnable)
                        isSpeaking = false
                        if (!GeminiLiveVoiceSession.isActive) FastVoiceService.resumeFromLiveSession()
                    }
                })
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC.toString())
                }
                tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "vani_${System.currentTimeMillis()}")
            }.onFailure {
                mainHandler.removeCallbacks(speakUnlockRunnable)
                isSpeaking = false
                if (!GeminiLiveVoiceSession.isActive) FastVoiceService.resumeFromLiveSession()
            }
        }
        return true
    }

    /**
     * Dedicated minimal voice prompt ONLY for workflow disambiguation questions.
     * Synthesizes to a WAV file and plays inside our own process via MediaPlayer so it is
     * unaffected by Shizuku muting `com.google.android.tts` PLAY_AUDIO for recognizer beeps.
     */
    fun speakDisambiguation(question: String, onFinished: (() -> Unit)? = null): Boolean {
        val clean = question.trim()
        if (clean.isEmpty()) {
            onFinished?.invoke()
            return false
        }
        val ctx = appCtxRef
        ctx?.let { init(it) }
        if (!ttsReady || tts == null || ctx == null) {
            Log.w(TAG, "DISAMBIG-TTS unavailable -> overlay-only prompt: '$clean'")
            onFinished?.invoke()
            return false
        }
        isSpeaking = true
        FastVoiceService.pauseForLiveSession()
        mainHandler.post {
            routeToMainSpeaker()
            runCatching {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
            val finished = AtomicBoolean(false)
            fun releaseMic() {
                if (!finished.compareAndSet(false, true)) return
                disambigUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
                disambigUnlockRunnable = null
                mainHandler.removeCallbacks(speakUnlockRunnable)
                runCatching {
                    disambigPlayer?.stop()
                    disambigPlayer?.release()
                }
                disambigPlayer = null
                isSpeaking = false
                if (!GeminiLiveVoiceSession.ownsAudioMic()) {
                    FastVoiceService.resumeFromLiveSession()
                }
                onFinished?.invoke()
            }
            disambigUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
            val watchdog = Runnable { releaseMic() }
            disambigUnlockRunnable = watchdog
            mainHandler.postDelayed(watchdog, 7500L)

            val wavFile = java.io.File(ctx.cacheDir, "disambig_prompt.wav")
            val uid = "disambig_${System.currentTimeMillis()}"
            runCatching {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                    }
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != uid) return
                        mainHandler.post {
                            if (finished.get() || !wavFile.exists() || wavFile.length() <= 44L) {
                                releaseMic()
                                return@post
                            }
                            runCatching {
                                runCatching {
                                    disambigPlayer?.stop()
                                    disambigPlayer?.release()
                                }
                                val mp = android.media.MediaPlayer().apply {
                                    setAudioAttributes(
                                        AudioAttributes.Builder()
                                            .setUsage(AudioAttributes.USAGE_MEDIA)
                                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                            .build()
                                    )
                                    setDataSource(wavFile.absolutePath)
                                    setOnCompletionListener {
                                        mainHandler.postDelayed({ releaseMic() }, 180L)
                                    }
                                    setOnErrorListener { _, _, _ ->
                                        mainHandler.post { releaseMic() }
                                        true
                                    }
                                    prepare()
                                    start()
                                }
                                disambigPlayer = mp
                                Log.i(TAG, "DISAMBIG-TTS playing WAV (${wavFile.length()}B) -> '$clean'")
                            }.onFailure { err ->
                                Log.w(TAG, "DISAMBIG-TTS MediaPlayer failed: ${err.message}")
                                releaseMic()
                            }
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { releaseMic() }
                    }
                })
                val res = tts?.synthesizeToFile(clean, Bundle(), wavFile, uid) ?: TextToSpeech.ERROR
                if (res != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "DISAMBIG-TTS synthesizeToFile err=$res -> fallback speak")
                    val params = Bundle().apply {
                        putString(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC.toString())
                    }
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "disambig_fb_$uid")
                    mainHandler.postDelayed({ releaseMic() }, 2800L)
                }
            }.onFailure {
                Log.w(TAG, "DISAMBIG-TTS failed: ${it.message}")
                releaseMic()
            }
        }
        return true
    }

    private fun stopTts() {
        mainHandler.removeCallbacks(speakUnlockRunnable)
        disambigUnlockRunnable?.let { mainHandler.removeCallbacks(it) }
        disambigUnlockRunnable = null
        isSpeaking = false
        mainHandler.post {
            runCatching { tts?.stop() }
            runCatching {
                disambigPlayer?.stop()
                disambigPlayer?.release()
            }
            disambigPlayer = null
        }
    }

    private fun notifyAllListeners(isBusy: Boolean = false) {
        val s = activeSession
        val st = lastStatus
        TeachOverlayController.updateStatus(
            heard = FastVoiceService.lastHeard,
            status = st,
            isTeach = s != null,
            isBusy = isBusy
        )
        mainHandler.post { runCatching { onSessionUpdated?.invoke(s, st) } }
    }

    fun startTeachSessionFromUnmatched(
        ctx: Context,
        spokenPhrase: String,
        preRecordedSteps: List<MacroStep> = emptyList(),
        unmatchedTail: String = ""
    ) {
        val appCtx = ctx.applicationContext
        val cfg = CommandRegistry.snapshot().config
        if (!cfg.learnerEnabled) return
        if (activeSession != null || GeminiLiveVoiceSession.isActive) return
        val clean = if (WorkflowDisambiguator.containsDevanagari(spokenPhrase) ||
            WorkflowDisambiguator.hasPreservedPunctuation(spokenPhrase)
        ) {
            WorkflowDisambiguator.normalizePreserveIndic(spokenPhrase)
        } else {
            TwoStepVoiceMatcher.normalizeSpoken(spokenPhrase).ifBlank {
                WorkflowDisambiguator.normalizePreserveIndic(spokenPhrase)
            }
        }
        if (clean.length < 3) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < COOLDOWN_MS) return
        lastTriggerAtMs = now

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank()) {
            lastStatus = "missing GEMINI_API_KEY"
            notifyAllListeners()
            return
        }
        if (!isOnline(appCtx)) {
            lastStatus = "offline: '$clean' is not in task list"
            notifyAllListeners()
            speak("$clean is not in your task list, and you are offline.")
            return
        }

        bindContext(appCtx)
        TeachOverlayController.attach(appCtx)
        TeachOverlayController.setAutoDomVisible(false)

        val hudPrompt = "Trying \"$clean\" autonomously using 100% Hot-Cache DOM..."
        val session = LearningSession(
            triggerName = clean,
            bufferedVectors = mutableListOf(),
            recordedSteps = preRecordedSteps.toMutableList(),
            candidateDirect = null,
            geminiPrompt = hudPrompt,
            rawPcm = ShortArray(0),
            liveBadge = "⚡ SILENT PERFORM",
            announcedLocally = false,
            hasUnclaimedPreSteps = preRecordedSteps.isNotEmpty()
        )
        activeSession = session
        lastStatus = "Hot-cache reflex '$clean'..."
        Log.i(TAG, "AUTO-TRY START '$clean' (preSteps=${preRecordedSteps.size}, standby=${GeminiLiveVoiceSession.inStandby})")
        TeachOverlayController.flashGeminiPerforming(clean, if (GeminiLiveVoiceSession.inStandby) "Hot-cache reflex" else "Connecting")
        notifyAllListeners(isBusy = true)

        // Dispatch immediately on hot-standby WS with 0ms RAM DOM (no blocking pre-scrape, no mic handoff)
        GeminiLiveVoiceSession.start(appCtx, key, clean, unmatchedTail, alreadyAnnouncedLocally = false)
    }

    /** Every command is a fresh task: preempt whatever is running, reuse the hot socket. */
    fun runTask(ctx: Context, phrase: String) {
        val clean = if (WorkflowDisambiguator.containsDevanagari(phrase) ||
            WorkflowDisambiguator.hasPreservedPunctuation(phrase)
        ) {
            WorkflowDisambiguator.normalizePreserveIndic(phrase)
        } else {
            TwoStepVoiceMatcher.normalizeSpoken(phrase).ifBlank {
                WorkflowDisambiguator.normalizePreserveIndic(phrase)
            }
        }
        if (activeSession != null || GeminiLiveVoiceSession.isActive) cancelSession()
        if (clean == "stop" || clean == "cancel") return
        lastTriggerAtMs = 0L
        startTeachSessionFromUnmatched(ctx, clean)
    }

    fun canRollbackRecentAutoCommit(): Boolean {
        val ids = lastAutoCommittedIds
        if (ids.isEmpty()) return false
        return (System.currentTimeMillis() - lastAutoCommittedAtMs) <= ROLLBACK_WINDOW_MS
    }

    private fun scheduleAutoCommit() {
        // No-save mode: never auto-commit, never cut a running chain
        mainHandler.removeCallbacks(autoCommitRunnable)
    }

    fun startForcedBenchmarkTask(ctx: Context, taskPhrase: String): Boolean {
        val appCtx = ctx.applicationContext
        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(appCtx)) {
            Log.w(TAG, "BENCH skipped: offline or missing API key")
            return false
        }
        cancelAutoCommit()
        val clean = TwoStepVoiceMatcher.normalizeSpoken(taskPhrase).ifBlank { taskPhrase.trim() }
        val session = LearningSession(
            triggerName = clean,
            bufferedVectors = mutableListOf(),
            recordedSteps = mutableListOf(),
            candidateDirect = null,
            geminiPrompt = "BENCH: $clean",
            rawPcm = ShortArray(0),
            liveBadge = "⚡ BENCH"
        )
        activeSession = session
        lastStatus = "BENCH '$clean'"
        notifyAllListeners(isBusy = true)
        GeminiLiveVoiceSession.start(appCtx, key, clean, clean, alreadyAnnouncedLocally = false)
        return true
    }

    private fun cancelAutoCommit() {
        mainHandler.removeCallbacks(autoCommitRunnable)
    }

    /**
     * Silent 4-second auto-commit: saves exact command + auto-generalized `$1` template
     * directly into RAM Hot Cache with zero "done save" voice friction, then returns WS to 0ms hot-standby.
     */
    private fun autoCommitActiveSession() {
        val s = activeSession ?: return
        if (s.recordedSteps.isEmpty() && s.candidateDirect == null) return
        val saved = confirmAndHotInject(
            overrideTriggerName = s.triggerName,
            stopLive = true,
            speakFeedback = false,
            keepLongSessionOpen = false,
            trackForRollback = true
        )
        if (saved != null) {
            Log.i(TAG, "4s SILENT AUTO-COMMIT -> '${saved.triggerName}' ready in Fastest Mode")
        }
    }

    /**
     * Negative-only rollback ("wrong" / "galat" / "undo"):
     * - If active session has steps: wipes them and keeps session open for clean step-by-step guidance.
     * - If task was auto-committed within the last 12s: deletes those exact+template records from Hot Cache,
     *   re-opens a clean teaching session for that phrase, and waits for guided taps.
     */
    fun rollbackLastOrCurrent(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        cancelAutoCommit()

        val cur = activeSession
        if (cur != null) {
            cur.recordedSteps.clear()
            cur.candidateDirect = null
            cur.hasUnclaimedPreSteps = false
            cur.liveBadge = "↶ ROLLED BACK · GUIDE"
            cur.geminiPrompt = "Rolled back '${cur.triggerName}'. Speak next tap."
            lastStatus = "Rolled back '${cur.triggerName}' -> waiting for guided tap"
            Log.i(TAG, lastStatus)
            TeachOverlayController.flashRollback(cur.triggerName, "Cleared steps · guide next")
            notifyAllListeners(isBusy = false)
            return true
        }

        if (!canRollbackRecentAutoCommit()) return false

        val idsToDelete = lastAutoCommittedIds
        val triggerToRetry = lastAutoCommittedTrigger
        lastAutoCommittedIds = emptyList()
        lastAutoCommittedTrigger = ""
        lastAutoCommittedAtMs = 0L

        for (id in idsToDelete) {
            CommandRegistry.deleteCommand(id)
        }
        FastVoiceService.refreshCommands()

        val session = LearningSession(
            triggerName = triggerToRetry,
            bufferedVectors = mutableListOf(),
            recordedSteps = mutableListOf(),
            candidateDirect = null,
            geminiPrompt = "Undid auto-save for '$triggerToRetry'. Speak step-by-step taps.",
            rawPcm = ShortArray(0),
            liveBadge = "↶ UNDONE · GUIDE STEPS"
        )
        activeSession = session
        lastStatus = "Undid auto-save '$triggerToRetry' (${idsToDelete.size} record(s)) -> guide taps"
        Log.i(TAG, lastStatus)
        TeachOverlayController.flashRollback(triggerToRetry, "Undid save · guide steps")
        notifyAllListeners(isBusy = false)

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isNotBlank() && isOnline(appCtx)) {
            GeminiLiveVoiceSession.preWarmStandby(appCtx, key)
        }
        return true
    }

    fun preWarmHotStandby(ctx: Context) {
        val appCtx = ctx.applicationContext
        bindContext(appCtx)
        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(appCtx)) return
        GeminiLiveVoiceSession.preWarmStandby(appCtx, key)
    }

    fun startContinuousGeminiMode(ctx: Context) {
        val appCtx = ctx.applicationContext
        init(appCtx)
        TeachOverlayController.attach(appCtx)
        TeachOverlayController.setAutoDomVisible(false)

        if (activeSession?.longSession == true &&
            (longSessionStarting.get() || GeminiLiveVoiceSession.isActive || activeSession?.restFallbackMode == true)
        ) {
            notifyAllListeners(isBusy = false)
            return
        }
        if (!longSessionStarting.compareAndSet(false, true)) return

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank()) {
            longSessionStarting.set(false)
            lastStatus = "Missing GEMINI_API_KEY"
            notifyAllListeners()
            return
        }

        val session = LearningSession(
            triggerName = "",
            bufferedVectors = mutableListOf(),
            recordedSteps = mutableListOf(),
            candidateDirect = null,
            geminiPrompt = "Connecting Gemini 4 Live long talking session...",
            rawPcm = ShortArray(0),
            liveBadge = "✦ GEMINI LIVE",
            longSession = true
        )
        activeSession = session
        lastStatus = "Gemini 4 Live default talking mode active"
        Log.i(TAG, "LONG SESSION START -> Gemini 4 Live default mode")
        notifyAllListeners(isBusy = true)

        if (!isOnline(appCtx)) {
            longSessionStarting.set(false)
            session.restFallbackMode = true
            session.liveBadge = "✦ GEMINI OFFLINE"
            session.geminiPrompt = "Offline — switch to ⚡ FASTEST mode for 100% offline speed."
            lastStatus = session.geminiPrompt
            notifyAllListeners(isBusy = false)
            return
        }

        scope.launch {
            try {
                FastAccessibilityActuator.scrapeFullDom(maxElements = 240, publishToOverlay = true)
                if (activeSession === session) {
                    GeminiLiveVoiceSession.startLongSession(appCtx, key)
                }
            } finally {
                longSessionStarting.set(false)
            }
        }
    }

    fun stopContinuousGeminiMode() {
        longSessionStarting.set(false)
        activeSession = null
        stopTts()
        TeachOverlayController.setAutoDomVisible(false)
        if (GeminiLiveVoiceSession.isActive) {
            GeminiLiveVoiceSession.stop(resumeLocal = false)
        }
        lastStatus = "Switched to ⚡ FASTEST bare-metal mode"
        notifyAllListeners(isBusy = false)
    }

    fun beginTaskInLongSession(taskPhrase: String) {
        val clean = TwoStepVoiceMatcher.normalizeSpoken(taskPhrase)
        val s = activeSession ?: return
        if (clean.isNotEmpty()) s.triggerName = clean
        // Preserve pre-recorded OpenApp step when Gemini names the initial utterance task
        if (s.hasUnclaimedPreSteps) {
            s.hasUnclaimedPreSteps = false
        } else {
            s.recordedSteps.clear()
            s.aliases.clear()
            s.candidateDirect = null
        }
        s.liveBadge = "⚡ SILENT PERFORM"
        s.geminiPrompt = "Doing \"${s.triggerName}\" fast..."
        lastStatus = "Gemini performing '${s.triggerName}' (steps=${s.recordedSteps.size})"
        notifyAllListeners(isBusy = true)
    }

    fun clearCurrentTaskInLongSession() {
        val s = activeSession ?: return
        s.triggerName = ""
        s.recordedSteps.clear()
        s.aliases.clear()
        s.candidateDirect = null
        s.liveBadge = if (GeminiLiveVoiceSession.isActive) "LIVE · READY" else "✦ GEMINI READY"
        s.geminiPrompt = "तैयार हूँ — अगला कमांड बोलिए।"
        lastStatus = "Cleared current task — Gemini still listening"
        notifyAllListeners(isBusy = false)
    }

    fun resetCurrentStepsInSession() {
        val s = activeSession ?: return
        s.recordedSteps.clear()
        s.candidateDirect = null
        s.liveBadge = "✦ गाइड कीजिए"
        s.geminiPrompt = "गलत स्टेप्स हटा दिए — प्लीज गाइड कीजिए कैसे करना है।"
        lastStatus = "Reset steps for '${s.triggerName}' -> waiting for user guide"
        Log.i(TAG, lastStatus)
        notifyAllListeners(isBusy = false)
    }

    fun onAutoAttemptResult(succeeded: Boolean, reason: String, fromLive: Boolean = false): Boolean {
        val s = activeSession ?: return false
        if (succeeded) {
            s.liveBadge = "✓ READY · SAY DONE SAVE"
            s.geminiPrompt = reason.ifBlank { "Done (${s.recordedSteps.size} steps) — say 'done save' to lock into Fastest Mode." }
            lastStatus = "Silent run done '${s.triggerName}' (${s.recordedSteps.size} steps) — waiting for 'done save'"
        } else {
            s.liveBadge = "✦ READY · GUIDE STEPS"
            s.geminiPrompt = reason.ifBlank { "Ready for retry or step-by-step voice taps." }
            lastStatus = "Silent run incomplete '${s.triggerName}' — loop open for retry/guide"
        }
        Log.i(TAG, lastStatus)
        notifyAllListeners(isBusy = false)
        return false
    }

    fun startManualTeachSession(ctx: Context, taskPhrase: String) {
        val clean = TwoStepVoiceMatcher.normalizeSpoken(taskPhrase)
        if (clean.isEmpty()) return
        cancelSession(speakFeedback = false)
        lastTriggerAtMs = 0L
        startTeachSessionFromUnmatched(ctx, clean)
    }

    fun onLiveStateChanged(badge: String, isBusy: Boolean) {
        val s = activeSession ?: return
        s.liveBadge = badge
        lastStatus = "$badge · ${s.triggerName}"
        notifyAllListeners(isBusy = isBusy)
    }

    fun onLiveTranscript(isUser: Boolean, chunk: String) {
        val s = activeSession ?: return
        if (isUser) {
            s.lastUserText = (s.lastUserText + " " + chunk).trim().takeLast(90)
        } else {
            s.geminiPrompt = chunk.take(140)
        }
        notifyAllListeners(isBusy = false)
    }

    fun recordLiveStep(step: MacroStep) {
        val s = activeSession ?: return
        s.hasUnclaimedPreSteps = false
        if (step is MacroStep.OpenApp) {
            val newKey = step.packageName.ifBlank { step.appLabel }.trim().lowercase()
            val last = s.recordedSteps.lastOrNull()
            if (last is MacroStep.OpenApp) {
                val lastKey = last.packageName.ifBlank { last.appLabel }.trim().lowercase()
                if (newKey.isNotEmpty() && newKey == lastKey) {
                    return
                }
            }
            // Smart step-1 anchor:
            // - Retrying the same app resets cleanly to this OpenApp as step 1 (discards failed attempt taps).
            // - Starting an OpenApp after stray pre-open taps anchors OpenApp as step 1.
            val prevSameIdx = s.recordedSteps.indexOfLast {
                it is MacroStep.OpenApp &&
                    it.packageName.ifBlank { it.appLabel }.trim().equals(newKey, ignoreCase = true)
            }
            if (prevSameIdx >= 0) {
                while (s.recordedSteps.size > prevSameIdx) {
                    s.recordedSteps.removeAt(s.recordedSteps.lastIndex)
                }
            } else if (s.recordedSteps.isNotEmpty() && s.recordedSteps.none { it is MacroStep.OpenApp }) {
                // Drop only stray UI taps before the app opens; keep K:/system steps (torch, volume, wifi...)
                s.recordedSteps.removeAll {
                    it is MacroStep.ClickByTextOrId || it is MacroStep.ClickCoordinates ||
                        it is MacroStep.InputText || it is MacroStep.Scroll
                }
            }
        }
        s.recordedSteps.add(step)
        lastStatus = "Did ${step.summary()} (${s.recordedSteps.size} steps)"
        scheduleAutoCommit()
        notifyAllListeners(isBusy = false)
    }

    fun onLiveSessionFailed(ctx: Context, reason: String) {
        val s = activeSession ?: return
        s.restFallbackMode = true
        if (s.longSession && s.triggerName.isBlank()) {
            s.liveBadge = "✦ GEMINI TALK (REST)"
            s.geminiPrompt = "Gemini ready. Speak any command — I'll do it fast, or ask your help to save to Fastest Mode."
            lastStatus = "Gemini long session ready (REST voice fallback: $reason)"
            Log.i(TAG, lastStatus)
            notifyAllListeners(isBusy = false)
            speak("Gemini ready. Tell me what task to perform.")
            return
        }

        s.liveBadge = "⚡ PERFORMING (DOM)"
        s.geminiPrompt = "Doing \"${s.triggerName}\" fast using 100% DOM..."
        lastStatus = "Performing '${s.triggerName}' via REST DOM engine ($reason)"
        Log.i(TAG, lastStatus)
        notifyAllListeners(isBusy = true)

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(ctx)) {
            onAutoAttemptResult(false, "Offline or missing API key.")
            speak("I couldn't run ${s.triggerName}. Guide me step by step to save it.")
            return
        }

        scope.launch {
            runAutonomousRestAttempt(ctx.applicationContext, key, s)
        }
    }

    fun onContinuousRestUtterance(ctx: Context, spokenText: String) {
        val raw = spokenText.trim()
        if (com.selfpatch.app.automation.AutomationSessionManager.isAwaitingUserException() &&
            com.selfpatch.app.automation.ExceptionRuleEngine.submitUserResponse(raw)
        ) {
            return
        }
        val s = activeSession ?: return
        val low = TwoStepVoiceMatcher.normalizeSpoken(raw)
        if (low.isEmpty()) return
        s.lastUserText = raw.take(90)

        // If no current task is active yet, treat spoken utterance as a brand-new task and try fast immediately (Rule 1)
        if (s.triggerName.isBlank()) {
            if (isCancelPhrase(low)) {
                clearCurrentTaskInLongSession()
                return
            }
            beginTaskInLongSession(low)
            val key = CommandRegistry.effectiveGeminiKey()
            if (key.isBlank() || !isOnline(ctx)) {
                onAutoAttemptResult(false, "Offline or missing API key.")
                speak("Offline. Switch to fastest mode for local commands.")
                return
            }
            scope.launch { runAutonomousRestAttempt(ctx.applicationContext, key, s) }
            return
        }

        // Otherwise user is guiding, saving, adding aliases, or undoing on the current task (Rule 2)
        onGuidedSpokenText(ctx, raw)
    }

    fun runHeadlessAutomationTask(
        ctx: Context,
        taskPhrase: String,
        targetPackageHint: String = "",
        onComplete: ((com.selfpatch.app.automation.TaskResult) -> Unit)? = null
    ) {
        val appCtx = ctx.applicationContext
        init(appCtx)
        scope.launch {
            val result = com.selfpatch.app.automation.TaskExecutionEngine.executeTask(
                ctx = appCtx,
                userIntent = taskPhrase,
                targetPackageHint = targetPackageHint
            )
            lastStatus = if (result.success) {
                "Done '${taskPhrase.take(36)}' (${result.stepsExecuted} steps, ${result.durationMs}ms)"
            } else {
                "Stopped '${taskPhrase.take(36)}': ${result.summary}"
            }
            notifyAllListeners(isBusy = false)
            onComplete?.invoke(result)
        }
    }

    private suspend fun runAutonomousRestAttempt(ctx: Context, apiKey: String, session: LearningSession) {
        if (!busy.compareAndSet(false, true)) return
        try {
            val headlessResult = com.selfpatch.app.automation.TaskExecutionEngine.executeTask(
                ctx = ctx.applicationContext,
                userIntent = session.triggerName
            )
            if (activeSession === session) {
                onAutoAttemptResult(headlessResult.success, headlessResult.summary, fromLive = false)
            }
            if (headlessResult.durationMs >= 0L) return
            var completed = false
            var lastReason = ""
            for (turn in 1..MAX_AUTO_REST_TURNS) {
                if (activeSession !== session) return
                val dom = FastAccessibilityActuator.scrapeFullDom(maxElements = 240, publishToOverlay = false)
                val shotB64: String? = null
                val apps = CommandRegistry.installedAppLabels.entries.take(65)
                    .joinToString(", ") { "${it.key}=${it.value}" }
                val doneSteps = session.recordedSteps.joinToString(" -> ") { it.summary() }.ifBlank { "none" }

                val prompt = """
                    You are an autonomous Android task executor.
                    Goal task phrase: "${session.triggerName}".
                    Steps already completed: $doneSteps.
                    Turn $turn of $MAX_AUTO_REST_TURNS.
                    Screen pixel size: ${dom.screenW}x${dom.screenH}.
                    Installed apps (name=package): $apps.
                    100% Live DOM Scrape (each element has #id + real Android code name + center @(x,y), and matching #id:code badges are drawn on the screenshot):
                    ${dom.neuralDump}

                    RULES:
                    1) Try to complete "${session.triggerName}" ON YOUR OWN right now.
                    2) Prefer {"type":"TapDom","domId":12} referencing an exact #id from the 100% DOM scrape for fastest 100% accurate tap.
                    3) You may also use OpenApp, ClickByTextOrId (with fallbackX, fallbackY), ClickCoordinates, InputText, Scroll, SystemAction, Back, Home, Delay.
                    4) Set "status":
                       - "continue" if you are returning next step(s) and need to see the resulting screen after executing them.
                       - "done" if the goal task is complete (either already complete or will be complete right after executing "steps").
                       - "failed" if you are genuinely stuck, missing info, or cannot find how to perform it.
                    5) Keep "prompt" short (<=12 words).

                    Reply STRICT JSON ONLY:
                    {
                      "status": "continue",
                      "prompt": "short status",
                      "steps": []
                    }
                """.trimIndent()

                val resp = callGeminiMultimodal(apiKey, prompt, wavB64 = null, jpegB64 = shotB64)
                if (resp == null) {
                    lastReason = "Gemini API unreachable."
                    break
                }

                val st = resp.optString("status", "failed").trim().lowercase()
                lastReason = resp.optString("prompt", "").trim()
                val added = executeAndRecordSteps(ctx, session, resp)
                notifyAllListeners(isBusy = true)

                if (st == "done") {
                    completed = session.recordedSteps.isNotEmpty()
                    break
                }
                if (st == "failed" || added == 0) {
                    break
                }
                delay(40L)
            }

            if (activeSession !== session) return
            if (completed) {
                val doneMsg = lastReason.ifBlank { "हो गया! क्या \"${session.triggerName}\" सही से हुआ? हाँ बोलिए तो सेव कर दूं।" }
                onAutoAttemptResult(true, "Done", fromLive = false)
            } else {
                val failMsg = lastReason.ifBlank { "\"${session.triggerName}\" पूरा नहीं हो पाया। प्लीज गाइड कीजिए कैसे करना है।" }
                onAutoAttemptResult(false, failMsg, fromLive = false)
                speak("यह मैं खुद नहीं कर पाया। प्लीज गाइड कीजिए कैसे करना है, फिर मैं इसे सेव कर लूंगा।")
            }
        } catch (err: Throwable) {
            Log.w(TAG, "Auto REST attempt error: ${err.message}")
            if (activeSession === session) {
                onAutoAttemptResult(false, "Auto-try error. Guide me step by step to save it.")
                speak("I couldn't finish ${session.triggerName}. Guide me step by step to save it.")
            }
        } finally {
            busy.set(false)
        }
    }

    fun onGuidedSpokenText(ctx: Context, spokenText: String) {
        val appCtx = ctx.applicationContext
        val raw = spokenText.trim()
        if (com.selfpatch.app.automation.AutomationSessionManager.isAwaitingUserException() &&
            com.selfpatch.app.automation.ExceptionRuleEngine.submitUserResponse(raw)
        ) {
            return
        }
        val session = activeSession ?: return
        if (suppressAutoCommit) return
        val low = TwoStepVoiceMatcher.normalizeSpoken(raw)
        if (low.isEmpty()) return

        // Negative-only rollback: wipe wrong steps and stay open for clean step-by-step guidance
        if (TaskIntentFilter.isCorrectionPhrase(raw)) {
            rollbackLastOrCurrent(appCtx)
            return
        }
        if (isCancelPhrase(low)) {
            cancelSession(stopLive = true, speakFeedback = false)
            return
        }
        if (isUndoPhrase(low)) {
            cancelAutoCommit()
            undoLastStep(speakFeedback = false)
            return
        }
        val extractedAliases = extractInlineAliases(low)
        if (extractedAliases.isNotEmpty() && !isSavePhrase(low)) {
            addAliasesToActiveSession(extractedAliases, speakFeedback = false)
            scheduleAutoCommit()
            return
        }
        if (isSavePhrase(low)) {
            cancelAutoCommit()
            if (extractedAliases.isNotEmpty()) {
                extractedAliases.forEach { if (!session.aliases.contains(it)) session.aliases.add(it) }
            }
            confirmAndHotInject(session.triggerName, stopLive = true, speakFeedback = false, trackForRollback = true)
            return
        }

        // User spoke a new step while guiding -> pause 4s auto-commit while step runs
        cancelAutoCommit()

        // 1) Local <20ms Hot Cache reflex executes & records guided steps with ZERO cloud round-trip!
        val localReflex = HotDomReflex.matchAction(raw, allowFuzzy = true)
        if (localReflex != null) {
            scope.launch {
                val recordedStep: MacroStep? = when (localReflex) {
                    is HotDomReflex.ReflexAction.TapDom -> {
                        val (ok, _) = FastAccessibilityActuator.executeDomElementReflex(localReflex.match.element)
                        if (ok) FastAccessibilityActuator.domElementToStep(localReflex.match.element) else null
                    }
                    is HotDomReflex.ReflexAction.Scroll -> {
                        val (ok, _) = FastAccessibilityActuator.executeScrollReflex(localReflex.swipeDir, localReflex.label)
                        if (ok) MacroStep.Scroll(localReflex.swipeDir) else null
                    }
                    is HotDomReflex.ReflexAction.GlobalNav -> {
                        val (ok, _) = FastAccessibilityActuator.executeGlobalNavReflex(localReflex.actionId, localReflex.label)
                        if (ok) when (localReflex.actionId) {
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK -> MacroStep.Back
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME -> MacroStep.Home
                            else -> null
                        } else null
                    }
                    is HotDomReflex.ReflexAction.HardwareControl -> {
                        val (ok, _) = FastAccessibilityActuator.executeHardwareControlReflex(
                            appCtx, localReflex.op, localReflex.target, localReflex.value, localReflex.label
                        )
                        if (ok) MacroStep.SystemAction(localReflex.op, localReflex.target, localReflex.value) else null
                    }
                    is HotDomReflex.ReflexAction.WriteOrSearch -> {
                        val (ok, _) = FastAccessibilityActuator.executeWriteOrSearchHotCache(
                            appCtx, localReflex.appHint, localReflex.text, localReflex.isSearch, localReflex.submit
                        )
                        if (ok) MacroStep.InputText(localReflex.text, localReflex.submit) else null
                    }
                    is HotDomReflex.ReflexAction.TypeText -> {
                        val (ok, _) = FastAccessibilityActuator.executeTypeTextReflex(localReflex.text, localReflex.submit)
                        if (ok) MacroStep.InputText(localReflex.text, localReflex.submit) else null
                    }
                    is HotDomReflex.ReflexAction.ClipboardOp -> {
                        val (ok, _) = FastAccessibilityActuator.executeClipboardReflex(localReflex.op, localReflex.label)
                        if (ok) when (localReflex.op) {
                            "copy" -> MacroStep.SystemAction(SystemOp.CLIP_COPY)
                            "paste" -> MacroStep.SystemAction(SystemOp.CLIP_PASTE)
                            "cut" -> MacroStep.SystemAction(SystemOp.CLIP_CUT)
                            else -> MacroStep.SystemAction(SystemOp.CLIP_SELECT_ALL)
                        } else null
                    }
                    HotDomReflex.ReflexAction.ClearText -> {
                        val (ok, _) = FastAccessibilityActuator.executeClearTextReflex()
                        if (ok) MacroStep.SystemAction(SystemOp.CLEAR_TEXT) else null
                    }
                    HotDomReflex.ReflexAction.PressEnter -> {
                        val (ok, _) = FastAccessibilityActuator.executePressEnterReflex()
                        if (ok) MacroStep.SystemAction(SystemOp.KEY_ENTER) else null
                    }
                    HotDomReflex.ReflexAction.Backspace -> {
                        val (ok, _) = FastAccessibilityActuator.executeBackspaceReflex()
                        if (ok) MacroStep.SystemAction(SystemOp.KEY_DELETE) else null
                    }
                }
                if (recordedStep != null) recordLiveStep(recordedStep)
            }
            return
        }

        // 2) Option A Text-IR over already-open Hot Standby WebSocket (0ms connect, 1-line IR -> single opcode)
        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(appCtx)) {
            lastStatus = "offline or missing Gemini key"
            notifyAllListeners()
            return
        }
        if (GeminiLiveVoiceSession.TEXT_OPCODE_IR_MODE) {
            session.geminiPrompt = "IR: \"$raw\"..."
            lastStatus = "IR guiding: $raw"
            notifyAllListeners(isBusy = true)
            if (GeminiLiveVoiceSession.isTextIrActive()) {
                GeminiLiveVoiceSession.sendTextIrTurn(raw)
            } else {
                GeminiLiveVoiceSession.start(appCtx, key, raw, raw, alreadyAnnouncedLocally = false)
            }
            return
        }

        if (!busy.compareAndSet(false, true)) return
        session.geminiPrompt = "Performing: \"$raw\"..."
        lastStatus = "Gemini guiding: $raw"
        notifyAllListeners(isBusy = true)

        scope.launch {
            try {
                runGuidedTurn(appCtx, key, session, guidanceText = raw, guidanceWavB64 = null)
            } catch (err: Throwable) {
                lastStatus = "guidance err: ${err.message}"
                session.geminiPrompt = lastStatus
                Log.w(TAG, lastStatus)
                notifyAllListeners()
            } finally {
                busy.set(false)
            }
        }
    }

    fun addAliasesToActiveSession(phrases: List<String>, speakFeedback: Boolean = true) {
        val s = activeSession ?: return
        val added = mutableListOf<String>()
        for (p in phrases) {
            val clean = TwoStepVoiceMatcher.normalizeSpoken(p)
            if (clean.length >= 2 && clean != s.triggerName && !s.aliases.contains(clean)) {
                s.aliases.add(clean)
                added.add(clean)
            }
        }
        if (added.isNotEmpty()) {
            val addedCsv = added.joinToString(", ")
            val addedSpoken = added.joinToString(" and ")
            s.geminiPrompt = "Bound extra voice phrase(s): $addedCsv"
            lastStatus = s.geminiPrompt
            notifyAllListeners()
            if (speakFeedback) speak("Added voice command $addedSpoken.")
        }
    }

    fun undoLastStep(speakFeedback: Boolean = false) {
        val s = activeSession ?: return
        if (s.recordedSteps.isNotEmpty()) {
            val removed = s.recordedSteps.removeAt(s.recordedSteps.lastIndex)
            s.geminiPrompt = "Removed ${removed.summary()}. ${s.recordedSteps.size} step(s) left."
            lastStatus = s.geminiPrompt
            notifyAllListeners()
            if (speakFeedback) speak("Removed last step.")
        } else {
            s.geminiPrompt = "No steps to undo."
            notifyAllListeners()
        }
    }

    /**
     * Called ONLY on unknown speech utterances that miss Hot Cache and __negative_noise__.
     * Completely silent no-op when offline or when learner is disabled.
     */
    fun onUnknownUtterance(ctx: Context, pcm16: ShortArray, embedding: FloatArray) {
        val appCtx = ctx.applicationContext
        val cfg = CommandRegistry.snapshot().config
        if (!cfg.learnerEnabled) return

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(appCtx)) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < COOLDOWN_MS) return
        if (!busy.compareAndSet(false, true)) return
        lastTriggerAtMs = now

        scope.launch {
            try {
                val curSession = activeSession
                if (curSession != null) {
                    val wavB64 = Base64.encodeToString(encodeWav16kMono(pcm16), Base64.NO_WRAP)
                    runGuidedTurn(appCtx, key, curSession, guidanceText = null, guidanceWavB64 = wavB64)
                } else {
                    analyzeNewUnknownUtterance(appCtx, key, pcm16, embedding)
                }
            } catch (err: Throwable) {
                lastStatus = "learner err: ${err.message}"
                Log.w(TAG, lastStatus)
                notifyAllListeners()
            } finally {
                busy.set(false)
            }
        }
    }

    fun submitTextGuidance(ctx: Context, guidance: String) {
        onGuidedSpokenText(ctx, guidance)
    }

    fun confirmAndHotInject(
        overrideTriggerName: String? = null,
        stopLive: Boolean = true,
        speakFeedback: Boolean = true,
        keepLongSessionOpen: Boolean = activeSession?.longSession == true,
        trackForRollback: Boolean = false
    ): CommandRecord? {
        cancelAutoCommit()
        val s = activeSession ?: return null
        val trigger = TwoStepVoiceMatcher.normalizeSpoken(overrideTriggerName ?: s.triggerName)
        if (trigger.isEmpty()) return null

        val spec: ActionSpec = when {
            s.recordedSteps.isNotEmpty() -> ActionSpec.RecordedMacroAction(s.recordedSteps.toList())
            s.candidateDirect != null -> s.candidateDirect!!
            else -> return null
        }

        val saved = CommandRegistry.upsertCommand(
            triggerName = trigger,
            action = spec,
            initialVectors = s.bufferedVectors.toList(),
            aliases = s.aliases.toList()
        )
        val savedIds = ArrayList<String>(2)
        savedIds.add(saved.id)

        // Option C: Auto-generalize into a reusable `$1` Hot-Cache template if steps contain a dynamic parameter
        var templateSaved = false
        if (spec is ActionSpec.RecordedMacroAction) {
            val generalized = OpcodeIrEngine.autoGeneralizeOnSave(trigger, spec.steps)
            if (generalized != null) {
                val (tplPhrase, tplSteps) = generalized
                val tplRec = CommandRegistry.upsertCommand(
                    triggerName = tplPhrase,
                    action = ActionSpec.RecordedMacroAction(tplSteps)
                )
                if (!tplRec.triggerName.contains("$1")) {
                    // Registry normalizer stripped the slot -> it would fire as a plain phrase with a literal "$1" target
                    CommandRegistry.deleteCommand(tplRec.id)
                    Log.w(TAG, "TPL DROPPED '$tplPhrase' -> registry stored '${tplRec.triggerName}' without \$1 slot")
                } else {
                    savedIds.add(tplRec.id)
                    templateSaved = true
                    Log.i(TAG, "Auto-generalized Hot-Cache template: '$tplPhrase' (${tplSteps.size} steps)")
                }
            }
        }

        if (trackForRollback) {
            lastAutoCommittedIds = savedIds
            lastAutoCommittedTrigger = trigger
            lastAutoCommittedAtMs = System.currentTimeMillis()
        }

        FastVoiceService.refreshCommands()
        val phraseCount = saved.allPhrases().size
        val stepCount = (saved.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps?.size ?: 1
        lastStatus = "Saved '${saved.triggerName}' ($stepCount steps, $phraseCount phrase(s)${if (templateSaved) " + \$1 TPL" else ""})"
        Log.i(TAG, lastStatus)
        TeachOverlayController.showSavedBanner(saved.triggerName, stepCount, templateAdded = templateSaved)

        if (keepLongSessionOpen && s.longSession) {
            s.triggerName = ""
            s.recordedSteps.clear()
            s.aliases.clear()
            s.candidateDirect = null
            s.liveBadge = if (GeminiLiveVoiceSession.isActive) "LIVE · SAVED!" else "✦ SAVED · READY"
            s.geminiPrompt = "Saved \"${saved.triggerName}\" to Fastest Mode. Ready for next task!"
            notifyAllListeners(isBusy = false)
            return saved
        }

        activeSession = null
        stopTts()
        TeachOverlayController.setAutoDomVisible(false)
        if (stopLive && GeminiLiveVoiceSession.isActive) {
            if (GeminiLiveVoiceSession.TEXT_OPCODE_IR_MODE) {
                GeminiLiveVoiceSession.returnToHotStandby()
            } else {
                GeminiLiveVoiceSession.stop(resumeLocal = true)
            }
        }
        notifyAllListeners()
        return saved
    }

    fun cancelSession(stopLive: Boolean = true, speakFeedback: Boolean = false) {
        cancelAutoCommit()
        appCtxRef?.let {
            com.selfpatch.app.automation.AutomationSessionManager.disarm(it, "session_cancelled", flushToFirebase = false)
        }
        WorkflowDisambiguator.clear()
        WorkflowTeachController.clear()
        WorkflowVoiceChat.clear()
        val s = activeSession
        if (s != null && s.longSession && !stopLive) {
            clearCurrentTaskInLongSession()
            return
        }
        activeSession = null
        stopTts()
        TeachOverlayController.setAutoDomVisible(false)
        if (stopLive && GeminiLiveVoiceSession.isActive) {
            if (GeminiLiveVoiceSession.TEXT_OPCODE_IR_MODE) {
                GeminiLiveVoiceSession.returnToHotStandby()
            } else {
                GeminiLiveVoiceSession.stop(resumeLocal = true)
            }
        }
        lastStatus = "session returned to hot-standby"
        notifyAllListeners()
    }

    private fun isSavePhrase(low: String): Boolean =
        low == "save" || low == "done" || low == "confirm" || low == "finish" ||
            low.startsWith("save this") || low.startsWith("save it") ||
            low.startsWith("save task") || low.startsWith("save command") ||
            low.contains("save to task") || low.contains("save to list") ||
            low.contains("save to all task") || low.contains("save permanently") ||
            low.contains("save this to")

    private fun isCancelPhrase(low: String): Boolean =
        low == "cancel" || low == "abort" || low == "stop teaching" ||
            low == "cancel teaching" || low == "forget it" || low == "never mind"

    private fun isUndoPhrase(low: String): Boolean =
        low == "undo" || low == "undo step" || low == "undo last step" || low == "remove last step"

    private fun extractInlineAliases(low: String): List<String> {
        val markers = listOf("also say ", "add phrase ", "add command ", "add voice ", "bind phrase ", "alias ", "or say ")
        val hit = markers.firstOrNull { low.contains(it) } ?: return emptyList()
        val tail = low.substringAfter(hit).trim()
        if (tail.isEmpty()) return emptyList()
        return tail.split(Regex("\\s*(?:,|\\bor\\b|\\band also\\b)\\s*"))
            .map { TwoStepVoiceMatcher.normalizeSpoken(it) }
            .filter { it.length >= 2 }
    }

    private suspend fun analyzeNewUnknownUtterance(
        ctx: Context,
        apiKey: String,
        pcm16: ShortArray,
        embedding: FloatArray
    ) {
        val wavB64 = Base64.encodeToString(encodeWav16kMono(pcm16), Base64.NO_WRAP)
        val instruction = """
            Transcribe the short voice command in this audio clip.
            If background noise or chatter, return {"ignore": true}.
            Otherwise return STRICT JSON ONLY: {"ignore": false, "triggerName": "lowercase short phrase"}.
        """.trimIndent()
        val resp = callGeminiMultimodal(apiKey, instruction, wavB64, null) ?: return
        if (resp.optBoolean("ignore", false)) return
        val trigger = TwoStepVoiceMatcher.normalizeSpoken(resp.optString("triggerName"))
        if (trigger.length < 3) return
        init(ctx)
        TeachOverlayController.attach(ctx)
        val session = LearningSession(
            triggerName = trigger,
            bufferedVectors = mutableListOf(embedding.copyOf()),
            recordedSteps = mutableListOf(),
            candidateDirect = null,
            geminiPrompt = "\"$trigger\" is not saved yet. Guide me step by step, then say save.",
            rawPcm = pcm16.copyOf()
        )
        activeSession = session
        lastStatus = "Gemini Teach armed for '$trigger'"
        notifyAllListeners()
        speak("Not in task list. Tell me the first step for $trigger.")
    }

    private suspend fun runGuidedTurn(
        ctx: Context,
        apiKey: String,
        session: LearningSession,
        guidanceText: String?,
        guidanceWavB64: String?
    ) {
        val dom = FastAccessibilityActuator.scrapeFullDom(maxElements = 240, publishToOverlay = false)
        val shotB64: String? = null
        val apps = CommandRegistry.installedAppLabels.entries.take(65)
            .joinToString(", ") { "${it.key}=${it.value}" }
        val existingSteps = session.recordedSteps.joinToString(" -> ") { it.summary() }.ifBlank { "none" }
        val aliasesCsv = session.aliases.joinToString(", ").ifBlank { "none" }

        val instruction = """
            You are Gemini Voice Live teaching helper on Android.
            The user is teaching multi-step task: "${session.triggerName}" (extra voice aliases: $aliasesCsv).
            Recorded steps so far: $existingSteps
            User's current voice instruction: ${guidanceText ?: "(see attached audio)"}

            STRICT RULES:
            1) Act ONLY as a helper: execute ONLY the exact action(s) the user just asked for right now. NEVER guess or auto-complete unrequested future steps.
            2) Screen pixel dimensions are ${dom.screenW}x${dom.screenH}. Prefer {"type":"TapDom","domId":12} referencing an exact #id from the 100% DOM scrape below!
            3) Otherwise use ClickByTextOrId (with fallbackX, fallbackY) or ClickCoordinates (real pixel x,y).
            4) If the user asks to save/confirm/finish (optionally naming extra voice commands), set "confirmSave": true and put any extra voice trigger phrases into "extraAliases": ["..."].
            5) If the user wants to bind extra voice phrases right now without saving yet, put them in "extraAliases": ["..."] and leave "steps": [].
            6) If the user says undo, set "undo": true. If cancel/stop, set "cancel": true.
            7) Keep "prompt" very short (<=12 words) because it is spoken aloud on main speaker.

            Installed apps (name=package): $apps
            100% Live DOM Scrape (with real code names & #id badges drawn on screen):
            ${dom.neuralDump}

            Reply STRICT JSON ONLY:
            {
              "confirmSave": false,
              "cancel": false,
              "undo": false,
              "extraAliases": [],
              "prompt": "Short spoken confirmation",
              "steps": [
                {"type": "TapDom", "domId": 12},
                {"type": "OpenApp", "packageName": "", "appLabel": ""},
                {"type": "ClickByTextOrId", "text": "", "viewId": "", "fallbackX": -1, "fallbackY": -1},
                {"type": "ClickCoordinates", "x": 540, "y": 1900},
                {"type": "InputText", "text": "", "submit": false},
                {"type": "Scroll", "direction": "down"},
                {"type": "SystemAction", "op": "TORCH_ON", "target": "", "value": ""},
                {"type": "WaitForNode", "query": "", "timeoutMs": 1500},
                {"type": "Back"},
                {"type": "Home"},
                {"type": "Delay", "ms": 300}
              ]
            }
        """.trimIndent()

        val resp = callGeminiMultimodal(apiKey, instruction, guidanceWavB64, shotB64)
        if (resp == null) {
            session.geminiPrompt = "Gemini unreachable. Check internet and repeat step."
            lastStatus = session.geminiPrompt
            notifyAllListeners()
            speak("Network error, please repeat.")
            return
        }

        if (resp.optBoolean("cancel", false)) {
            cancelSession(speakFeedback = true)
            return
        }
        if (resp.optBoolean("undo", false)) {
            undoLastStep(speakFeedback = true)
            return
        }

        val extraArr = resp.optJSONArray("extraAliases")
        if (extraArr != null) {
            for (i in 0 until extraArr.length()) {
                val a = TwoStepVoiceMatcher.normalizeSpoken(extraArr.optString(i))
                if (a.length >= 2 && a != session.triggerName && !session.aliases.contains(a)) {
                    session.aliases.add(a)
                }
            }
        }

        if (resp.optBoolean("confirmSave", false)) {
            confirmAndHotInject(session.triggerName)
            return
        }

        val addedCount = executeAndRecordSteps(ctx, session, resp)
        val reply = resp.optString("prompt").trim().ifBlank {
            if (addedCount > 0) "Done. Next step or say save." else "Couldn't perform that. Try again."
        }
        session.geminiPrompt = reply
        lastStatus = "Teaching '${session.triggerName}': ${session.recordedSteps.size} step(s)"
        notifyAllListeners()
        speak(reply)
    }

    private suspend fun executeAndRecordSteps(ctx: Context, session: LearningSession, resp: JSONObject): Int {
        var added = 0
        val stepsArr = resp.optJSONArray("steps") ?: return 0
        for (i in 0 until stepsArr.length()) {
            val stObj = stepsArr.optJSONObject(i) ?: continue
            val step = if (stObj.optString("type").equals("TapDom", ignoreCase = true)) {
                val el = FastAccessibilityActuator.resolveDomElement(stObj.optInt("domId", -1)) ?: continue
                FastAccessibilityActuator.domElementToStep(el)
            } else {
                MacroStep.fromJson(stObj) ?: continue
            }
            val ok = runCatching { FastAccessibilityActuator.executeStep(step, waitBudgetMs = 400L) }.getOrDefault(false)
            Log.i(TAG, "EXEC ${step.summary()} -> ok=$ok")
            if (ok) {
                session.recordedSteps.add(step)
                added++
                if (step is MacroStep.OpenApp) {
                    FastAccessibilityActuator.waitForAppWindow(step.packageName.ifBlank { step.appLabel }, timeoutMs = 550L)
                }
            }
        }
        return added
    }

    private fun callGeminiMultimodal(
        apiKey: String,
        promptText: String,
        wavB64: String?,
        jpegB64: String?
    ): JSONObject? {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", promptText))
            if (!wavB64.isNullOrBlank()) {
                put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "audio/wav")
                    put("data", wavB64)
                }))
            }
            if (!jpegB64.isNullOrBlank()) {
                put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", jpegB64)
                }))
            }
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.15)
            })
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val orderedModels = buildList {
            workingModel?.let { add(it) }
            for (m in MODELS) if (m != workingModel) add(m)
        }
        val baseUrls = listOf(
            "https://generativelanguage.googleapis.com/v1beta/models",
            "https://aiplatform.googleapis.com/v1/publishers/google/models",
            "https://aiplatform.googleapis.com/v1beta1/publishers/google/models"
        )
        for (base in baseUrls) {
            val host = base.substringAfter("https://").substringBefore("/")
            for (model in orderedModels) {
                val url = "$base/$model:generateContent"
                val req = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey)
                    .post(payload.toString().toRequestBody(mediaType))
                    .build()
                val parsed = runCatching {
                    client.newCall(req).execute().use { res ->
                        if (!res.isSuccessful) {
                            val errSnippet = runCatching { res.body?.string()?.take(160) }.getOrNull().orEmpty()
                            Log.w(TAG, "Gemini $model ($host) HTTP ${res.code}: $errSnippet")
                            return@use null
                        }
                    val bodyStr = res.body?.string().orEmpty()
                    val text = JSONObject(bodyStr)
                        .optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")
                        ?.optJSONObject(0)?.optString("text", "").orEmpty()
                        .replace("```json", "")
                        .replace("```", "")
                        .trim()
                    if (text.startsWith("{")) JSONObject(text) else null
                }
            }.getOrNull()
                if (parsed != null) {
                    workingModel = model
                    return parsed
                }
            }
        }
        return null
    }

    private fun encodeWav16kMono(pcm16: ShortArray): ByteArray {
        val dataSize = pcm16.size * 2
        val totalSize = 36 + dataSize
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        writeAscii("RIFF"); writeIntLE(totalSize); writeAscii("WAVE")
        writeAscii("fmt "); writeIntLE(16); writeShortLE(1); writeShortLE(1)
        writeIntLE(AudioEmbeddingHelper.SAMPLE_RATE)
        writeIntLE(AudioEmbeddingHelper.SAMPLE_RATE * 2)
        writeShortLE(2); writeShortLE(16)
        writeAscii("data"); writeIntLE(dataSize)
        for (s in pcm16) writeShortLE(s.toInt())
        return out.toByteArray()
    }
}