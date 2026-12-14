package com.selfpatch.app.fastvoice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.selfpatch.app.MainActivity
import com.selfpatch.app.context.IntentContextBus
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Bare-metal 2-step voice trigger service:
 * - Zero-dead-zone continuous streaming (keeps SpeechRecognizer alive across back-to-back commands)
 * - Consumed-word cursor + O(1) HashMap lookup (<0.1ms match)
 * - Automatic fallback ladder if on-device language pack is unavailable (error=13)
 */
class FastVoiceService : Service() {

    private data class SrProfile(
        val label: String,
        val onDevice: Boolean,
        val preferOffline: Boolean,
        val langTag: String?
    )

    companion object {
        private const val TAG = "FastVoice"
        private const val CHANNEL_ID = "fastvoice_silent_v2"
        private const val NOTIF_ID = 7101
        private const val DUPLICATE_COOLDOWN_MS = 1100L
        private const val KEEP_STREAM_LIVE = true
        private const val STREAM_RESET_WORDS = 24

        const val ACTION_FORCE_TEST = "com.selfpatch.app.FORCE_VOICE_TEST"
        const val EXTRA_PHRASE = "phrase"

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var engineLabel: String = "stopped"
            private set
        @Volatile var lastHeard: String = "(listening...)"
            private set
        @Volatile var lastExecution: String = "Say any 2-step command (e.g. 'flash on', 'open camera')"
            private set
        @Volatile var lastError: String = ""
            private set
        val execSeq = AtomicLong(0L)

        @Volatile var onUiUpdate: (() -> Unit)? = null
        @Volatile private var activeInstance: FastVoiceService? = null

        fun startSafely(ctx: Context): Boolean {
            val appCtx = ctx.applicationContext
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastError = "RECORD_AUDIO permission missing"
                Log.w(TAG, lastError)
                return false
            }
            return runCatching {
                ContextCompat.startForegroundService(appCtx, Intent(appCtx, FastVoiceService::class.java))
                lastError = ""
                true
            }.getOrElse { err ->
                lastError = "FGS start blocked: ${err.javaClass.simpleName}: ${err.message}"
                Log.w(TAG, lastError)
                false
            }
        }

        fun stop(ctx: Context) {
            ctx.applicationContext.stopService(Intent(ctx.applicationContext, FastVoiceService::class.java))
        }

        fun refreshCommands() {
            activeInstance?.reloadIndex()
        }

        fun switchMode(fastest: Boolean) {
            // Unified AUTO mode: no manual toggle needed; keep helper for internal auto-return
            CommandRegistry.setFastestMode(true)
            TeachOverlayController.syncModeBadge()
            activeInstance?.applyVoiceMode()
        }

        fun pauseForLiveSession(hardReleaseMic: Boolean = GeminiLiveVoiceSession.ownsAudioMic()) {
            activeInstance?.setLiveMicPaused(true, hardReleaseMic)
        }

        fun resumeFromLiveSession() {
            activeInstance?.setLiveMicPaused(false, hardReleaseMic = false)
        }

        fun enterMediaHoldFromExternal(reason: String) {
            activeInstance?.enterMediaHold(reason)
        }

        fun runForcedBenchmarkNow(customPhrase: String? = null) {
            activeInstance?.benchmark?.trigger(customPhrase)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val execPool = HotPath.newExecPool()
    // Dedicated warm-up thread so registry load / index build / Shizuku warm never queue ahead of command execution.
    private val warmPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TwoStepVoiceWarm").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }

    private val profiles: List<SrProfile> by lazy {
        val defTag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
        buildList {
            // System recognizer with PREFER_OFFLINE (Soda) gives reliable lowest-latency streaming; keep it first.
            add(SrProfile("sys-offline($defTag)", onDevice = false, preferOffline = true, langTag = defTag))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(SrProfile("on-device($defTag)", onDevice = true, preferOffline = true, langTag = defTag))
                if (!defTag.equals("en-US", ignoreCase = true)) {
                    add(SrProfile("on-device(en-US)", onDevice = true, preferOffline = true, langTag = "en-US"))
                }
            }
            add(SrProfile("sys-live($defTag)", onDevice = false, preferOffline = false, langTag = defTag))
            add(SrProfile("sys-auto", onDevice = false, preferOffline = false, langTag = null))
        }
    }

    private var profileIdx = 0
    private var consecutiveSrErrors = 0
    private var srMutedNotif = false
    private var srMutedSystem = false
    private var srMutedA11y = false
    private var srMutedMusic = false
    @Volatile private var srProvidersSilenced = false
    @Volatile private var srSilenceInFlight = false
    @Volatile private var externalMediaPlaying = false
    private var mediaConfirmPending = false
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private val externalMediaConfirmRunnable = Runnable {
        mediaConfirmPending = false
        val am = getSystemService(AudioManager::class.java) ?: return@Runnable
        if (am.isMusicActive) {
            externalMediaPlaying = true
            restoreMusicStreamOnly()
        }
    }
    private val externalMediaIdleRunnable = Runnable {
        val am = getSystemService(AudioManager::class.java) ?: return@Runnable
        if (!am.isMusicActive) {
            externalMediaPlaying = false
            if (!destroyed && isRunning && !liveMicPaused && !mediaHold && recognizer != null) {
                acquireSrSilence()
            }
        }
    }
    private var modelDownloadRequested = false
    private var loggedReadyForProfile = -1

    private var wakeLock: PowerManager.WakeLock? = null
    private var recognizer: SpeechRecognizer? = null
    private var listeningNow = false
    private var destroyed = false
    private var benchmark: VoiceBenchmark? = null
    private var cnn: Tier0CnnListener? = null
    private val registryListener: () -> Unit = {
        warmPool.execute { reloadIndex() }
        applyEngineMode()
    }

    @Volatile private var voiceIndex: TwoStepVoiceIndex = TwoStepVoiceIndex(emptyList(), HashMap())
    private var consumedWordCount = 0
    private var lastConsumedTwoStep: TwoStepVoiceMatch? = null
    private var lastExecutedTaskPhrase: String = ""
    private var lastExecutedTaskAtMs: Long = 0L
    @Volatile private var lastGeminiTaskPhrase: String = ""
    @Volatile private var lastGeminiTaskAtMs: Long = 0L
    @Volatile private var liveMicPaused = false
    @Volatile private var partialHandled = false
    private var lastFireKey = ""
    private var lastFireAtMs = 0L
    private var lastUiNotifyAtMs = 0L
    private var pendingPrefixRunnable: Runnable? = null
    private var unmatchedStableRunnable: Runnable? = null
    private var lastUnmatchedPartialNorm: String = ""
    private var guidedStableRunnable: Runnable? = null
    private var lastGuidedPartialNorm: String = ""

    private val leadingTwoStepVerbs = setOf(
        "open", "close", "launch", "start", "stop", "exit", "kill",
        "turn", "switch", "enable", "disable"
    )
    private val danglingQueryWords = setOf(
        "search", "type", "write", "enter", "input", "find", "play", "call",
        "navigate", "route", "directions", "click", "tap", "press", "select",
        "to", "for", "from", "and", "aur", "on", "in", "at", "par", "pe", "ko", "se", "me", "mein"
    )
    private val queryStartVerbs = setOf(
        "search", "type", "write", "input", "play", "navigate", "directions", "route", "likho"
    )

    private val restartRunnable = Runnable {
        if (!destroyed && isRunning && !liveMicPaused && !mediaHold && cnn?.isRunning != true &&
            !WakeGate.isRunning && !WakeGate.enrolling
        ) startListeningInternal()
    }

    // MEDIA-HOLD: while a song plays (play-rule) every voice engine (recognizer, CNN, Gemini) is off.
    // Only the on-device "play" spotter (WakeGate, no audio focus) stays on to reopen the mic.
    @Volatile private var mediaHold = false
    private var mediaHoldSinceMs = 0L
    private var mediaSeenActive = false
    private var mediaIdlePolls = 0
    @Volatile private var playPrefixUntilMs = 0L
    // Set by a voice stop: a bare "play" then resumes the same song
    @Volatile private var songPaused = false
    private val songResumePhrases = setOf("play", "resume", "play song", "play the song", "play music")
    private val resumeSongRunnable: Runnable = Runnable { resumeSong() }

    private val mediaWatchRunnable = object : Runnable {
        override fun run() {
            if (destroyed || !isRunning || !mediaHold) return
            val active = getSystemService(AudioManager::class.java)?.isMusicActive == true
            val heldMs = SystemClock.elapsedRealtime() - mediaHoldSinceMs
            if (active) {
                if (!mediaSeenActive) Log.i(TAG, "MEDIA-HOLD music is active after ${heldMs}ms")
                mediaSeenActive = true
                mediaIdlePolls = 0
            } else {
                mediaIdlePolls++
            }
            val release = when {
                !mediaSeenActive && heldMs > 20_000L -> "music never started"
                mediaSeenActive && heldMs > 15_000L && mediaIdlePolls >= 10 -> "music stopped"
                else -> null
            }
            if (release != null) {
                exitMediaHold(release)
                return
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    private fun enterMediaHold(reason: String) {
        mainHandler.post {
            if (destroyed || !isRunning) return@post
            mediaHold = true
            songPaused = false
            mainHandler.removeCallbacks(resumeSongRunnable)
            playPrefixUntilMs = 0L
            mediaHoldSinceMs = SystemClock.elapsedRealtime()
            mediaSeenActive = false
            mediaIdlePolls = 0
            cancelPendingPrefix()
            cancelUnmatchedFastTrigger()
            cancelGuidedFastTrigger()
            consumedWordCount = 0
            lastConsumedTwoStep = null
            partialHandled = true
            listeningNow = false
            mainHandler.removeCallbacks(restartRunnable)
            cnn?.stop()
            destroyRecognizer(keepSilence = false)
            if (GeminiLearnerService.isSessionActive()) {
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
            }
            engineLabel = "media-hold"
            val spotter = SongWordListener.start(applicationContext) { word ->
                mainHandler.post {
                    if (!mediaHold) return@post
                    if (word == "play") {
                        openPlayWindow()
                    } else {
                        releaseMediaGate("$word heard")
                        stopSongByVoice()
                    }
                }
            }
            if (!spotter) {
                lastExecution = "PLAYING - mic off (word model still downloading)"
                execSeq.incrementAndGet()
                notifyUi(force = true)
            }
            Log.i(TAG, "MEDIA-GATE on ($reason) -> all voice engines off, wordSpotter=$spotter")
            mainHandler.removeCallbacks(mediaWatchRunnable)
            mainHandler.postDelayed(mediaWatchRunnable, 1000L)
        }
    }

    private fun releaseMediaGate(why: String) {
        mediaHold = false
        SongWordListener.stop()
        mainHandler.removeCallbacks(mediaWatchRunnable)
        Log.i(TAG, "MEDIA-HOLD off ($why) -> resuming mic")
    }

    private fun openPlayWindow() {
        releaseMediaGate("play heard")
        playPrefixUntilMs = SystemClock.elapsedRealtime() + 8000L
        lastExecution = "PLAY -> say 'play <song>' or 'stop'"
        execSeq.incrementAndGet()
        mainHandler.removeCallbacks(restartRunnable)
        startListeningInternal()
        val since = mediaHoldSinceMs
        mainHandler.postDelayed({
            if (!destroyed && isRunning && !mediaHold && mediaHoldSinceMs == since) {
                val am = getSystemService(AudioManager::class.java)
                if (am != null && !am.isMusicActive) {
                    val t = SystemClock.uptimeMillis()
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                }
                enterMediaHold("re-sleep")
            }
        }, 7000L)
        notifyUi(force = true)
    }

    private val songStopPhrases = setOf("stop", "pause", "stop song", "stop the song", "stop music", "band karo")

    private fun pauseSong() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
    }

    private fun stopSongByVoice() {
        playPrefixUntilMs = 0L
        mediaHoldSinceMs = 0L // cancels the pending re-sleep that would resume the song
        partialHandled = true
        listeningNow = false
        runCatching { recognizer?.cancel() }
        pauseSong()
        for (d in longArrayOf(500L, 1500L)) {
            mainHandler.postDelayed({ if (!destroyed && !mediaHold) pauseSong() }, d)
        }
        songPaused = true
        lastExecution = "SONG STOPPED -> say 'play' to resume"
        execSeq.incrementAndGet()
        Log.i(TAG, "MEDIA-HOLD voice stop -> normal mode")
        applyEngineMode()
        if (cnn?.isRunning != true) scheduleRestart(300L)
        notifyUi(force = true)
    }

    private fun resumeSong() {
        mainHandler.removeCallbacks(resumeSongRunnable)
        if (destroyed || !isRunning || mediaHold || liveMicPaused || !songPaused) return
        val am = getSystemService(AudioManager::class.java) ?: return
        songPaused = false
        partialHandled = true
        listeningNow = false
        runCatching { recognizer?.cancel() }
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
        lastExecution = "SONG RESUMED"
        execSeq.incrementAndGet()
        Log.i(TAG, "MEDIA-HOLD voice play -> resume song")
        enterMediaHold("voice resume")
        notifyUi(force = true)
    }

    private fun exitMediaHold(why: String) {
        releaseMediaGate(why)
        if (!destroyed && isRunning && !liveMicPaused) {
            applyEngineMode()
            if (cnn?.isRunning != true) scheduleRestart(200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        destroyed = false
        val firstStart = !isRunning
        warmPool.execute {
            runCatching {
                val am = getSystemService(AudioManager::class.java)
                if (am != null && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
            CommandRegistry.init(this)
            WorkflowPreferenceStore.initLocalOnly(applicationContext)
            GeminiLearnerService.bindContext(applicationContext)
            if (voiceIndex.items.isEmpty()) reloadIndex()
            mainHandler.post {
                TeachOverlayController.attach(applicationContext)
                applyVoiceMode()
            }
            if (firstStart) {
                val warmed = runCatching { TwoStepCommands.warmShizuku() }.getOrDefault(false)
                Log.i(TAG, "Persistent Shizuku pre-warm -> $warmed")
            }
            silenceRecognitionProvidersViaShizuku()
            SongWordListener.prepare(applicationContext)
            // Defer cloud sync & Gemini standby warm until bare-metal local mic is armed
            WorkflowPreferenceStore.initAndSyncAsync(applicationContext)
            WorkflowDisambiguator.warmCache(applicationContext)
            mainHandler.postDelayed({
                if (!destroyed && isRunning) {
                    warmPool.execute { GeminiLearnerService.preWarmHotStandby(applicationContext) }
                }
            }, 1500L)
        }

        val notif = buildSilentNotification()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.getOrElse { err ->
            lastError = "startForeground failed: ${err.message}"
            Log.e(TAG, lastError)
            false
        }

        if (!promoted) {
            stopSelf()
            return START_NOT_STICKY
        }

        acquireSafeWakeLock()
        registerPlaybackMonitor()
        ensureBenchmark().register(this)
        GeminiMultiTaskBench.registerReceiver(this)
        activeInstance = this
        isRunning = true

        mainHandler.post {
            CommandRegistry.addListener(registryListener)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        listeningNow = false
        engineLabel = "stopped"
        if (activeInstance === this) activeInstance = null
        CommandRegistry.removeListener(registryListener)
        cancelPendingPrefix()
        cancelUnmatchedFastTrigger()
        cancelGuidedFastTrigger()
        GeminiMultiTaskBench.stop()
        GeminiMultiTaskBench.unregisterReceiver(this)
        GeminiLearnerService.stopContinuousGeminiMode()
        TeachOverlayController.detach()
        cnn?.stop()
        cnn = null
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(mediaWatchRunnable)
        mediaHold = false
        WakeGate.stop()
        SongWordListener.stop()
        benchmark?.unregister(this)
        unregisterPlaybackMonitor()
        destroyRecognizer(keepSilence = false)
        releaseSafeWakeLock()
        notifyUi()
        super.onDestroy()
    }

    private fun ensureBenchmark(): VoiceBenchmark {
        benchmark?.let { return it }
        return VoiceBenchmark(
            appCtx = applicationContext,
            mainHandler = mainHandler,
            execPool = execPool,
            getIndex = { voiceIndex },
            getEngineLabel = { engineLabel },
            getRecognizer = { recognizer },
            getCursor = { consumedWordCount },
            resetStreamState = {
                consumedWordCount = 0
                lastFireKey = ""
                lastFireAtMs = 0L
            },
            dispatchPartial = { phrase, cb -> handleHypotheses(listOf(phrase), isPartial = true, forcedCallback = cb) },
            onSummary = { summary ->
                lastExecution = summary
                execSeq.incrementAndGet()
                notifyUi()
            }
        ).also { benchmark = it }
    }

    fun reloadIndex() {
        voiceIndex = TwoStepCommands.buildVoiceIndex(this)
        if (WorkflowDisambiguator.refreshIfAppsChanged(applicationContext)) {
            GeminiLiveVoiceSession.onInstalledAppsChanged()
        }
    }

    private fun notifyUi(force: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastUiNotifyAtMs < 140L) return
        lastUiNotifyAtMs = now
        TeachOverlayController.updateStatus(
            heard = lastHeard,
            status = lastExecution,
            isTeach = GeminiLearnerService.isSessionActive()
        )
        mainHandler.post { runCatching { onUiUpdate?.invoke() } }
    }

    private fun cancelPendingPrefix() {
        pendingPrefixRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrefixRunnable = null
    }

    private fun cancelUnmatchedFastTrigger() {
        unmatchedStableRunnable?.let { mainHandler.removeCallbacks(it) }
        unmatchedStableRunnable = null
        lastUnmatchedPartialNorm = ""
    }

    private fun cancelGuidedFastTrigger() {
        guidedStableRunnable?.let { mainHandler.removeCallbacks(it) }
        guidedStableRunnable = null
        lastGuidedPartialNorm = ""
    }

    private fun setLiveMicPaused(paused: Boolean, hardReleaseMic: Boolean = false) {
        mainHandler.post {
            if (destroyed) return@post
            liveMicPaused = paused
            if (paused) {
                cancelPendingPrefix()
                cancelUnmatchedFastTrigger()
                cancelGuidedFastTrigger()
                mainHandler.removeCallbacks(restartRunnable)
                listeningNow = false
                consumedWordCount = 0
                lastConsumedTwoStep = null
                if (hardReleaseMic) {
                    cnn?.stop()
                    destroyRecognizer(keepSilence = false)
                } else {
                    // Keep Soda warm & SR silence intact during brief Gemini audio prompts
                    runCatching { recognizer?.cancel() }
                }
                engineLabel = if (GeminiLiveVoiceSession.isActive) "gemini-4-live" else "gemini-teach"
                Log.i(TAG, "Local mic paused (hard=$hardReleaseMic) -> Gemini audio active")
                notifyUi(force = true)
            } else {
                if (isRunning) {
                    engineLabel = currentProfile().label
                    Log.i(TAG, "Gemini yielded audio -> resuming bare-metal local mic")
                    if (recognizer != null && cnn?.isRunning != true) {
                        scheduleRestart(15L)
                    } else {
                        applyEngineMode()
                        if (cnn?.isRunning != true) scheduleRestart(60L)
                    }
                    notifyUi(force = true)
                }
            }
        }
    }

    /**
     * Tier-0 CNN (AudioRecord -> VAD -> embedding -> HotCache -> CommandRouter) owns the mic whenever any
     * recorded spell vectors exist (~90-130ms). Otherwise the SpeechRecognizer 2-step engine runs as fallback.
     * Only one engine holds the mic at a time to avoid concurrent-capture silencing.
     */
    private fun applyVoiceMode() {
        mainHandler.post {
            if (destroyed || !isRunning) return@post
            // Unified AUTO dual mode: bare-metal O(1) runs always; Gemini 4 Live auto-engages ONLY on real unsaved/failed tasks
            GeminiLearnerService.stopContinuousGeminiMode()
            liveMicPaused = false
            warmPool.execute { reloadIndex() }
            lastExecution = "GEMINI READY"
            applyEngineMode()
            if (cnn?.isRunning != true) scheduleRestart(80L)
            notifyUi(force = true)
        }
    }

    private fun applyEngineMode() {
        if (destroyed || !isRunning || liveMicPaused || mediaHold) return
        val snapCmds = CommandRegistry.snapshot()
        val withVecs = snapCmds.commands.filter { it.voiceVectors.isNotEmpty() }
        Log.i(
            TAG,
            "ENGINE MODE check: commands=${snapCmds.commands.size} withVectors=${withVecs.size} " +
                "totalVecs=${withVecs.sumOf { it.voiceVectors.size }} noiseVecs=${snapCmds.noiseVectors.size} " +
                "enabledWithVecs=${withVecs.count { it.enabled }} cnnRunning=${cnn?.isRunning == true} " +
                "names=${withVecs.take(8).joinToString { it.triggerName + ":" + it.voiceVectors.size }}"
        )
        val wantCnn = snapCmds.commands.any { it.enabled && it.voiceVectors.isNotEmpty() }
        if (wantCnn) {
            if (cnn?.isRunning != true) {
                mainHandler.removeCallbacks(restartRunnable)
                listeningNow = false
                destroyRecognizer()
                val l = cnn ?: Tier0CnnListener(applicationContext).also { cnn = it }
                l.start()
                engineLabel = "tier0-cnn"
                Log.i(TAG, "Tier-0 CNN mic loop owns the mic (SpeechRecognizer paused)")
                notifyUi()
            }
        } else {
            val wasCnn = cnn?.isRunning == true
            if (wasCnn) {
                cnn?.stop()
                engineLabel = "stopped"
                Log.i(TAG, "No spell vectors -> Tier-0 CNN paused, SpeechRecognizer 2-step active")
            }
            if (wasCnn || recognizer == null) scheduleRestart(if (wasCnn) 300L else 0L)
        }
    }

    private fun currentProfile(): SrProfile = profiles[profileIdx.coerceIn(0, profiles.lastIndex)]

    private fun buildSilentNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm.deleteNotificationChannel("fastvoice_silent_v1") }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "LLFHS Engine", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.selfpatch.app.R.drawable.ic_llfhs_foreground)
            .setContentTitle("LLFHS")
            .setContentText("Bare-metal listener active")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pi)
            .build()
    }

    private fun acquireSafeWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "selfpatch:fastvoice_cpu").apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L)
            }
        }
    }

    private fun releaseSafeWakeLock() {
        runCatching {
            val wl = wakeLock
            wakeLock = null
            if (wl?.isHeld == true) wl.release()
        }
    }

    private fun buildRecognitionIntent(prof: SrProfile): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!prof.langTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prof.langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prof.langTag)
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2)
            if (prof.preferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }
    }

    private fun ensureRecognizer() {
        if (recognizer != null) return

        while (profileIdx < profiles.size) {
            val prof = currentProfile()
            val canCreate = if (prof.onDevice) {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            } else {
                SpeechRecognizer.isRecognitionAvailable(this)
            }
            if (!canCreate) {
                if (profileIdx < profiles.lastIndex) {
                    profileIdx++
                    continue
                } else {
                    engineLabel = "sr-unavailable"
                    lastError = "No SpeechRecognizer service found"
                    Log.e(TAG, lastError)
                    notifyUi()
                    return
                }
            }

            val created = runCatching {
                if (prof.onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(this)
                }
            }.onFailure { err ->
                Log.w(TAG, "Init failed for ${prof.label}: ${err.message}")
            }.getOrNull()

            if (created != null) {
                engineLabel = prof.label
                created.setRecognitionListener(recListener)
                recognizer = created
                Log.i(TAG, "Voice recognizer armed -> ${prof.label} (phrases=${voiceIndex.exactMap.size})")
                notifyUi()
                return
            }

            if (profileIdx < profiles.lastIndex) profileIdx++ else break
        }
    }

    private fun hasMediaPlaybackConfig(configs: List<AudioPlaybackConfiguration>?): Boolean {
        if (configs.isNullOrEmpty()) return false
        return configs.any { cfg ->
            val attrs = cfg.audioAttributes
            val u = attrs.usage
            (u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME) &&
                attrs.contentType != AudioAttributes.CONTENT_TYPE_SONIFICATION
        }
    }

    private fun registerPlaybackMonitor() {
        if (playbackCallback != null) return
        val am = getSystemService(AudioManager::class.java) ?: return
        externalMediaPlaying = am.isMusicActive
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                val hasMedia = hasMediaPlaybackConfig(configs) && am.isMusicActive
                if (hasMedia) {
                    mainHandler.removeCallbacks(externalMediaIdleRunnable)
                    if (!externalMediaPlaying && !mediaConfirmPending) {
                        mediaConfirmPending = true
                        mainHandler.postDelayed(externalMediaConfirmRunnable, 650L)
                    }
                } else if (!am.isMusicActive) {
                    mainHandler.removeCallbacks(externalMediaConfirmRunnable)
                    mediaConfirmPending = false
                    if (externalMediaPlaying) {
                        mainHandler.removeCallbacks(externalMediaIdleRunnable)
                        mainHandler.postDelayed(externalMediaIdleRunnable, 900L)
                    }
                }
            }
        }
        runCatching {
            am.registerAudioPlaybackCallback(cb, mainHandler)
            playbackCallback = cb
        }
    }

    private fun unregisterPlaybackMonitor() {
        mainHandler.removeCallbacks(externalMediaConfirmRunnable)
        mainHandler.removeCallbacks(externalMediaIdleRunnable)
        mediaConfirmPending = false
        val cb = playbackCallback ?: return
        playbackCallback = null
        runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioPlaybackCallback(cb) }
    }

    private fun collectRecognitionServicePackages(): Set<String> {
        val pkgs = LinkedHashSet<String>()
        runCatching {
            val cur = Settings.Secure.getString(contentResolver, "voice_recognition_service").orEmpty()
            val pkg = cur.substringBefore('/').trim()
            if (pkg.isNotEmpty() && pkg != packageName) pkgs.add(pkg)
        }
        runCatching {
            val services = packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            for (ri in services) {
                val p = ri.serviceInfo?.packageName?.trim().orEmpty()
                if (p.isNotEmpty() && p != packageName) pkgs.add(p)
            }
        }
        for (known in arrayOf("com.google.android.tts", "com.google.android.as", "com.google.android.googlequicksearchbox")) {
            if (runCatching { packageManager.getPackageInfo(known, 0); true }.getOrDefault(false)) {
                pkgs.add(known)
            }
        }
        return pkgs
    }

    private fun silenceRecognitionProvidersViaShizuku() {
        if (srProvidersSilenced || srSilenceInFlight) return
        if (!ShizukuShell.isReady()) return
        srSilenceInFlight = true
        try {
            val pkgs = collectRecognitionServicePackages()
            if (pkgs.isEmpty()) return
            var anyOk = false
            for (pkg in pkgs) {
                val ok = ShizukuShell.runFast(
                    "cmd appops set $pkg PLAY_AUDIO ignore; " +
                        "cmd appops set $pkg TAKE_AUDIO_FOCUS ignore; " +
                        "cmd appops set $pkg VIBRATE ignore"
                )
                if (ok) anyOk = true
            }
            if (anyOk) {
                srProvidersSilenced = true
                Log.i(TAG, "SR-SILENCE appops active for ${pkgs.joinToString(",")}")
                mainHandler.post { releaseSrSilence() }
            }
        } finally {
            srSilenceInFlight = false
        }
    }

    private fun acquireSrSilence() {
        if (srProvidersSilenced) return
        if (!srSilenceInFlight && ShizukuShell.isReady()) {
            warmPool.execute { silenceRecognitionProvidersViaShizuku() }
        }
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (!am.isStreamMute(AudioManager.STREAM_NOTIFICATION)) {
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                srMutedNotif = true
            }
        }
        runCatching {
            if (!am.isStreamMute(AudioManager.STREAM_SYSTEM)) {
                am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                srMutedSystem = true
            }
        }
        runCatching {
            if (!am.isStreamMute(AudioManager.STREAM_ACCESSIBILITY)) {
                am.adjustStreamVolume(AudioManager.STREAM_ACCESSIBILITY, AudioManager.ADJUST_MUTE, 0)
                srMutedA11y = true
            }
        }
        // Never mute STREAM_MUSIC on continuous listening; SR beeps use notification/system streams,
        // and muting music silences Gemini voice prompts and leaves media muted across reinstalls.
        if (srMutedMusic) restoreMusicStreamOnly()
    }

    private fun restoreMusicStreamOnly() {
        if (!srMutedMusic) return
        srMutedMusic = false
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) }
    }

    private fun releaseSrSilence() {
        mainHandler.removeCallbacks(externalMediaConfirmRunnable)
        mainHandler.removeCallbacks(externalMediaIdleRunnable)
        mediaConfirmPending = false
        val am = getSystemService(AudioManager::class.java)
        if (srMutedNotif) {
            srMutedNotif = false
            runCatching { am?.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0) }
        }
        if (srMutedSystem) {
            srMutedSystem = false
            runCatching { am?.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0) }
        }
        if (srMutedA11y) {
            srMutedA11y = false
            runCatching { am?.adjustStreamVolume(AudioManager.STREAM_ACCESSIBILITY, AudioManager.ADJUST_UNMUTE, 0) }
        }
        restoreMusicStreamOnly()
    }

    private fun destroyRecognizer(keepSilence: Boolean = false) {
        val r = recognizer
        recognizer = null
        if (r != null) {
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
        if (!keepSilence) releaseSrSilence()
    }

    private fun startListeningInternal() {
        if (destroyed || !isRunning || liveMicPaused || mediaHold) return
        ensureRecognizer()
        val r = recognizer ?: return
        val prof = currentProfile()
        consumedWordCount = 0
        lastConsumedTwoStep = null
        partialHandled = false
        cancelUnmatchedFastTrigger()
        cancelGuidedFastTrigger()

        runCatching {
            acquireSrSilence()
            listeningNow = true
            r.startListening(buildRecognitionIntent(prof))
        }.onFailure { err ->
            listeningNow = false
            lastError = "startListening err: ${err.message}"
            Log.w(TAG, lastError)
            destroyRecognizer(keepSilence = true)
            scheduleRestart(400L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed || !isRunning) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun handleHypotheses(
        candidates: List<String>,
        isPartial: Boolean,
        forcedCallback: ((ForcedExecMetric) -> Unit)? = null
    ) {
        val tEntryNs = SystemClock.elapsedRealtimeNanos()
        val primary = candidates.firstOrNull { it.isNotBlank() }?.trim()
        if (primary == null) {
            forcedCallback?.invoke(
                ForcedExecMetric("", false, "", "-", "-", 0, 0, 0, 0, "NONE", false, "blank input", consumedWordCount)
            )
            return
        }
        if (forcedCallback == null && (liveMicPaused || GeminiLearnerService.isSpeaking || GeminiLiveVoiceSession.ownsAudioMic())) return
        if (forcedCallback == null && mediaHold) return
        val enrollNorm = TwoStepCommands.normalizeSpoken(primary)
        if (forcedCallback == null && !mediaHold && enrollNorm.startsWith("learn") && enrollNorm.contains("play")) {
            partialHandled = true
            listeningNow = false
            cancelPendingPrefix()
            cancelUnmatchedFastTrigger()
            runCatching { recognizer?.cancel() }
            destroyRecognizer()
            lastHeard = primary
            lastExecution = "PLAY TRAIN -> say 'play something' 3 times now"
            execSeq.incrementAndGet()
            notifyUi(force = true)
            WakeGate.enroll(applicationContext, 3, true) { ok ->
                mainHandler.post {
                    lastExecution = if (ok) "PLAY TRAINED" else "PLAY TRAIN failed"
                    execSeq.incrementAndGet()
                    notifyUi(force = true)
                    scheduleRestart(300L)
                }
            }
            return
        }
        val playPending = forcedCallback == null && SystemClock.elapsedRealtime() < playPrefixUntilMs
        if (playPending) {
            // While a song is up only "play <song>" or "stop" gets through; normal commands stay off
            val said = TwoStepCommands.normalizeSpoken(primary)
            if (said in songStopPhrases || (!isPartial && said.removePrefix("play ") in songStopPhrases)) {
                cancelUnmatchedFastTrigger()
                stopSongByVoice()
                return
            }
            if (!said.startsWith("play ")) return
        }
        if (forcedCallback == null && songPaused) {
            // A partial "play" waits briefly so "play <song>" can still arrive
            mainHandler.removeCallbacks(resumeSongRunnable)
            if (TwoStepCommands.normalizeSpoken(primary) in songResumePhrases) {
                lastHeard = primary
                cancelUnmatchedFastTrigger()
                if (isPartial) mainHandler.postDelayed(resumeSongRunnable, 900L) else resumeSong()
                return
            }
        }
        val effective = primary
        lastHeard = effective

        // Hot actions run locally, reasoning goes to Gemini
        if (forcedCallback == null) {
            dispatchCommand(effective, isPartial, candidates, tEntryNs)
            notifyUi(force = !isPartial)
            return
        }

        if (forcedCallback == null && GeminiLearnerService.isSessionActive()) {
            notifyUi(force = !isPartial)
            if (!isPartial) {
                cancelGuidedFastTrigger()
                consumedWordCount = 0
                if (GeminiLearnerService.isRestLongSessionActive()) {
                    GeminiLearnerService.onContinuousRestUtterance(applicationContext, primary)
                } else {
                    GeminiLearnerService.onGuidedSpokenText(applicationContext, primary)
                }
            } else {
                scheduleGuidedFastTrigger(primary)
            }
            return
        }

        // Negative-only rollback ("wrong" / "galat"): undo recent 4s auto-commit OR re-teach last executed task
        if (!isPartial && forcedCallback == null && TaskIntentFilter.isCorrectionPhrase(primary)) {
            if (GeminiLearnerService.canRollbackRecentAutoCommit()) {
                consumedWordCount = 0
                GeminiLearnerService.rollbackLastOrCurrent(applicationContext)
                return
            }
            if (lastExecutedTaskPhrase.isNotEmpty() &&
                (SystemClock.elapsedRealtime() - lastExecutedTaskAtMs) < 15_000L
            ) {
                val fixTarget = lastExecutedTaskPhrase
                lastExecutedTaskPhrase = ""
                consumedWordCount = 0
                Log.i(TAG, "AUTO-FIX triggered by user correction '$primary' -> '$fixTarget'")
                GeminiLearnerService.startTeachSessionFromUnmatched(
                    ctx = applicationContext,
                    spokenPhrase = fixTarget,
                    preRecordedSteps = emptyList(),
                    unmatchedTail = "user said last execution went wrong; wait for guided taps"
                )
                return
            }
        }

        val idx = voiceIndex

        // 1) Fast Path A: Multi-step & custom saved tasks in O(1) RAM HashMap (<0.1ms)
        for (phrase in candidates) {
            val words = TwoStepCommands.tokenizeSpoken(phrase)
            if (words.isEmpty()) continue
            if (words.size < consumedWordCount) consumedWordCount = 0

            val mHit = TwoStepCommands.matchMultiStepTailO1(idx, words, consumedWordCount) ?: continue
            cancelPendingPrefix()
            cancelUnmatchedFastTrigger()
            val key = "multi:${mHit.record.id}"
            val now = SystemClock.elapsedRealtime()
            if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
                consumedWordCount = words.size
                return
            }

            lastFireKey = key
            lastFireAtMs = now
            lastExecutedTaskPhrase = mHit.record.triggerName
            lastExecutedTaskAtMs = now
            consumedWordCount = words.size
            val matchUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
            val stepCount = (mHit.record.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps?.size ?: 1
            lastExecution = "RUN [MULTI ${stepCount}s | match ${matchUs}us] ${mHit.record.triggerName}"
            execSeq.incrementAndGet()
            HotPath.noteHit()
            Log.i(TAG, "O(1) MULTI [${matchUs}us] -> '${mHit.record.triggerName}' via '${mHit.matchedPhrase}'")
            notifyUi(force = true)

            CommandRouter.dispatchSavedCommandFast(applicationContext, mHit.record, mHit.matchedPhrase) { ok, detail, ms ->
                val status = if (ok) "OK" else "FAIL"
                lastExecution = "$status [MULTI ${ms}ms | match ${matchUs}us] ${mHit.record.triggerName} -> $detail"
                execSeq.incrementAndGet()
                notifyUi(force = true)
                if (!ok && !destroyed && isRunning && !GeminiLearnerService.isSessionActive()) {
                    Log.i(TAG, "Saved multi-step '${mHit.record.triggerName}' failed ($detail) -> auto-routing to Gemini 4 Live")
                    GeminiLearnerService.startTeachSessionFromUnmatched(
                        ctx = applicationContext,
                        spokenPhrase = mHit.record.triggerName,
                        preRecordedSteps = CommandRouter.lastCompletedMacroSteps,
                        unmatchedTail = "saved task failed ($detail); finish it fast or ask user to guide & re-save"
                    )
                }
            }
            forcedCallback?.invoke(
                ForcedExecMetric(
                    inputPhrase = primary,
                    matched = true,
                    matchedPhrase = mHit.matchedPhrase,
                    commandName = mHit.record.triggerName,
                    verb = "MULTI",
                    matchUs = matchUs,
                    queueDelayUs = 0L,
                    execMs = 1L,
                    totalUs = matchUs,
                    method = "MULTI-O1",
                    ok = true,
                    detail = mHit.record.preWarmedAction.compactLabel(),
                    cursorAfter = consumedWordCount
                )
            )
            return
        }

        // 2) Fast Path B: Bare-metal 2-step ON/OFF & OPEN/CLOSE in O(1) RAM HashMap
        for (phrase in candidates) {
            val words = TwoStepCommands.tokenizeSpoken(phrase)
            if (words.isEmpty()) continue
            if (words.size < consumedWordCount) consumedWordCount = 0

            val hit = TwoStepCommands.matchTailO1(idx, words, consumedWordCount, isPartial = isPartial) ?: continue

            if (isPartial && forcedCallback == null && TwoStepCommands.isMultiStepPrefix(idx, hit.matchedPhrase)) {
                cancelPendingPrefix()
                val deferredWordsSize = words.size
                val r = Runnable {
                    pendingPrefixRunnable = null
                    if (!destroyed && isRunning && !GeminiLearnerService.isSessionActive()) {
                        fireTwoStepHit(hit, primary, deferredWordsSize, tEntryNs, isPartial = false, forcedCallback = null)
                    }
                }
                pendingPrefixRunnable = r
                mainHandler.postDelayed(r, 750L)
                HotPath.arm(applicationContext, execPool)
                notifyUi(force = false)
                return
            }

            cancelPendingPrefix()
            cancelUnmatchedFastTrigger()
            fireTwoStepHit(hit, primary, words.size, tEntryNs, isPartial = isPartial, forcedCallback = forcedCallback)
            return
        }

        // If user keeps talking past a saved multi-step prefix, cancel the deferred 2-step fire so the full phrase resolves cleanly
        if (isPartial && pendingPrefixRunnable != null) {
            val wordsNow = TwoStepCommands.tokenizeSpoken(primary)
            if (wordsNow.size > consumedWordCount + 2) cancelPendingPrefix()
        }

        // 2.5) Fast Path C: Local <20ms Hot Cache reflex (taps, scroll, nav, volume/media, write/search) before Gemini
        if (pendingPrefixRunnable == null) {
            val ctxApp = if (consumedWordCount > 0) {
                lastConsumedTwoStep?.item?.let { it.pkgName.ifBlank { it.name } }.orEmpty()
            } else ""
            for (phrase in candidates) {
                val words = TwoStepCommands.tokenizeSpoken(phrase)
                if (words.isEmpty()) continue
                if (words.size < consumedWordCount) consumedWordCount = 0
                if (words.size <= consumedWordCount) continue
                val seg = if (consumedWordCount == 0) phrase else words.drop(consumedWordCount).joinToString(" ")
                if (tryFireHotDomReflex(seg, primary, words.size, tEntryNs, allowFuzzy = !isPartial, forcedCallback = forcedCallback, contextAppHint = ctxApp)) {
                    return
                }
            }
        }

        val missUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        forcedCallback?.invoke(
            ForcedExecMetric(primary, false, "", "-", "-", missUs, 0, 0, missUs, "NO_MATCH", false, "no phrase match", consumedWordCount)
        )
        if (forcedCallback == null) Log.i(TAG, "MISS heard='$primary' partial=$isPartial")

        // Unified AUTO handoff: ONLY real phone tasks auto-switch to Gemini 4 Live; ambient chatter is silently ignored.
        if (forcedCallback == null && pendingPrefixRunnable == null) {
            if (!isPartial) {
                cancelUnmatchedFastTrigger()
                if (dispatchUnmatchedToGemini(primary)) return
            } else {
                scheduleUnmatchedFastTrigger(primary)
            }
        }

        if (isPartial && forcedCallback == null) HotPath.arm(applicationContext, execPool)
        notifyUi(force = false)
    }

    private val chainWords = Regex("\\b(then|and|if|otherwise|calculate|after|phir|aur)\\b")
    private val commandVerbs = setOf(
        "open", "go", "set", "search", "play", "turn", "click", "tap", "scroll", "type",
        "send", "call", "find", "show", "take", "close", "check", "read", "calculate",
        "add", "plus", "minus", "multiply", "divide", "sum"
    )

    private fun dispatchCommand(
        text: String,
        isPartial: Boolean,
        candidates: List<String> = listOf(text),
        speechEndNs: Long = SystemClock.elapsedRealtimeNanos()
    ) {
        val rawIndic = WorkflowDisambiguator.normalizePreserveIndic(text)

        // Active disambiguation reply lane: captures even 1-word Hindi/English answers ("Brave", "क्रोम")
        if (WorkflowDisambiguator.isAwaitingReply()) {
            if (rawIndic.length < 2) return
            if (isPartial && rawIndic == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            cancelUnmatchedFastTrigger()
            val replyWaitMs = if (!isPartial) 0L else 450L
            val replyRunnable = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning || liveMicPaused || !WorkflowDisambiguator.isAwaitingReply()) return@Runnable
                if (isPartial) {
                    partialHandled = true
                    listeningNow = false
                    runCatching { recognizer?.cancel() }
                    scheduleRestart(20L)
                }
                if (WorkflowDisambiguator.isCancelReply(rawIndic)) {
                    Log.i(TAG, "DISAMBIG cancelled by user ('$rawIndic')")
                    GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
                } else {
                    Log.i(TAG, "DISAMBIG REPLY -> '$rawIndic'")
                    GeminiLiveVoiceSession.sendDisambiguationReply(rawIndic)
                }
            }
            lastUnmatchedPartialNorm = rawIndic
            unmatchedStableRunnable = replyRunnable
            if (replyWaitMs == 0L) replyRunnable.run() else mainHandler.postDelayed(replyRunnable, replyWaitMs)
            return
        }

        // Active voice-teaching lane: captures step-by-step Hindi/Hinglish/English guidance until user says save/done
        if (WorkflowTeachController.isTeaching()) {
            if (rawIndic.length < 2) return
            if (GeminiLiveVoiceSession.isToolInFlight()) return
            if (isPartial && rawIndic == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            cancelUnmatchedFastTrigger()
            val teachWaitMs = when {
                !isPartial -> 0L
                WorkflowDisambiguator.isIncompletePartial(rawIndic) -> 950L
                else -> 550L
            }
            val teachRunnable = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning || liveMicPaused || !WorkflowTeachController.isTeaching() ||
                    GeminiLiveVoiceSession.isToolInFlight()
                ) return@Runnable
                if (isPartial) {
                    partialHandled = true
                    listeningNow = false
                    runCatching { recognizer?.cancel() }
                    scheduleRestart(20L)
                }
                when {
                    WorkflowTeachController.isCancelPhrase(rawIndic) -> {
                        Log.i(TAG, "TEACH cancelled by user ('$rawIndic')")
                        GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
                    }
                    WorkflowTeachController.isFinishPhrase(rawIndic) -> {
                        Log.i(TAG, "TEACH finish/save -> '$rawIndic'")
                        GeminiLiveVoiceSession.sendTeachFinish()
                    }
                    WorkflowTeachController.isUndoPhrase(rawIndic) -> {
                        Log.i(TAG, "TEACH undo -> '$rawIndic'")
                        GeminiLiveVoiceSession.sendTeachUndo()
                    }
                    else -> {
                        Log.i(TAG, "TEACH STEP -> '$rawIndic'")
                        GeminiLiveVoiceSession.sendTeachStep(rawIndic)
                    }
                }
            }
            lastUnmatchedPartialNorm = rawIndic
            unmatchedStableRunnable = teachRunnable
            if (teachWaitMs == 0L) teachRunnable.run() else mainHandler.postDelayed(teachRunnable, teachWaitMs)
            return
        }

        // Active natural Voice Chat lane ("hello gemini" -> free back-and-forth voice conversation + actions)
        if (WorkflowVoiceChat.isChatActive()) {
            if (rawIndic.length < 2) return
            if (GeminiLiveVoiceSession.isToolInFlight()) return
            if (isPartial && rawIndic == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            cancelUnmatchedFastTrigger()
            val chatWaitMs = when {
                !isPartial -> 0L
                WorkflowDisambiguator.isIncompletePartial(rawIndic) -> 1150L
                else -> 750L
            }
            val chatRunnable = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning || liveMicPaused || !WorkflowVoiceChat.isChatActive() ||
                    GeminiLiveVoiceSession.isToolInFlight()
                ) return@Runnable
                if (isPartial) {
                    partialHandled = true
                    listeningNow = false
                    runCatching { recognizer?.cancel() }
                    scheduleRestart(20L)
                }
                if (WorkflowVoiceChat.isExitPhrase(rawIndic)) {
                    Log.i(TAG, "VOICE-CHAT exited by user ('$rawIndic')")
                    GeminiLiveVoiceSession.endVoiceChat()
                } else {
                    Log.i(TAG, "VOICE-CHAT TURN -> '$rawIndic'")
                    GeminiLiveVoiceSession.sendVoiceChatTurn(rawIndic)
                }
            }
            lastUnmatchedPartialNorm = rawIndic
            unmatchedStableRunnable = chatRunnable
            if (chatWaitMs == 0L) chatRunnable.run() else mainHandler.postDelayed(chatRunnable, chatWaitMs)
            return
        }

        // Wake phrase into natural Voice Chat ("hello gemini", "hey gemini", "suno gemini", etc.)
        if (WorkflowVoiceChat.isWakePhrase(rawIndic)) {
            if (isPartial && rawIndic == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            cancelUnmatchedFastTrigger()
            val wakeWaitMs = when {
                !isPartial -> 0L
                WorkflowDisambiguator.isIncompletePartial(rawIndic) -> 1200L
                else -> 650L
            }
            val wakeRunnable = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning || liveMicPaused || WorkflowVoiceChat.isChatActive()) return@Runnable
                if (isPartial) {
                    partialHandled = true
                    listeningNow = false
                    runCatching { recognizer?.cancel() }
                    scheduleRestart(20L)
                }
                Log.i(TAG, "VOICE-CHAT WAKE -> '$rawIndic'")
                GeminiLiveVoiceSession.startVoiceChat(applicationContext, rawIndic)
            }
            lastUnmatchedPartialNorm = rawIndic
            unmatchedStableRunnable = wakeRunnable
            if (wakeWaitMs == 0L) wakeRunnable.run() else mainHandler.postDelayed(wakeRunnable, wakeWaitMs)
            return
        }

        // Post-task user failure feedback ("galat", "nahi hua", "main sikhata hun") -> launch teach loop for last task
        val recentTask = lastGeminiTaskPhrase
        if (recentTask.isNotBlank() &&
            (SystemClock.elapsedRealtime() - lastGeminiTaskAtMs) < 30_000L &&
            WorkflowTeachController.isUserFailureOrTeachPhrase(rawIndic)
        ) {
            if (isPartial && rawIndic == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            cancelUnmatchedFastTrigger()
            val fbWaitMs = if (!isPartial) 0L else 550L
            val fbRunnable = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning || liveMicPaused || WorkflowTeachController.isTeaching()) return@Runnable
                if (isPartial) {
                    partialHandled = true
                    listeningNow = false
                    runCatching { recognizer?.cancel() }
                    scheduleRestart(20L)
                }
                lastGeminiTaskPhrase = ""
                Log.i(TAG, "TEACH triggered by user feedback '$rawIndic' -> '$recentTask'")
                GeminiLiveVoiceSession.startManualTeachForLastTask(applicationContext, recentTask)
            }
            lastUnmatchedPartialNorm = rawIndic
            unmatchedStableRunnable = fbRunnable
            if (fbWaitMs == 0L) fbRunnable.run() else mainHandler.postDelayed(fbRunnable, fbWaitMs)
            return
        }

        val hasDevanagari = WorkflowDisambiguator.containsDevanagari(rawIndic)
        val words = TwoStepCommands.tokenizeSpoken(text)
        if (words.size < consumedWordCount) consumedWordCount = 0
        val consumedPrefix = if (consumedWordCount > 0) words.take(consumedWordCount).joinToString(" ") else ""
        val segWords = words.drop(consumedWordCount).dropWhile { it == "then" || it == "and" }
        val asciiSeg = segWords.joinToString(" ")
        val seg = if (hasDevanagari) rawIndic else asciiSeg
        val geminiSeg = if (hasDevanagari || (consumedWordCount == 0 && WorkflowDisambiguator.hasPreservedPunctuation(rawIndic))) {
            rawIndic
        } else {
            seg
        }
        if (isPartial && geminiSeg == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
        cancelUnmatchedFastTrigger()
        if (geminiSeg.length < 3) return

        // 0) Hardcoded Brave YouTube "play <song>" rule ALWAYS wins before saved/taught macros or prefs
        val hardPlayPlan = if (!hasDevanagari) {
            LocalChainPlanner.plan(seg)?.takeIf { p ->
                p.mid.isEmpty() && p.head.isNotEmpty() && p.head.any { it.startsWith("Q:brave youtube|") }
            }
        } else null

        // 1) Bare-metal O(1) learned workflows (taught via Gemini or saved in CommandRegistry) — 0ms cloud latency
        val taughtRec = if (hardPlayPlan == null) WorkflowPreferenceStore.matchLocalTaughtO1(rawIndic, seg) else null
        val taughtTpl = if (hardPlayPlan == null && taughtRec == null && !hasDevanagari && segWords.size >= 2) {
            WorkflowPreferenceStore.matchLocalTaughtTemplateO1(segWords)
        } else null
        val multiHit = if (hardPlayPlan == null && taughtRec == null && taughtTpl == null && !hasDevanagari && segWords.isNotEmpty()) {
            TwoStepCommands.matchMultiStepTailO1(voiceIndex, segWords, 0)?.takeIf { it.matchedPhrase == seg }
        } else null
        val tplHit = taughtTpl ?: if (hardPlayPlan == null && taughtRec == null && multiHit == null && !hasDevanagari && segWords.size >= 2) {
            TwoStepCommands.matchTemplateO1(voiceIndex, segWords, 0)
        } else null

        val hasLearnedLocal = taughtRec != null || multiHit != null || tplHit != null
        val chain = !hasDevanagari && chainWords.containsMatchIn(seg)
        val hit = if (hardPlayPlan != null || hasLearnedLocal || hasDevanagari || chain || segWords.isEmpty()) {
            null
        } else {
            TwoStepCommands.matchTailO1(voiceIndex, segWords, 0, false)?.takeIf { it.matchedPhrase == seg }
        }
        val rawPlan = hardPlayPlan ?: if (hasDevanagari || hasLearnedLocal || hit != null) null else LocalChainPlanner.plan(seg)?.takeIf { it.mid.isEmpty() && it.head.isNotEmpty() }
        val needsBrowserDisambig = rawPlan != null &&
            rawPlan.head.any { it.startsWith("U:") && !it.contains('|') } &&
            WorkflowPreferenceStore.get("OPEN_WEBSITE") == null &&
            WorkflowDisambiguator.hasMultipleBrowsersCached(applicationContext)
        val plan = if (needsBrowserDisambig) null else rawPlan
        val appHint = if (consumedWordCount > 0) {
            lastConsumedTwoStep?.item?.let { it.pkgName.ifBlank { it.name } }.orEmpty()
        } else ""
        val rawReflex = if (hasDevanagari || chain || hasLearnedLocal || hit != null || plan != null) null
            else HotDomReflex.matchAction(seg, allowFuzzy = !isPartial, contextAppHint = appHint)
        val needsSearchDisambig = rawReflex is HotDomReflex.ReflexAction.WriteOrSearch &&
            rawReflex.isSearch &&
            rawReflex.appHint.isBlank() &&
            WorkflowPreferenceStore.get("WEB_SEARCH") == null &&
            WorkflowDisambiguator.hasMultipleBrowsersCached(applicationContext)
        val reflex = if (needsSearchDisambig) null else rawReflex
        val typing = reflex is HotDomReflex.ReflexAction.WriteOrSearch || reflex is HotDomReflex.ReflexAction.TypeText
        val isMultiPrefix = hit != null && TwoStepCommands.isMultiStepPrefix(voiceIndex, hit.matchedPhrase)

        val waitMs = when {
            !isPartial -> 0L
            seg.endsWith(" then") || seg.endsWith(" and") -> 950L
            taughtRec != null -> 0L
            multiHit != null -> 0L
            hit != null -> when {
                isMultiPrefix -> 450L
                hit.item.kind == TwoStepKind.ON_OFF -> 0L
                else -> 60L
            }
            reflex != null && !typing -> 60L
            plan != null && plan.head.all { it == "H" || it == "B" } -> 40L
            tplHit != null -> 320L
            plan != null || typing -> 380L
            WorkflowDisambiguator.isIncompletePartial(geminiSeg) -> 1400L
            else -> 900L
        }

        val r = Runnable {
            unmatchedStableRunnable = null
            if (destroyed || !isRunning || liveMicPaused) return@Runnable
            val stop = seg == "stop" || seg == "cancel"
            val hot = hasLearnedLocal || hit != null || plan != null || reflex != null
            val semanticHindi = WorkflowDisambiguator.isHindiOrSemanticCommand(geminiSeg)
            if (!hot && !stop && !semanticHindi && (!seg.contains(' ') ||
                    (seg.substringBefore(' ') !in commandVerbs && !TaskIntentFilter.isLikelyTask(applicationContext, seg)))
            ) return@Runnable
            if (GeminiLearnerService.isSessionActive()) GeminiLearnerService.cancelSession()
            val t0 = SystemClock.elapsedRealtimeNanos()
            when {
                taughtRec != null -> fireSavedMacroHit(taughtRec, rawIndic, words.size, t0, tagLabel = "TAUGHT-O1")
                multiHit != null -> fireSavedMacroHit(multiHit.record, multiHit.matchedPhrase, words.size, t0, tagLabel = "MULTI-O1")
                tplHit != null -> fireTemplateHit(tplHit, seg, words.size, t0)
                hit != null -> fireTwoStepHit(hit, seg, words.size, t0, isPartial, null)
                plan != null -> {
                    consumedWordCount = words.size
                    Log.i(TAG, "HOT-CHAIN '$seg' ${plan.head}")
                    val entersBraveMediaHold = plan.head.any {
                        it.startsWith("Q:brave youtube|") ||
                            (it.startsWith("Q:song|") && WorkflowPreferenceStore.isBraveYoutubeSongPref())
                    }
                    if (entersBraveMediaHold) enterMediaHold("play-rule '$seg'")
                    execPool.execute { kotlinx.coroutines.runBlocking { LocalChainPlanner.execute(plan.head) } }
                }
                reflex != null -> tryFireHotDomReflex(seg, seg, words.size, t0, !isPartial, null, appHint)
                else -> {
                    if (isPartial) {
                        partialHandled = true
                        listeningNow = false
                        runCatching { recognizer?.cancel() }
                        scheduleRestart(20L)
                    }
                    if (!stop) {
                        IntentContextBus.recordVoiceInput(
                            primary = text,
                            candidates = candidates,
                            alreadyExecutedPrefix = consumedPrefix,
                            remainingTail = geminiSeg,
                            appHint = appHint,
                            isPartial = isPartial,
                            speechEndNs = speechEndNs
                        )
                        lastGeminiTaskPhrase = geminiSeg
                        lastGeminiTaskAtMs = SystemClock.elapsedRealtime()
                        Log.i(TAG, "GEMINI TASK '$geminiSeg'")
                        GeminiLearnerService.runTask(applicationContext, geminiSeg)
                    }
                }
            }
        }
        lastUnmatchedPartialNorm = geminiSeg
        unmatchedStableRunnable = r
        if (waitMs == 0L) r.run() else mainHandler.postDelayed(r, waitMs)
    }

    private fun fireSavedMacroHit(
        record: CommandRecord,
        matchedPhrase: String,
        wordsSize: Int,
        tEntryNs: Long,
        tagLabel: String
    ) {
        val key = "multi:${record.id}:${record.triggerName}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
            consumedWordCount = wordsSize
            return
        }
        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = record.triggerName
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        val matchUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        val stepCount = (record.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps?.size ?: 1
        lastExecution = "RUN [$tagLabel ${stepCount}s | match ${matchUs}us] ${record.triggerName}"
        execSeq.incrementAndGet()
        HotPath.noteHit()
        TeachOverlayController.flashFastestTask(record.triggerName, "Local $tagLabel · ${matchUs}us")
        Log.i(TAG, "O(1) $tagLabel [${matchUs}us] -> '${record.triggerName}' via '$matchedPhrase'")
        notifyUi(force = true)

        CommandRouter.dispatchSavedCommandFast(applicationContext, record, matchedPhrase) { ok, detail, ms ->
            val status = if (ok) "OK" else "FAIL"
            lastExecution = "$status [$tagLabel ${ms}ms | match ${matchUs}us] ${record.triggerName} -> $detail"
            execSeq.incrementAndGet()
            notifyUi(force = true)
            if (!ok && !destroyed && isRunning && !GeminiLearnerService.isSessionActive()) {
                Log.i(TAG, "Local $tagLabel '${record.triggerName}' failed ($detail) -> routing to Gemini")
                GeminiLearnerService.runTask(applicationContext, record.triggerName)
            }
        }
    }

    private fun fireTemplateHit(
        hit: OpcodeIrEngine.TemplateMatch,
        primary: String,
        wordsSize: Int,
        tEntryNs: Long
    ) {
        val key = "tpl:${hit.record.id}:${hit.pattern}:${hit.slotValues}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
            consumedWordCount = wordsSize
            return
        }
        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = primary
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        val matchUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        lastExecution = "RUN [TPL ${hit.materializedSteps.size}s | match ${matchUs}us] ${hit.pattern}"
        execSeq.incrementAndGet()
        HotPath.noteHit()
        TeachOverlayController.flashFastestTask(primary, "Local TPL · ${matchUs}us")
        Log.i(TAG, "O(1) TEMPLATE [${matchUs}us] -> '${hit.pattern}' slots=${hit.slotValues}")
        notifyUi(force = true)

        CommandRouter.dispatchTemplateFast(applicationContext, hit, primary) { ok, detail, ms ->
            val status = if (ok) "OK" else "FAIL"
            lastExecution = "$status [TPL ${ms}ms | match ${matchUs}us] ${hit.pattern} -> $detail"
            execSeq.incrementAndGet()
            notifyUi(force = true)
            if (!ok && !destroyed && isRunning && !GeminiLearnerService.isSessionActive()) {
                Log.i(TAG, "Local TPL '${hit.pattern}' failed ($detail) -> routing to Gemini")
                GeminiLearnerService.runTask(applicationContext, primary)
            }
        }
    }

    private fun tryFireHotDomReflex(
        segment: String,
        primary: String,
        wordsSize: Int,
        tEntryNs: Long,
        allowFuzzy: Boolean,
        forcedCallback: ((ForcedExecMetric) -> Unit)?,
        contextAppHint: String = ""
    ): Boolean {
        val action = HotDomReflex.matchAction(segment, allowFuzzy = allowFuzzy, contextAppHint = contextAppHint) ?: return false
        cancelPendingPrefix()
        cancelUnmatchedFastTrigger()

        val (key, cooldownMs, cmdLabel, verb, detailTag) = when (action) {
            is HotDomReflex.ReflexAction.TapDom -> {
                val el = action.match.element
                listOf("hotdom:${el.cx}:${el.cy}:${action.match.query}", DUPLICATE_COOLDOWN_MS, el.shortCode, "TAP", el.codeName)
            }
            is HotDomReflex.ReflexAction.Scroll ->
                listOf("hotnav:scroll:${action.swipeDir}", 360L, action.label, "SCROLL", action.swipeDir)
            is HotDomReflex.ReflexAction.GlobalNav ->
                listOf("hotnav:global:${action.actionId}", 380L, action.label, "NAV", action.label)
            is HotDomReflex.ReflexAction.HardwareControl -> {
                val cd = when (action.op) {
                    SystemOp.VOLUME_UP, SystemOp.VOLUME_DOWN, SystemOp.BRIGHTNESS_UP, SystemOp.BRIGHTNESS_DOWN -> 260L
                    SystemOp.MEDIA_NEXT, SystemOp.MEDIA_PREVIOUS -> 450L
                    else -> 650L
                }
                listOf("hotctrl:${action.op.name}:${action.target}:${action.value}", cd, action.label, "CTRL", action.op.name)
            }
            is HotDomReflex.ReflexAction.ClipboardOp ->
                listOf("hotclip:${action.op}", 550L, action.label, "CLIP", action.op)
            is HotDomReflex.ReflexAction.WriteOrSearch ->
                listOf("hotwrite:${action.appHint}:${action.text}:${action.isSearch}", DUPLICATE_COOLDOWN_MS, action.label, if (action.isSearch) "SEARCH" else "TYPE", action.text)
            is HotDomReflex.ReflexAction.TypeText ->
                listOf("hottype:${action.text}:${action.submit}", DUPLICATE_COOLDOWN_MS, "Type(${action.text.take(18)})", "TYPE", action.text)
            HotDomReflex.ReflexAction.ClearText ->
                listOf("hotclear", 500L, "Clear text", "CLEAR", "clear")
            HotDomReflex.ReflexAction.PressEnter ->
                listOf("hotenter", 450L, "Enter", "KEY", "enter")
            HotDomReflex.ReflexAction.Backspace ->
                listOf("hotbs", 260L, "Backspace", "KEY", "backspace")
        }.let { FiveTuple(it[0] as String, it[1] as Long, it[2] as String, it[3] as String, it[4] as String) }

        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < cooldownMs) {
            consumedWordCount = wordsSize
            return true
        }

        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = primary
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        val cursorSnapshot = consumedWordCount

        val tMatchDoneNs = SystemClock.elapsedRealtimeNanos()
        val matchUs = ((tMatchDoneNs - tEntryNs) / 1000L).coerceAtLeast(1L)

        execPool.execute {
            val tExecStartNs = SystemClock.elapsedRealtimeNanos()
            val queueDelayUs = ((tExecStartNs - tMatchDoneNs) / 1000L).coerceAtLeast(0L)
            val (ok, method) = when (action) {
                is HotDomReflex.ReflexAction.TapDom ->
                    FastAccessibilityActuator.executeDomElementReflex(action.match.element)
                is HotDomReflex.ReflexAction.Scroll ->
                    FastAccessibilityActuator.executeScrollReflex(action.swipeDir, action.label)
                is HotDomReflex.ReflexAction.GlobalNav ->
                    FastAccessibilityActuator.executeGlobalNavReflex(action.actionId, action.label)
                is HotDomReflex.ReflexAction.HardwareControl ->
                    FastAccessibilityActuator.executeHardwareControlReflex(
                        applicationContext, action.op, action.target, action.value, action.label
                    )
                is HotDomReflex.ReflexAction.ClipboardOp ->
                    FastAccessibilityActuator.executeClipboardReflex(action.op, action.label)
                is HotDomReflex.ReflexAction.WriteOrSearch ->
                    FastAccessibilityActuator.executeWriteOrSearchHotCache(
                        applicationContext, action.appHint, action.text, action.isSearch, action.submit
                    )
                is HotDomReflex.ReflexAction.TypeText ->
                    FastAccessibilityActuator.executeTypeTextReflex(action.text, action.submit)
                HotDomReflex.ReflexAction.ClearText ->
                    FastAccessibilityActuator.executeClearTextReflex()
                HotDomReflex.ReflexAction.PressEnter ->
                    FastAccessibilityActuator.executePressEnterReflex()
                HotDomReflex.ReflexAction.Backspace ->
                    FastAccessibilityActuator.executeBackspaceReflex()
            }
            val execMs = ((SystemClock.elapsedRealtimeNanos() - tExecStartNs) / 1_000_000L).coerceAtLeast(1L)
            val totalUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
            val status = if (ok) "OK" else "FAIL"
            lastExecution = "$status [$method, ${execMs}ms | match ${matchUs}us] $cmdLabel"
            Log.i(TAG, "HOT-REFLEX [q=${queueDelayUs}us match=${matchUs}us exec=${execMs}ms total=${totalUs}us] $cmdLabel ($method)")
            execSeq.incrementAndGet()
            notifyUi(force = true)
            forcedCallback?.invoke(
                ForcedExecMetric(
                    inputPhrase = primary,
                    matched = true,
                    matchedPhrase = segment,
                    commandName = cmdLabel,
                    verb = verb,
                    matchUs = matchUs,
                    queueDelayUs = queueDelayUs,
                    execMs = execMs,
                    totalUs = totalUs,
                    method = method,
                    ok = ok,
                    detail = detailTag,
                    cursorAfter = cursorSnapshot
                )
            )
        }
        HotPath.noteHit()
        notifyUi(force = true)
        return true
    }

    private data class FiveTuple(
        val key: String,
        val cooldownMs: Long,
        val cmdLabel: String,
        val verb: String,
        val detailTag: String
    )

    private fun scheduleUnmatchedFastTrigger(rawPhrase: String) {
        val norm = TwoStepCommands.normalizeSpoken(rawPhrase)
        if (norm.length < 3) return
        val words = TwoStepCommands.tokenizeSpoken(rawPhrase)
        if (words.isEmpty()) return

        val isTailAfterTwoStep = consumedWordCount > 0 && words.size > consumedWordCount
        val isFreshUnmatched = consumedWordCount == 0
        if (!isTailAfterTwoStep && !isFreshUnmatched) return

        // If partial text hasn't changed, keep the existing countdown running
        if (norm == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return

        cancelUnmatchedFastTrigger()
        lastUnmatchedPartialNorm = norm

        val tailWords = if (isTailAfterTwoStep) words.drop(consumedWordCount) else words
        val lastWord = tailWords.lastOrNull().orEmpty()
        val firstTailWord = tailWords.firstOrNull().orEmpty()
        val isDangling = danglingQueryWords.contains(lastWord)
        val isQueryPhrase = queryStartVerbs.contains(firstTailWord) ||
            tailWords.any { it == "search" || it == "type" || it == "write" || it == "navigate" }

        val delayMs = when {
            isDangling -> 1600L
            isQueryPhrase -> 850L
            isTailAfterTwoStep -> 550L
            words.size >= 2 -> 550L
            leadingTwoStepVerbs.contains(words[0]) -> 1050L
            else -> 750L
        }

        val capturedRaw = rawPhrase
        val r = Runnable {
            unmatchedStableRunnable = null
            if (destroyed || !isRunning || liveMicPaused || pendingPrefixRunnable != null || GeminiLearnerService.isSessionActive()) {
                return@Runnable
            }
            if (dispatchUnmatchedToGemini(capturedRaw)) {
                partialHandled = true
                listeningNow = false
                runCatching { recognizer?.cancel() }
                if (!liveMicPaused && !GeminiLearnerService.isSessionActive()) {
                    consumedWordCount = 0
                    lastConsumedTwoStep = null
                    scheduleRestart(50L)
                }
            }
        }
        unmatchedStableRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun scheduleGuidedFastTrigger(rawGuidance: String) {
        val norm = TwoStepCommands.normalizeSpoken(rawGuidance)
        if (norm.length < 2) return
        if (norm == lastGuidedPartialNorm && guidedStableRunnable != null) return

        cancelGuidedFastTrigger()
        lastGuidedPartialNorm = norm

        val captured = rawGuidance
        val r = Runnable {
            guidedStableRunnable = null
            if (destroyed || !isRunning || liveMicPaused || !GeminiLearnerService.isSessionActive()) {
                return@Runnable
            }
            partialHandled = true
            listeningNow = false
            consumedWordCount = 0
            runCatching { recognizer?.cancel() }
            if (GeminiLearnerService.isRestLongSessionActive()) {
                GeminiLearnerService.onContinuousRestUtterance(applicationContext, captured)
            } else {
                GeminiLearnerService.onGuidedSpokenText(applicationContext, captured)
            }
            if (!liveMicPaused && !GeminiLiveVoiceSession.ownsAudioMic()) {
                scheduleRestart(50L)
            }
        }
        guidedStableRunnable = r
        mainHandler.postDelayed(r, 520L)
    }

    private fun tryFireTemplateHotCache(
        primary: String,
        words: List<String>,
        startIdx: Int,
        tEntryNs: Long
    ): Boolean {
        val hit = TwoStepCommands.matchTemplateO1(voiceIndex, words, startIdx) ?: return false
        cancelPendingPrefix()
        cancelUnmatchedFastTrigger()
        val key = "tpl:${hit.record.id}:${hit.slotValues}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
            consumedWordCount = words.size
            return true
        }
        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = primary
        lastExecutedTaskAtMs = now
        consumedWordCount = words.size
        val matchUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        lastExecution = "RUN [TPL ${hit.materializedSteps.size}s | match ${matchUs}us] ${hit.pattern}"
        execSeq.incrementAndGet()
        HotPath.noteHit()
        Log.i(TAG, "O(1) TEMPLATE [${matchUs}us] -> '${hit.pattern}' slots=${hit.slotValues}")
        notifyUi(force = true)

        CommandRouter.dispatchTemplateFast(applicationContext, hit, primary) { ok, detail, ms ->
            val status = if (ok) "OK" else "FAIL"
            lastExecution = "$status [TPL ${ms}ms | match ${matchUs}us] ${hit.pattern} -> $detail"
            execSeq.incrementAndGet()
            notifyUi(force = true)
            if (!ok && !destroyed && isRunning && !GeminiLearnerService.isSessionActive()) {
                GeminiLearnerService.startTeachSessionFromUnmatched(
                    ctx = applicationContext,
                    spokenPhrase = primary,
                    preRecordedSteps = CommandRouter.lastCompletedMacroSteps,
                    unmatchedTail = "template failed ($detail)"
                )
            }
        }
        return true
    }

    private fun dispatchUnmatchedToGemini(primary: String): Boolean {
        val tEntryNs = SystemClock.elapsedRealtimeNanos()
        val finalWords = TwoStepCommands.tokenizeSpoken(primary)
        val norm = TwoStepCommands.normalizeSpoken(primary)

        // Option C: Check Parameterized Hot-Cache Templates ($1/$2) first (<0.2ms, 100% offline!)
        if (finalWords.size >= 2 && tryFireTemplateHotCache(primary, finalWords, 0, tEntryNs)) {
            return true
        }

        if (consumedWordCount == 0 && norm.length >= 3) {
            if (tryFireHotDomReflex(primary, primary, finalWords.size, tEntryNs, allowFuzzy = true, forcedCallback = null, contextAppHint = "")) {
                return true
            }
            if (norm.length < 4 || !TaskIntentFilter.isLikelyTask(applicationContext, primary)) {
                Log.i(TAG, "NOISE/CHATTER IGNORED (not a phone task): '$primary'")
                return false
            }
            GeminiLearnerService.startTeachSessionFromUnmatched(applicationContext, primary)
            return true
        }
        if (consumedWordCount > 0 && finalWords.size > consumedWordCount) {
            val tail = finalWords.drop(consumedWordCount).joinToString(" ").trim()
            val ctxApp = lastConsumedTwoStep?.item?.let { it.pkgName.ifBlank { it.name } }.orEmpty()
            if (tail.length >= 3 && tryFireHotDomReflex(tail, primary, finalWords.size, tEntryNs, allowFuzzy = true, forcedCallback = null, contextAppHint = ctxApp)) {
                return true
            }
            if (tail.length >= 3 && (TaskIntentFilter.isLikelyTask(applicationContext, primary) || TaskIntentFilter.isLikelyTask(applicationContext, tail))) {
                val preStep = twoStepMatchToMacroStep(lastConsumedTwoStep)
                val preList = if (preStep != null) listOf(preStep) else emptyList()
                GeminiLearnerService.startTeachSessionFromUnmatched(
                    ctx = applicationContext,
                    spokenPhrase = primary,
                    preRecordedSteps = preList,
                    unmatchedTail = tail
                )
                return true
            }
        }
        return false
    }

    private fun twoStepMatchToMacroStep(match: TwoStepVoiceMatch?): MacroStep? {
        if (match == null) return null
        val item = match.item
        return when (item.category) {
            TwoStepCategory.APP -> if (match.turnOnOrOpen && item.pkgName.isNotBlank()) {
                MacroStep.OpenApp(packageName = item.pkgName, appLabel = item.name)
            } else null
            TwoStepCategory.SETTING -> when (item.id) {
                "flash" -> MacroStep.SystemAction(if (match.turnOnOrOpen) SystemOp.TORCH_ON else SystemOp.TORCH_OFF)
                "wifi" -> MacroStep.SystemAction(if (match.turnOnOrOpen) SystemOp.WIFI_ON else SystemOp.WIFI_OFF)
                "bluetooth" -> MacroStep.SystemAction(if (match.turnOnOrOpen) SystemOp.BT_ON else SystemOp.BT_OFF)
                "mute_media" -> MacroStep.SystemAction(SystemOp.VOLUME_MUTE)
                else -> null
            }
            TwoStepCategory.PANEL -> when (item.id) {
                "panel_notifications" -> if (match.turnOnOrOpen) MacroStep.SystemAction(SystemOp.GLOBAL_NOTIFICATIONS) else null
                "panel_recents" -> if (match.turnOnOrOpen) MacroStep.SystemAction(SystemOp.GLOBAL_RECENTS) else null
                else -> null
            }
        }
    }

    private fun fireTwoStepHit(
        hit: TwoStepVoiceMatch,
        primary: String,
        wordsSize: Int,
        tEntryNs: Long,
        isPartial: Boolean,
        forcedCallback: ((ForcedExecMetric) -> Unit)?
    ) {
        val key = "${hit.item.id}:${hit.turnOnOrOpen}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
            consumedWordCount = wordsSize
            forcedCallback?.invoke(
                ForcedExecMetric(
                    primary, true, hit.matchedPhrase, hit.item.name,
                    if (hit.turnOnOrOpen) "ON/OPEN" else "OFF/CLOSE",
                    ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L),
                    0, 0, 0, "COOLDOWN", false, "skipped by duplicate cooldown", consumedWordCount
                )
            )
            return
        }

        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = hit.matchedPhrase
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        lastConsumedTwoStep = hit
        val cursorSnapshot = consumedWordCount

        val tMatchDoneNs = SystemClock.elapsedRealtimeNanos()
        val matchUs = ((tMatchDoneNs - tEntryNs) / 1000L).coerceAtLeast(1L)
        val verb = if (hit.item.kind == TwoStepKind.ON_OFF) {
            if (hit.turnOnOrOpen) "ON" else "OFF"
        } else {
            if (hit.turnOnOrOpen) "OPEN" else "CLOSE"
        }

        execPool.execute {
            val tExecStartNs = SystemClock.elapsedRealtimeNanos()
            val queueDelayUs = ((tExecStartNs - tMatchDoneNs) / 1000L).coerceAtLeast(0L)
            val res = TwoStepCommands.execute(applicationContext, hit.item, hit.turnOnOrOpen)
            val totalUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
            val status = if (res.ok) "OK" else "FAIL"
            lastExecution = "$status [${res.method}, ${res.latencyMs}ms | match ${matchUs}us] ${hit.item.name} $verb -> ${res.detail}"
            Log.i(TAG, "HOT [q=${queueDelayUs}us match=${matchUs}us exec=${res.latencyMs}ms total=${totalUs}us] ${hit.item.name} $verb")
            execSeq.incrementAndGet()
            notifyUi()
            forcedCallback?.invoke(
                ForcedExecMetric(
                    inputPhrase = primary,
                    matched = true,
                    matchedPhrase = hit.matchedPhrase,
                    commandName = hit.item.name,
                    verb = verb,
                    matchUs = matchUs,
                    queueDelayUs = queueDelayUs,
                    execMs = res.latencyMs,
                    totalUs = totalUs,
                    method = res.method,
                    ok = res.ok,
                    detail = res.detail,
                    cursorAfter = cursorSnapshot
                )
            )
        }
        HotPath.noteHit()
        TeachOverlayController.flashFastestTask("${hit.item.name} $verb", "Saved 2-step · ${matchUs}us")
        Log.i(TAG, "O(1) MATCH [${matchUs}us] -> ${hit.item.name} $verb (heard='${hit.matchedPhrase}', stream kept live)")
        notifyUi(force = true)
        if ((!KEEP_STREAM_LIVE || consumedWordCount >= STREAM_RESET_WORDS) && isPartial && forcedCallback == null && recognizer != null && !destroyed) {
            partialHandled = true
            listeningNow = false
            consumedWordCount = 0
            runCatching { recognizer?.cancel() }
            scheduleRestart(60L)
        }
    }

    private val recListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            lastError = ""
            consumedWordCount = 0
            if (loggedReadyForProfile != profileIdx) {
                loggedReadyForProfile = profileIdx
                Log.i(TAG, "MIC LIVE & READY (${currentProfile().label}) — 0ms continuous stream active")
            }
            notifyUi()
        }

        override fun onBeginningOfSpeech() {
            HotPath.arm(applicationContext, execPool)
        }
        override fun onRmsChanged(rmsdB: Float) {
            VoiceLevelBus.pushRmsDb(rmsdB)
            TeachOverlayController.pushAudioLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            listeningNow = false
        }

        override fun onPartialResults(partialResults: Bundle?) {
            consecutiveSrErrors = 0
            if (partialHandled) return
            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            if (list.isNotEmpty()) handleHypotheses(list, isPartial = true)
        }

        override fun onResults(results: Bundle?) {
            consecutiveSrErrors = 0
            listeningNow = false
            cancelUnmatchedFastTrigger()
            cancelGuidedFastTrigger()
            if (partialHandled || liveMicPaused) return
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!list.isNullOrEmpty()) handleHypotheses(list, isPartial = false)
            consumedWordCount = 0
            lastConsumedTwoStep = null
            if (!liveMicPaused) scheduleRestart(15L)
        }

        override fun onError(error: Int) {
            listeningNow = false
            if (partialHandled) return
            consumedWordCount = 0
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                consecutiveSrErrors = 0
                scheduleRestart(25L)
                return
            }

            val prof = currentProfile()
            consecutiveSrErrors++
            Log.w(TAG, "SpeechRecognizer error=$error (#$consecutiveSrErrors) on ${prof.label}")

            if (error == 12 || error == 13 || error == 14 || consecutiveSrErrors >= 3) {
                if (prof.onDevice && !modelDownloadRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    modelDownloadRequested = true
                    runCatching {
                        recognizer?.triggerModelDownload(buildRecognitionIntent(prof))
                    }
                }
                consecutiveSrErrors = 0
                profileIdx = (profileIdx + 1) % profiles.size
                destroyRecognizer(keepSilence = true)
                scheduleRestart(150L)
                return
            }

            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO) {
                destroyRecognizer(keepSilence = true)
                scheduleRestart(450L)
                return
            }

            lastError = "SR err $error"
            notifyUi()
            destroyRecognizer(keepSilence = true)
            scheduleRestart(800L)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}