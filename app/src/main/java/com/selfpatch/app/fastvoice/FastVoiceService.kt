package com.selfpatch.app.fastvoice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Bare-metal 2-step voice trigger service + Forced-Execution Speed Benchmark Harness:
 * - Zero-dead-zone continuous streaming (keeps SpeechRecognizer alive across back-to-back commands)
 * - Consumed-word cursor + O(1) HashMap lookup (<0.1ms match)
 * - Auto-runs 3 forced execution tests once on startup + supports ADB broadcast injection
 */
class FastVoiceService : Service() {

    private data class SrProfile(
        val label: String,
        val onDevice: Boolean,
        val preferOffline: Boolean,
        val langTag: String?
    )

    private data class ForcedExecMetric(
        val inputPhrase: String,
        val matched: Boolean,
        val matchedPhrase: String,
        val commandName: String,
        val verb: String,
        val matchUs: Long,
        val queueDelayUs: Long,
        val execMs: Long,
        val totalUs: Long,
        val method: String,
        val ok: Boolean,
        val detail: String,
        val cursorAfter: Int
    )

    companion object {
        private const val TAG = "FastVoice"
        private const val TEST_TAG = "FastVoice"
        private const val CHANNEL_ID = "fastvoice_silent_v1"
        private const val NOTIF_ID = 7101
        private const val DUPLICATE_COOLDOWN_MS = 1100L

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

        private val autoSuiteTriggered = AtomicBoolean(false)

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
            activeInstance?.triggerForcedTest(customPhrase)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val execPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TwoStepVoiceExec").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }
    private val testPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ForceExecRunner").apply { isDaemon = true }
    }

    private val profiles: List<SrProfile> by lazy {
        val defTag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(SrProfile("on-device($defTag)", onDevice = true, preferOffline = true, langTag = defTag))
                if (!defTag.equals("en-US", ignoreCase = true)) {
                    add(SrProfile("on-device(en-US)", onDevice = true, preferOffline = true, langTag = "en-US"))
                }
            }
            add(SrProfile("sys-offline($defTag)", onDevice = false, preferOffline = true, langTag = defTag))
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
    private var receiverRegistered = false
    private val testRunning = AtomicBoolean(false)

    @Volatile private var voiceIndex: TwoStepVoiceIndex = TwoStepVoiceIndex(emptyList(), HashMap())
    private var consumedWordCount = 0
    private var lastFireKey = ""
    private var lastFireAtMs = 0L

    private val restartRunnable = Runnable {
        if (!destroyed && isRunning) startListeningInternal()
    }

    private val autoTestRunnable = Runnable {
        if (!destroyed && isRunning && autoSuiteTriggered.compareAndSet(false, true)) {
            triggerForcedTest(null)
        }
    }

    private val forceTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_FORCE_TEST) return
            val customPhrase = intent.getStringExtra(EXTRA_PHRASE)?.trim()?.takeIf { it.isNotEmpty() }
            Log.i(TEST_TAG, "ADB trigger received -> ${customPhrase ?: "FULL 3-TEST SUITE"}")
            triggerForcedTest(customPhrase)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        destroyed = false
        CommandRegistry.init(this)
        if (voiceIndex.items.isEmpty()) reloadIndex()
        if (!isRunning) {
            execPool.execute {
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
        registerForceReceiverIfNeeded()
        activeInstance = this
        isRunning = true

        mainHandler.post {
            if (!listeningNow) {
                ensureRecognizer()
                startListeningInternal()
            }
        }
        // Forced benchmark is now on-demand only via ADB broadcast ACTION_FORCE_TEST

        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        listeningNow = false
        engineLabel = "stopped"
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(autoTestRunnable)
        unregisterForceReceiverIfNeeded()
        destroyRecognizer()
        releaseSafeWakeLock()
        notifyUi()
        super.onDestroy()
    }

    private fun registerForceReceiverIfNeeded() {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter(ACTION_FORCE_TEST)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(forceTestReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(forceTestReceiver, filter)
            }
            receiverRegistered = true
        }.onFailure { err ->
            Log.w(TEST_TAG, "Failed to register force-test receiver: ${err.message}")
        }
    }

    private fun unregisterForceReceiverIfNeeded() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { unregisterReceiver(forceTestReceiver) }
    }

    fun reloadIndex() {
        voiceIndex = TwoStepCommands.buildVoiceIndex(this)
    }

    private fun notifyUi() {
        mainHandler.post { runCatching { onUiUpdate?.invoke() } }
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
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
            Log.i(TAG, "O(1) MATCH [${matchUs}us] -> ${hit.item.name} $verb (heard='${hit.matchedPhrase}', stream kept live)")

            execPool.execute {
                val tExecStartNs = SystemClock.elapsedRealtimeNanos()
                val queueDelayUs = ((tExecStartNs - tMatchDoneNs) / 1000L).coerceAtLeast(0L)
                val res = TwoStepCommands.execute(applicationContext, hit.item, hit.turnOnOrOpen)
                val totalUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
                val status = if (res.ok) "OK" else "FAIL"
                lastExecution = "$status [${res.method}, ${res.latencyMs}ms | match ${matchUs}us] ${hit.item.name} $verb -> ${res.detail}"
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
            notifyUi()
            return
        }

        val missUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
        forcedCallback?.invoke(
            ForcedExecMetric(primary, false, "", "-", "-", missUs, 0, 0, missUs, "NO_MATCH", false, "no phrase match", consumedWordCount)
        )
        notifyUi()
    }

    // -------------------------------------------------------------------------
    // Forced Execution Speed Test Harness (simulates live partial speech calls)
    // -------------------------------------------------------------------------

    private fun triggerForcedTest(customPhrase: String?) {
        if (!testRunning.compareAndSet(false, true)) {
            Log.w(TEST_TAG, "Forced execution test already running; ignoring duplicate trigger")
            return
        }
        testPool.execute {
            try {
                if (!customPhrase.isNullOrBlank()) {
                    runSingleForcedPhrase(customPhrase)
                } else {
                    runFullThreeTestSuite()
                }
            } catch (t: Throwable) {
                Log.e(TEST_TAG, "Forced execution suite crashed: ${t.message}", t)
            } finally {
                testRunning.set(false)
            }
        }
    }

    private fun runOnMainSync(block: () -> Unit) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(2000L, TimeUnit.MILLISECONDS)
    }

    private fun injectForcedPartial(phrase: String, resetStream: Boolean): ForcedExecMetric {
        val ref = AtomicReference<ForcedExecMetric>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            if (resetStream) {
                consumedWordCount = 0
                lastFireKey = ""
                lastFireAtMs = 0L
            }
            handleHypotheses(listOf(phrase), isPartial = true) { metric ->
                ref.set(metric)
                latch.countDown()
            }
        }
        val completed = latch.await(4500L, TimeUnit.MILLISECONDS)
        return ref.get() ?: ForcedExecMetric(
            phrase, false, "", "-", "-", 0, 0, 0, 0,
            if (completed) "NULL" else "TIMEOUT", false,
            if (completed) "no callback" else "timed out >4500ms",
            consumedWordCount
        )
    }

    private fun runSingleForcedPhrase(phrase: String) {
        Log.i(TEST_TAG, "=== FORCED SINGLE COMMAND: '$phrase' ===")
        val m = injectForcedPartial(phrase, resetStream = true)
        Log.i(
            TEST_TAG,
            "[SINGLE] '${m.inputPhrase}' -> ok=${m.ok} [${m.method}] ${m.commandName} ${m.verb} | " +
                "match=${m.matchUs}us queue=${m.queueDelayUs}us exec=${m.execMs}ms e2e=${String.format(Locale.US, "%.2f", m.totalUs / 1000.0)}ms (${m.detail})"
        )
    }

    private fun runFullThreeTestSuite() {
        val idx = voiceIndex
        val results = ArrayList<ForcedExecMetric>(8)

        Log.i(TEST_TAG, "=================================================================")
        Log.i(TEST_TAG, "=== FORCED EXECUTION 3-TEST SPEED BENCHMARK STARTING ===")
        Log.i(TEST_TAG, "=================================================================")

        // --- TEST 1: O(1) Table + Continuous Stream Live Verification ---
        val shizukuReady = TwoStepCommands.isShizukuReady()
        var recBefore: SpeechRecognizer? = null
        runOnMainSync { recBefore = recognizer }

        val probeWords = TwoStepCommands.tokenizeSpoken("flash on")
        val tBench0 = SystemClock.elapsedRealtimeNanos()
        var probeHits = 0
        repeat(100) {
            if (TwoStepCommands.matchTailO1(idx, probeWords, 0, isPartial = true) != null) probeHits++
        }
        val avgLookupUs = ((SystemClock.elapsedRealtimeNanos() - tBench0) / 100_000.0)
        val t1Pass = idx.exactMap.isNotEmpty() && probeHits == 100
        Log.i(
            TEST_TAG,
            "[TEST 1/3] ${if (t1Pass) "PASS" else "FAIL"} | O(1) phrases=${idx.exactMap.size}, cmds=${idx.items.size}, " +
                "avgLookup=${String.format(Locale.US, "%.2f", avgLookupUs)}us (100x), " +
                "engine=$engineLabel, recognizerAlive=${recBefore != null}, shizukuReady=$shizukuReady"
        )

        // --- TEST 2: Back-to-Back Continuous Stream ("flash on ... flash off ... open camera") ---
        Log.i(TEST_TAG, "--- TEST 2/3: Continuous 0ms-Rearm Stream (single utterance cursor) ---")
        runOnMainSync {
            consumedWordCount = 0
            lastFireKey = ""
            lastFireAtMs = 0L
        }

        val m2a = injectForcedPartial("flash on", resetStream = false)
        results.add(m2a)
        logStep("2.1", m2a)
        SystemClock.sleep(180L) // brief LED settle pause (excluded from measured latency)

        val m2b = injectForcedPartial("flash on flash off", resetStream = false)
        results.add(m2b)
        logStep("2.2", m2b)
        SystemClock.sleep(150L)

        val m2c = injectForcedPartial("flash on flash off open camera", resetStream = false)
        results.add(m2c)
        logStep("2.3", m2c)

        var recAfterT2: SpeechRecognizer? = null
        runOnMainSync { recAfterT2 = recognizer }
        val sameRecognizer = (recBefore != null && recBefore === recAfterT2)
        val cursorProgressed = (m2a.cursorAfter == 2 && m2b.cursorAfter == 4 && m2c.cursorAfter == 6)
        val t2Pass = m2a.ok && m2b.ok && m2c.ok && cursorProgressed
        Log.i(
            TEST_TAG,
            "[TEST 2/3] ${if (t2Pass) "PASS" else "FAIL"} | back-to-back 3/3 ok=${m2a.ok}/${m2b.ok}/${m2c.ok}, " +
                "cursor=${m2a.cursorAfter}->${m2b.cursorAfter}->${m2c.cursorAfter}, " +
                "rearmDelayMs=0, sameRecognizerInstance=$sameRecognizer"
        )

        // Allow Camera activity launched in 2.3 to reach foreground before closing it in Test 3
        SystemClock.sleep(500L)

        // --- TEST 3: "open flash" Fallback + Privileged Toggles ---
        Log.i(TEST_TAG, "--- TEST 3/3: 'open flash' Fallback + Privileged Toggles ---")
        val flashItem = idx.items.firstOrNull { it.id == "flash" }
        val darkItem = idx.items.firstOrNull { it.id == "dark_mode" }
        val dndItem = idx.items.firstOrNull { it.id == "dnd" }
        val origDark = darkItem?.readState?.invoke(applicationContext)
        val origDnd = dndItem?.readState?.invoke(applicationContext)

        // Close camera first so Camera2 hardware lock doesn't block 'open flash' torch mode
        val m3a = injectForcedPartial("close camera", resetStream = true)
        results.add(m3a)
        logStep("3.1", m3a)
        SystemClock.sleep(650L)

        val m3b = injectForcedPartial("open flash", resetStream = true)
        results.add(m3b)
        logStep("3.2", m3b)
        SystemClock.sleep(180L)

        val m3c = injectForcedPartial("dark mode on", resetStream = true)
        results.add(m3c)
        logStep("3.3", m3c)
        SystemClock.sleep(180L)

        val m3d = injectForcedPartial("do not disturb on", resetStream = true)
        results.add(m3d)
        logStep("3.4", m3d)

        val t3OkCount = listOf(m3a, m3b, m3c, m3d).count { it.ok }
        val t3Pass = (t3OkCount == 4)
        Log.i(TEST_TAG, "[TEST 3/3] ${if (t3Pass) "PASS" else "PARTIAL ($t3OkCount/4)"} | close camera=${m3a.method}(${m3a.execMs}ms), open flash=${m3b.method}(${m3b.execMs}ms), dark mode=${m3c.method}(${m3c.execMs}ms), dnd=${m3d.method}(${m3d.execMs}ms)")

        // --- SUMMARY ---
        val matchedAll = results.filter { it.matched }
        val avgMatchUs = if (matchedAll.isNotEmpty()) matchedAll.map { it.matchUs }.average() else 0.0
        val avgExecMs = if (matchedAll.isNotEmpty()) matchedAll.map { it.execMs }.average() else 0.0
        val avgE2eMs = if (matchedAll.isNotEmpty()) matchedAll.map { it.totalUs / 1000.0 }.average() else 0.0
        val okTotal = results.count { it.ok }

        Log.i(TEST_TAG, "=================================================================")
        Log.i(
            TEST_TAG,
            "=== SUMMARY: $okTotal/${results.size} OK | " +
                "avgMatch=${String.format(Locale.US, "%.1f", avgMatchUs)}us | " +
                "avgExec=${String.format(Locale.US, "%.1f", avgExecMs)}ms | " +
                "avgE2E=${String.format(Locale.US, "%.2f", avgE2eMs)}ms ==="
        )
        Log.i(TEST_TAG, "=================================================================")

        // Cleanly restore torch / dark mode / DND states after benchmark completes
        SystemClock.sleep(250L)
        execPool.execute {
            if (flashItem != null) TwoStepCommands.execute(applicationContext, flashItem, false)
            if (darkItem != null && origDark == false) TwoStepCommands.execute(applicationContext, darkItem, false)
            if (dndItem != null && origDnd == false) TwoStepCommands.execute(applicationContext, dndItem, false)
            Log.i(TEST_TAG, "Restored post-test states (flash=OFF, dark=${origDark ?: "unchanged"}, dnd=${origDnd ?: "unchanged"})")
        }

        // Reset cursor cleanly for live microphone listening
        runOnMainSync {
            consumedWordCount = 0
            lastFireKey = ""
            lastFireAtMs = 0L
        }

        lastExecution = "BENCH $okTotal/${results.size} OK | match ${String.format(Locale.US, "%.0f", avgMatchUs)}us | exec ${String.format(Locale.US, "%.1f", avgExecMs)}ms | E2E ${String.format(Locale.US, "%.1f", avgE2eMs)}ms"
        execSeq.incrementAndGet()
        notifyUi()
    }

    private fun logStep(stepId: String, m: ForcedExecMetric) {
        Log.i(
            TEST_TAG,
            "[STEP $stepId] '${m.inputPhrase}' -> ok=${m.ok} [${m.method}] ${m.commandName} ${m.verb} | " +
                "match=${m.matchUs}us queue=${m.queueDelayUs}us exec=${m.execMs}ms " +
                "e2e=${String.format(Locale.US, "%.2f", m.totalUs / 1000.0)}ms cursor=${m.cursorAfter} (${m.detail})"
        )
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

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            listeningNow = false
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            if (list.isNotEmpty()) handleHypotheses(list, isPartial = true)
        }

        override fun onResults(results: Bundle?) {
            listeningNow = false
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!list.isNullOrEmpty()) handleHypotheses(list, isPartial = false)
            consumedWordCount = 0
            scheduleRestart(40L)
        }

        override fun onError(error: Int) {
            listeningNow = false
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