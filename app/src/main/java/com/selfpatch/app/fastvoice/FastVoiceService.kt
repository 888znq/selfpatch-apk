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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.selfpatch.app.MainActivity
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
        private const val CHANNEL_ID = "fastvoice_silent_v1"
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
            // Old fast build (v175) used the system recognizer with PREFER_OFFLINE (Soda): lowest partial latency. Keep it first.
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
    private var modelDownloadRequested = false
    private var loggedReadyForProfile = -1

    private var wakeLock: PowerManager.WakeLock? = null
    private var recognizer: SpeechRecognizer? = null
    private var listeningNow = false
    private var destroyed = false
    private var benchmark: VoiceBenchmark? = null
    private var cnn: Tier0CnnListener? = null
    private val registryListener: () -> Unit = { applyEngineMode() }

    @Volatile private var voiceIndex: TwoStepVoiceIndex = TwoStepVoiceIndex(emptyList(), HashMap())
    private var consumedWordCount = 0
    @Volatile private var partialHandled = false
    private var lastFireKey = ""
    private var lastFireAtMs = 0L
    private var lastUiNotifyAtMs = 0L

    private val restartRunnable = Runnable {
        if (!destroyed && isRunning && cnn?.isRunning != true) startListeningInternal()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        destroyed = false
        val firstStart = !isRunning
        warmPool.execute {
            CommandRegistry.init(this)
            if (voiceIndex.items.isEmpty()) reloadIndex()
            mainHandler.post { applyEngineMode() }
            if (firstStart) {
                val warmed = runCatching { TwoStepCommands.warmShizuku() }.getOrDefault(false)
                Log.i(TAG, "Persistent Shizuku pre-warm -> $warmed")
            }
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
        ensureBenchmark().register(this)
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
        cnn?.stop()
        cnn = null
        mainHandler.removeCallbacks(restartRunnable)
        benchmark?.unregister(this)
        destroyRecognizer()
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
    }

    private fun notifyUi(force: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastUiNotifyAtMs < 140L) return
        lastUiNotifyAtMs = now
        mainHandler.post { runCatching { onUiUpdate?.invoke() } }
    }

    /**
     * Tier-0 CNN (AudioRecord -> VAD -> embedding -> HotCache -> CommandRouter) owns the mic whenever any
     * recorded spell vectors exist (~90-130ms). Otherwise the SpeechRecognizer 2-step engine runs as fallback.
     * Only one engine holds the mic at a time to avoid concurrent-capture silencing.
     */
    private fun applyEngineMode() {
        if (destroyed || !isRunning) return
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
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "FastVoice Engine", NotificationManager.IMPORTANCE_MIN).apply {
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
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("2-Step Voice")
            .setContentText("Bare-metal listener active")
            .setOngoing(true)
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

    private fun destroyRecognizer() {
        val r = recognizer
        recognizer = null
        if (r != null) {
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
    }

    private fun startListeningInternal() {
        if (destroyed || !isRunning) return
        ensureRecognizer()
        val r = recognizer ?: return
        val prof = currentProfile()
        consumedWordCount = 0
        partialHandled = false

        runCatching {
            listeningNow = true
            r.startListening(buildRecognitionIntent(prof))
        }.onFailure { err ->
            listeningNow = false
            lastError = "startListening err: ${err.message}"
            Log.w(TAG, lastError)
            destroyRecognizer()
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
        lastHeard = primary

        val idx = voiceIndex
        for (phrase in candidates) {
            val words = TwoStepCommands.tokenizeSpoken(phrase)
            if (words.isEmpty()) continue
            if (words.size < consumedWordCount) consumedWordCount = 0

            val hit = TwoStepCommands.matchTailO1(idx, words, consumedWordCount, isPartial = isPartial) ?: continue
            val key = "${hit.item.id}:${hit.turnOnOrOpen}"
            val now = SystemClock.elapsedRealtime()
            if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
                consumedWordCount = words.size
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
            consumedWordCount = words.size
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
            Log.i(TAG, "O(1) MATCH [${matchUs}us] -> ${hit.item.name} $verb (heard='${hit.matchedPhrase}', stream kept live)")
            notifyUi(force = true)
            if ((!KEEP_STREAM_LIVE || consumedWordCount >= STREAM_RESET_WORDS) && isPartial && forcedCallback == null && recognizer != null && !destroyed) {
                // Old v175 fast-path: cancel on first partial hit and re-arm a fresh one-shot session immediately.
                partialHandled = true
                listeningNow = false
                consumedWordCount = 0
                runCatching { recognizer?.cancel() }
                scheduleRestart(60L)
            }
            return
        }

        val missUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        forcedCallback?.invoke(
            ForcedExecMetric(primary, false, "", "-", "-", missUs, 0, 0, missUs, "NO_MATCH", false, "no phrase match", consumedWordCount)
        )
        if (forcedCallback == null) Log.i(TAG, "MISS heard='$primary' partial=$isPartial")
        if (isPartial && forcedCallback == null) HotPath.arm(applicationContext, execPool)
        notifyUi(force = false)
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
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            listeningNow = false
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (partialHandled) return
            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            if (list.isNotEmpty()) handleHypotheses(list, isPartial = true)
        }

        override fun onResults(results: Bundle?) {
            listeningNow = false
            if (partialHandled) return
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!list.isNullOrEmpty()) handleHypotheses(list, isPartial = false)
            consumedWordCount = 0
            scheduleRestart(40L)
        }

        override fun onError(error: Int) {
            listeningNow = false
            if (partialHandled) return
            consumedWordCount = 0
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                scheduleRestart(60L)
                return
            }

            val prof = currentProfile()
            Log.w(TAG, "SpeechRecognizer error=$error on ${prof.label}")

            if (error == 12 || error == 13 || error == 14) {
                if (prof.onDevice && !modelDownloadRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    modelDownloadRequested = true
                    runCatching {
                        recognizer?.triggerModelDownload(buildRecognitionIntent(prof))
                    }
                }
                if (profileIdx < profiles.lastIndex) {
                    profileIdx++
                    destroyRecognizer()
                    scheduleRestart(150L)
                    return
                }
            }

            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO) {
                destroyRecognizer()
                scheduleRestart(450L)
                return
            }

            lastError = "SR err $error"
            notifyUi()
            destroyRecognizer()
            scheduleRestart(800L)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}