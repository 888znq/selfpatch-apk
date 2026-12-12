package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Forced Gemini Opcode IR Complex Multi-Step Task Benchmark Runner.
 * Runs 20 escalating complex multi-step / cross-app tasks directly against Gemini's hot-standby Opcode IR compiler
 * (bypassing local shortcuts and suppressing auto-save) and logs exact TTFT, opcodes, and totals.
 *
 * Trigger via dashboard BENCH button or ADB:
 *   adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH
 *   adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --ei index 1
 *   adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --es task "open calculator calculate 75 plus 25 equals"
 */
object GeminiMultiTaskBench {

    private const val TAG = "GeminiLearner"
    const val ACTION_FORCE_BENCH = "com.selfpatch.app.FORCE_GEMINI_BENCH"
    const val EXTRA_INDEX = "index"
    const val EXTRA_TASK = "task"

    data class BenchCase(
        val id: String,
        val prompt: String
    )

    data class BenchResult(
        val id: String,
        val prompt: String,
        val hotWsHit: Boolean,
        val ttftToolMs: Long,
        val totalMs: Long,
        val toolCalls: Int,
        val stepsOk: Int,
        val opcodes: List<String>,
        val endPkg: String,
        val timedOut: Boolean,
        val savedOk: Boolean = false,
        val saveMs: Long = 0L,
        val savedPhrase: String = ""
    )

    val SUITE: List<BenchCase> = listOf(
        BenchCase("T01_SETTINGS_BATTERY_USAGE", "open settings then open battery and then battery usage"),
        BenchCase("T02_CALC_CHAIN", "open calculator and calculate 75 plus 25 then multiply by 4 and press equals"),
        BenchCase("T03_GMAIL_COMPOSE", "open gmail tap compose and type subject test run"),
        BenchCase("T04_BRAVE_GITHUB", "open brave open a new tab and go to github.com"),
        BenchCase("T05_SETTINGS_ABOUT", "open settings scroll down and open about phone"),
        BenchCase("T06_MAPS_ROUTE", "open maps and route from ranchi to chaibasa"),
        BenchCase("T07_SETTINGS_DARK", "open settings open display and turn on dark theme"),
        BenchCase("T08_CLOCK_TIMER", "open clock open the timer tab and start a five minute timer"),
        BenchCase("T09_YOUTUBE_PLAY", "open youtube search lofi hip hop and play the first video"),
        BenchCase("T10_CAMERA_SHUTTER", "open camera and click a picture"),
        BenchCase("T11_TORCH_WIFI_SETTINGS", "turn on torch then open settings and open wifi settings"),
        BenchCase("T12_YTMUSIC_SEARCH", "open youtube music and search arijit singh songs"),
        BenchCase("T13_PLAYSTORE_SEARCH", "open play store and search whatsapp"),
        BenchCase("T14_CHROME_SEARCH", "open chrome and search weather in ranchi"),
        BenchCase("T15_CONTACTS_OPEN", "open contacts and open the first contact"),
        BenchCase("T16_CALENDAR_NEW", "open calendar and tap create new event"),
        BenchCase("T17_VOLUME_BRIGHT_CLOCK", "set volume to 50 percent and brightness to 30 percent then open clock"),
        BenchCase("T18_QS_WIFI_SHOT", "open quick settings turn on wifi and take a screenshot"),
        BenchCase("T19_FILES_DOWNLOADS", "open files and open the downloads folder"),
        BenchCase("T20_CROSS_YT_MAPS", "search lofi on youtube then open maps and route from ranchi to jamshedpur")
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private var activeJob: Job? = null
    private var receiver: BroadcastReceiver? = null

    fun isRunning(): Boolean = running.get()

    fun registerReceiver(ctx: Context) {
        if (receiver != null) return
        val appCtx = ctx.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_FORCE_BENCH) return
                val custom = intent.getStringExtra(EXTRA_TASK)?.trim().orEmpty()
                val idx = intent.getIntExtra(EXTRA_INDEX, -1)
                when {
                    custom.isNotEmpty() -> runCustomTask(appCtx, custom)
                    idx in SUITE.indices -> runSingleByIndex(appCtx, idx)
                    else -> runFullSuite(appCtx)
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(appCtx, r, IntentFilter(ACTION_FORCE_BENCH), ContextCompat.RECEIVER_EXPORTED)
            receiver = r
            Log.i(TAG, "BENCH receiver armed ($ACTION_FORCE_BENCH, ${SUITE.size} tasks)")
        }.onFailure { Log.w(TAG, "BENCH receiver register failed: ${it.message}") }
    }

    fun unregisterReceiver(ctx: Context) {
        val r = receiver ?: return
        receiver = null
        runCatching { ctx.applicationContext.unregisterReceiver(r) }
    }

    fun stop() {
        running.set(false)
        activeJob?.cancel()
        activeJob = null
        GeminiLiveVoiceSession.onBenchToolExecuted = null
        GeminiLiveVoiceSession.onBenchTurnComplete = null
        GeminiLearnerService.suppressAutoCommit = false
        GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
        Log.i(TAG, "BENCH stopped")
    }

    fun runFullSuite(ctx: Context) {
        launchCases(ctx.applicationContext, SUITE)
    }

    fun runSingleByIndex(ctx: Context, index: Int) {
        val c = SUITE.getOrNull(index) ?: return
        launchCases(ctx.applicationContext, listOf(c))
    }

    fun runCustomTask(ctx: Context, prompt: String) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        launchCases(ctx.applicationContext, listOf(BenchCase("T_CUSTOM", clean)))
    }

    private fun launchCases(appCtx: Context, cases: List<BenchCase>) {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "BENCH already running — ignoring duplicate trigger")
            return
        }
        activeJob = scope.launch {
            val results = ArrayList<BenchResult>(cases.size)
            GeminiLearnerService.suppressAutoCommit = true
            try {
                CommandRegistry.init(appCtx)
                Log.i(TAG, "=== GEMINI MULTI-TASK BENCH START (${cases.size} tasks) ===")
                for ((idx, tc) in cases.withIndex()) {
                    if (!running.get()) break
                    val res = executeOneCase(appCtx, idx + 1, cases.size, tc)
                    results.add(res)
                    val opsJoined = res.opcodes.joinToString(" | ").ifBlank { "(none)" }
                    Log.i(
                        TAG,
                        "BENCH [${idx + 1}/${cases.size}] ${res.id} | hotWS=${res.hotWsHit} " +
                            "ttftTool=${res.ttftToolMs}ms total=${res.totalMs}ms calls=${res.toolCalls} " +
                            "stepsOk=${res.stepsOk} saved=${res.savedOk} saveMs=${res.saveMs}ms " +
                            "timeout=${res.timedOut} endPkg=${res.endPkg} ops=[$opsJoined]"
                    )
                    delay(1500L)
                }

                Log.i(TAG, "=== GEMINI MULTI-TASK BENCH SUMMARY (${results.size}/${cases.size}) ===")
                for (r in results) {
                    val opsJoined = r.opcodes.joinToString(" | ").ifBlank { "(none)" }
                    Log.i(
                        TAG,
                        "SUMMARY ${r.id}: hotWS=${r.hotWsHit} ttft=${r.ttftToolMs}ms total=${r.totalMs}ms " +
                            "calls=${r.toolCalls} steps=${r.stepsOk} saved=${r.savedOk}(${r.saveMs}ms) " +
                            "endPkg=${r.endPkg} ops=[$opsJoined]"
                    )
                }
                val okCount = results.count { it.stepsOk > 0 }
                val savedCount = results.count { it.savedOk }
                val avgTtft = results.filter { it.ttftToolMs > 0L }.map { it.ttftToolMs }.average().let {
                    if (it.isNaN()) 0L else it.toLong()
                }
                val ttfts = results.filter { it.ttftToolMs > 0L }.map { it.ttftToolMs }.sorted()
                val p50 = if (ttfts.isEmpty()) 0L else ttfts[ttfts.size / 2]
                val p95 = if (ttfts.isEmpty()) 0L else ttfts[((ttfts.size * 95) / 100).coerceAtMost(ttfts.size - 1)]
                val avgTotal = if (results.isEmpty()) 0L else results.map { it.totalMs }.average().toLong()
                val timeouts = results.count { it.timedOut }
                val summaryLine = "$okCount/${results.size} ran · $savedCount saved · avgTTFT=${avgTtft}ms " +
                    "p50=${p50}ms p95=${p95}ms avgTotal=${avgTotal}ms timeouts=$timeouts"
                Log.i(TAG, "=== BENCH DONE: $summaryLine ===")
                TeachOverlayController.flashFastestTask("BENCH DONE", summaryLine)
                MyAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            } finally {
                GeminiLiveVoiceSession.onBenchToolExecuted = null
                GeminiLiveVoiceSession.onBenchTurnComplete = null
                GeminiLearnerService.suppressAutoCommit = false
                running.set(false)
                activeJob = null
            }
        }
    }

    private suspend fun executeOneCase(
        appCtx: Context,
        ordinal: Int,
        total: Int,
        tc: BenchCase
    ): BenchResult {
        // 0) Turn fence: detach callbacks, bump epoch, drain stray in-flight turns from the previous task
        GeminiLiveVoiceSession.onBenchToolExecuted = null
        GeminiLiveVoiceSession.onBenchTurnComplete = null
        GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
        GeminiLiveVoiceSession.bumpTurnGen()
        GeminiLiveVoiceSession.awaitQuiet(quietMs = 380L, maxMs = 1800L)

        // 1) Reset to Home screen & warm RAM Hot DOM for clean baseline
        MyAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        delay(300L)
        FastAccessibilityActuator.scrapeFullDom(maxElements = 70, publishToOverlay = false)

        // Ensure standby WS had a brief moment if freshly booted
        if (!GeminiLiveVoiceSession.inStandby || !GeminiLiveVoiceSession.isConnected) {
            GeminiLearnerService.preWarmHotStandby(appCtx)
            val warmDeadline = SystemClock.elapsedRealtime() + 2500L
            while (SystemClock.elapsedRealtime() < warmDeadline &&
                !(GeminiLiveVoiceSession.inStandby && GeminiLiveVoiceSession.isConnected)
            ) {
                delay(60L)
            }
        }

        val hotWs = GeminiLiveVoiceSession.inStandby && GeminiLiveVoiceSession.isConnected
        val opcodes = CopyOnWriteArrayList<String>()
        val firstToolMs = AtomicLong(-1L)
        val lastToolAtMs = AtomicLong(0L)
        val lastTurnDoneAtMs = AtomicLong(0L)
        val lastWasOpen = AtomicBoolean(false)
        var toolCount = 0
        var totalStepsOk = 0

        GeminiLiveVoiceSession.onBenchToolExecuted = { ops, stepsOk, _, elapsedFromTxMs ->
            toolCount++
            totalStepsOk += stepsOk
            opcodes.add(ops)
            firstToolMs.compareAndSet(-1L, elapsedFromTxMs)
            lastToolAtMs.set(SystemClock.elapsedRealtime())
            lastWasOpen.set(ops.trimEnd().split(';').lastOrNull()?.trim()?.startsWith("O:", ignoreCase = true) == true)
        }
        GeminiLiveVoiceSession.onBenchTurnComplete = { _ ->
            lastTurnDoneAtMs.set(SystemClock.elapsedRealtime())
        }

        Log.i(TAG, "BENCH RUN [$ordinal/$total] ${tc.id} -> \"${tc.prompt}\" (hotWS=$hotWs)")
        TeachOverlayController.flashGeminiPerforming("BENCH $ordinal/$total", tc.prompt.take(32))

        val tStart = SystemClock.elapsedRealtime()
        val started = GeminiLearnerService.startForcedBenchmarkTask(appCtx, tc.prompt)
        if (!started) {
            GeminiLiveVoiceSession.onBenchToolExecuted = null
            GeminiLiveVoiceSession.onBenchTurnComplete = null
            return BenchResult(tc.id, tc.prompt, hotWs, -1L, 0L, 0, 0, emptyList(), "not_started", true)
        }

        // Wait for multi-hop opcode chain to settle or hit 14s hard timeout (complex 3-4 hop tasks)
        val hardDeadline = tStart + 14_000L
        var timedOut = true
        while (running.get() && SystemClock.elapsedRealtime() < hardDeadline) {
            val now = SystemClock.elapsedRealtime()
            val turnDone = lastTurnDoneAtMs.get()
            val lastTool = lastToolAtMs.get()
            // After an O: hop the next hop needs a fresh-DOM round trip -> longer settle window
            val settleMs = if (lastWasOpen.get()) 1900L else 1300L
            if (turnDone > 0L && toolCount > 0 && (now - turnDone) >= settleMs && (now - lastTool) >= settleMs) {
                timedOut = false
                break
            }
            // Zero-tool miss only after a 3.6s first-turn grace window
            if (toolCount == 0 && turnDone > 0L && (now - tStart) >= 3600L && (now - turnDone) >= 2200L) {
                timedOut = false
                break
            }
            delay(80L)
        }

        val totalMs = (SystemClock.elapsedRealtime() - tStart).coerceAtLeast(1L)
        val endPkg = FastAccessibilityActuator.currentForegroundPackage()
        GeminiLiveVoiceSession.onBenchToolExecuted = null
        GeminiLiveVoiceSession.onBenchTurnComplete = null

        var savedOk = false
        var saveMs = 0L
        var savedPhrase = ""
        if (totalStepsOk > 0) {
            val tSave0 = SystemClock.elapsedRealtime()
            val savedRec = GeminiLearnerService.confirmAndHotInject(
                overrideTriggerName = tc.prompt,
                stopLive = true,
                speakFeedback = false,
                keepLongSessionOpen = false,
                trackForRollback = false
            )
            saveMs = (SystemClock.elapsedRealtime() - tSave0).coerceAtLeast(1L)
            if (savedRec != null) {
                savedOk = true
                savedPhrase = savedRec.triggerName
                Log.i(TAG, "BENCH SAVE_OK ${tc.id} -> '${savedRec.triggerName}' (${totalStepsOk} steps) in ${saveMs}ms")
            } else {
                Log.w(TAG, "BENCH SAVE_FAIL ${tc.id} -> confirmAndHotInject returned null")
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
            }
        } else {
            Log.w(TAG, "BENCH SAVE_SKIP ${tc.id} -> 0 steps recorded")
            GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
        }

        return BenchResult(
            id = tc.id,
            prompt = tc.prompt,
            hotWsHit = hotWs,
            ttftToolMs = firstToolMs.get(),
            totalMs = totalMs,
            toolCalls = toolCount,
            stepsOk = totalStepsOk,
            opcodes = opcodes.toList(),
            endPkg = endPkg,
            timedOut = timedOut,
            savedOk = savedOk,
            saveMs = saveMs,
            savedPhrase = savedPhrase
        )
    }
}
