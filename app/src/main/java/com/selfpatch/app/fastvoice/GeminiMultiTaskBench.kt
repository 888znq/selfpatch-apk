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
    const val EXTRA_SUITE = "suite"

    data class BenchCase(
        val id: String,
        val prompt: String,
        val hardTimeoutMs: Long = 14_000L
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
        val savedPhrase: String = "",
        val geminiMs: Long = 0L,
        val execMs: Long = 0L,
        val settleMs: Long = 0L,
        val hops: Int = 0,
        val replayOk: Boolean = false,
        val replayMs: Long = 0L,
        val replaySteps: Int = 0,
        val domUs: Long = 0L,
        val ocrUs: Long = 0L,
        val telUs: Long = 0L,
        val histUs: Long = 0L,
        val packUs: Long = 0L,
        val wireUs: Long = 0L,
        val ocrFused: Int = 0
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

    /**
     * LONG SUITE: 8 forced multi-task chains, each with 6 or more discrete steps (system keys + app hops + taps).
     *
     * HOW THE TWO MODES WORK (as implemented in this codebase):
     *
     * FASTEST MODE (local, offline, bare metal)
     *  - Spoken text is matched by an O(1) index (TwoStepVoiceMatcher / TwoStepVoiceIndex) against saved commands
     *    held in the RAM Hot Cache (CommandRegistry snapshot). A hit goes straight to CommandRouter, which runs
     *    the saved MacroStep list (OpenApp, TapDom, SystemAction, ...) through FastAccessibilityActuator.
     *  - No network, no model, no screenshot. HotDomReflex also resolves simple on-screen taps/scrolls locally.
     *
     * GEMINI MODE (online, only when Fastest Mode has no match)
     *  - The unknown phrase starts GeminiLearnerService.startTeachSessionFromUnmatched, which sends it over the
     *    already-open hot-standby Gemini Live WebSocket (no connect cost, no pre-scrape). With TEXT_OPCODE_IR_MODE
     *    the model replies with compact opcode programs (O: open app, K: system key, T: tap DOM id, M:, Q: ...)
     *    that are executed immediately against the RAM Hot DOM, hop by hop.
     *  - Every executed step is recorded (recordLiveStep). After the 4 s silent auto-commit (or immediately in
     *    this bench), confirmAndHotInject saves the exact phrase, plus an auto-generalized "$1" template when a
     *    parameter exists, back into the Hot Cache. The SAME phrase next time is a Fastest Mode hit.
     *  - So Gemini is the slow first run (see TTFT in the log); the saved run is the bare-metal run.
     *
     * FORCED RUN: this bench bypasses local matching, suppresses auto-commit, runs the chain through Gemini,
     * then force-saves it when stepsOk > 0. Hot-standby hit, ttft, total, opcodes and saved state are logged
     * under tag GeminiLearner (BENCH / SUMMARY lines).
     *
     * RUN (all 8):  adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --es suite long
     * RUN (one):    adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --es suite long --ei index 6
     * LOGS:         adb logcat -s GeminiLearner
     * RE-RUN SAVED: speak or inject the same phrase afterwards; it should hit Fastest Mode with no Gemini call.
     */
    val LONG_SUITE: List<BenchCase> = listOf(
        BenchCase(
            "L01_SETUP_CHAIN_6",
            "turn on torch then set volume to 40 percent then set brightness to 50 percent then turn on wifi then open settings and open battery",
            32_000L
        ),
        BenchCase(
            "L02_CALC_CHAIN_8",
            "open calculator calculate 12 plus 8 then multiply by 5 then minus 20 then press equals and take a screenshot",
            32_000L
        ),
        BenchCase(
            "L03_CLOCK_TIMER_6",
            "set volume to 30 percent then open clock then open the timer tab then set a one minute timer then start it and go home",
            32_000L
        ),
        BenchCase(
            "L04_CROSS_APP_7",
            "search lofi on youtube then go home then open maps and route from ranchi to jamshedpur then go home then open chrome and search weather in ranchi",
            32_000L
        ),
        BenchCase(
            "L05_SETTINGS_DEEP_7",
            "open settings then open display and turn on dark theme then go back then open sound then go back then open battery and go home",
            32_000L
        ),
        BenchCase(
            "L06_FILES_TOUR_6",
            "open files then open downloads then go back then open the images category then go back and go home",
            32_000L
        ),
        BenchCase(
            "L07_PURE_SYSTEM_6",
            "turn on torch then turn on wifi then set brightness to 20 percent then set volume to 20 percent then take a screenshot then turn off torch",
            32_000L
        ),
        BenchCase(
            "L08_APPS_TOUR_8",
            "open play store and search whatsapp then go home then open gmail and tap compose then go back then open calendar and tap create new event then go home",
            32_000L
        )
    )

    /**
     * REASON SUITE: forced long tasks where Gemini must REASON (arithmetic, reading on-screen values, a conditional,
     * cross-app sequencing) and every execution step is a local opcode. Log lines to read:
     *   LAT g=..           per hop: gemini / exec / settle (GeminiLearner)
     *   PERF <id>          per case split + verdict
     *   BENCH REPLAY       the saved steps re-run locally with ZERO Gemini calls (HotCache)
     *   PERF-TOTAL         whole-suite split
     * RUN: adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --es suite reason
     * ONE: adb shell am broadcast -a com.selfpatch.app.FORCE_GEMINI_BENCH --es suite reason --ei index 0
     */
    val REASON_SUITE: List<BenchCase> = listOf(
        BenchCase(
            "R01_REASON_TIP_SPLIT",
            "open calculator work out fifteen percent tip on 2480 then add the tip to 2480 then divide the total by four then open notes tap new note and type the per person amount followed by the words per person then go home",
            60_000L
        ),
        BenchCase(
            "R02_REASON_BATTERY_IF",
            "turn on wifi then open settings and open battery and read the battery percentage and if it is below fifty percent set brightness to 20 percent otherwise set brightness to 80 percent then go home then set volume to 35 percent",
            60_000L
        ),
        BenchCase(
            "R03_REASON_MEGA_CHAIN",
            "search lofi on youtube then go home then open maps and route from ranchi to jamshedpur then go home then open calculator calculate eighteen percent of 2400 then open notes tap new note and type that result then go home then turn on torch and set volume to 25 percent",
            60_000L
        )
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
                val suiteName = intent.getStringExtra(EXTRA_SUITE)?.trim()?.lowercase().orEmpty()
                val pool = when (suiteName) {
                    "long" -> LONG_SUITE
                    "reason" -> REASON_SUITE
                    else -> SUITE
                }
                when {
                    custom.isNotEmpty() -> runCustomTask(appCtx, custom)
                    idx in pool.indices -> launchCases(appCtx, listOf(pool[idx]))
                    else -> launchCases(appCtx, pool)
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
        GeminiLiveVoiceSession.onBenchPerceptMetrics = null
        GeminiLiveVoiceSession.onBenchToolExecuted = null
        GeminiLiveVoiceSession.onBenchTurnComplete = null
        GeminiLearnerService.suppressAutoCommit = false
        GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
        Log.i(TAG, "BENCH stopped")
    }

    fun runFullSuite(ctx: Context) {
        launchCases(ctx.applicationContext, SUITE)
    }

    /** Last finished run as plain text (also logged as BENCH-REPORT lines and saved to bench_report.txt). */
    @Volatile var lastReport: String = ""
        private set
    @Volatile var onReportReady: ((String) -> Unit)? = null

    fun runReasonSuite(ctx: Context) {
        launchCases(ctx.applicationContext, REASON_SUITE)
    }

    fun runCases(ctx: Context, cases: List<BenchCase>) {
        launchCases(ctx.applicationContext, cases)
    }

    /** Heuristic thresholds: exec <= 100ms/step and hot replay <= 400ms/step (includes OS app-launch) = bare-metal. */
    private fun buildReport(results: List<BenchResult>, summaryLine: String): String {
        val sb = StringBuilder(4096)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        sb.append("==== BENCH REPORT ").append(stamp).append(" ====\n")
        sb.append("device=").append(android.os.Build.MODEL).append(" sdk=").append(android.os.Build.VERSION.SDK_INT)
            .append(" a11y=").append(MyAccessibilityService.isRunning).append('\n')
        sb.append(summaryLine).append("\n\n")

        var allBare = true
        var passCount = 0
        for (r in results) {
            val acc = r.geminiMs + r.execMs + r.settleMs
            val gemPct = if (acc > 0L) r.geminiMs * 100L / acc else 0L
            val execPer = if (r.stepsOk > 0) r.execMs / r.stepsOk else -1L
            val replayPer = if (r.replaySteps > 0) r.replayMs / r.replaySteps else -1L
            val repeats = r.opcodes.zipWithNext().count { it.first.trim().equals(it.second.trim(), ignoreCase = true) }
            val sysUi = r.endPkg.contains("systemui", ignoreCase = true)
            val execBare = execPer in 0L..100L
            val replayBare = r.replayOk && replayPer in 0L..400L

            val issues = ArrayList<String>()
            if (r.timedOut) issues.add("TIMEOUT")
            if (r.stepsOk == 0) issues.add("NO_STEPS")
            if (repeats > 0) issues.add("LOOP x$repeats")
            if (sysUi) issues.add("END_ON_SYSTEMUI")
            if (r.replaySteps > 0 && !r.replayOk) issues.add("REPLAY_FAILED")
            if (!execBare) issues.add("EXEC_SLOW")
            if (r.replaySteps > 0 && r.replayOk && !replayBare) issues.add("REPLAY_SLOW")
            if (!execBare || (r.replaySteps > 0 && !replayBare)) allBare = false
            val pass = issues.isEmpty()
            if (pass) passCount++

            sb.append(if (pass) "[PASS] " else "[FAIL] ").append(r.id).append('\n')
            sb.append("  hops=").append(r.hops).append(" calls=").append(r.toolCalls)
                .append(" steps=").append(r.stepsOk).append(" endPkg=").append(r.endPkg).append('\n')
            sb.append("  gemini=").append(r.geminiMs).append("ms (").append(gemPct).append("%)")
                .append(" exec=").append(r.execMs).append("ms (").append(execPer).append("ms/step)")
                .append(" settle=").append(r.settleMs).append("ms")
                .append(" total=").append(r.totalMs).append("ms ttft=").append(r.ttftToolMs).append("ms\n")
            sb.append("  hotReplay=").append(r.replayMs).append("ms/").append(r.replaySteps)
                .append("steps (").append(replayPer).append("ms/step) ok=").append(r.replayOk)
                .append(" gemini_calls=0 saved=").append(r.savedOk).append('\n')
            sb.append("  percept: dom=").append(r.domUs).append("us ocr=").append(r.ocrUs / 1000L)
                .append("ms(+").append(r.ocrFused).append(") tel=").append(r.telUs)
                .append("us hist=").append(r.histUs).append("us pack=").append(r.packUs)
                .append("us wire=").append(r.wireUs).append("us\n")
            if (issues.isNotEmpty()) sb.append("  issues: ").append(issues.joinToString(", ")).append('\n')
            sb.append("  ops: ").append(r.opcodes.joinToString(" | ").ifBlank { "(none)" }).append("\n\n")
        }

        val sumGem = results.sumOf { it.geminiMs }
        val sumExec = results.sumOf { it.execMs }
        val sumSettle = results.sumOf { it.settleMs }
        val sumReplay = results.sumOf { it.replayMs }
        val sumHops = results.sumOf { it.hops }
        val acc = sumGem + sumExec + sumSettle
        val share = if (acc > 0L) sumGem * 100L / acc else 0L
        sb.append("---- TOTAL ----\n")
        sb.append("cases passed: ").append(passCount).append('/').append(results.size).append('\n')
        sb.append("hops=").append(sumHops).append(" gemini=").append(sumGem).append("ms (").append(share).append("%)")
            .append(" exec=").append(sumExec).append("ms settle=").append(sumSettle).append("ms")
            .append(" hotReplay=").append(sumReplay).append("ms (0 gemini calls)\n")
        sb.append("LOCAL EXECUTION: ")
            .append(if (allBare && results.isNotEmpty()) "BARE-METAL" else "NOT BARE-METAL (see EXEC_SLOW / REPLAY_SLOW above)")
            .append("\nGemini time is the reasoning round-trip only; settle is the UI wait, not compute; exec includes app-launch waits.\n")
        return sb.toString()
    }

    fun runLongSuite(ctx: Context) {
        launchCases(ctx.applicationContext, LONG_SUITE)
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
                    logPerf(res)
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
                val sumGem = results.sumOf { it.geminiMs }
                val sumExec = results.sumOf { it.execMs }
                val sumSettle = results.sumOf { it.settleMs }
                val sumReplay = results.sumOf { it.replayMs }
                val sumHops = results.sumOf { it.hops }
                val sumAcc = sumGem + sumExec + sumSettle
                val gemShare = if (sumAcc > 0L) sumGem * 100L / sumAcc else 0L
                Log.i(
                    TAG,
                    "PERF-TOTAL hops=$sumHops gemini=${sumGem}ms exec=${sumExec}ms settle=${sumSettle}ms " +
                        "geminiShare=${gemShare}% hotReplay=${sumReplay}ms(0 gemini calls)"
                )
                val report = buildReport(results, summaryLine)
                lastReport = report
                report.lines().forEach { Log.i(TAG, "BENCH-REPORT $it") }
                runCatching {
                    java.io.File(appCtx.getExternalFilesDir(null) ?: appCtx.filesDir, "bench_report.txt").writeText(report)
                }
                TeachOverlayController.flashFastestTask("BENCH DONE", summaryLine)
                MyAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                onReportReady?.invoke(report)
            } finally {
                GeminiLiveVoiceSession.onBenchPerceptMetrics = null
                GeminiLiveVoiceSession.onBenchLatency = null
                GeminiLiveVoiceSession.onBenchToolExecuted = null
                GeminiLiveVoiceSession.onBenchTurnComplete = null
                GeminiLearnerService.suppressAutoCommit = false
                running.set(false)
                activeJob = null
            }
        }
    }

    /**
     * Per-case perf split. Heuristic thresholds: exec <= 100ms/step = bare-metal local execution;
     * hot replay <= 400ms/step (includes OS app-launch time) = bare-metal replay.
     * "overhead" = bench idle-settle wait + save, NOT real latency.
     */
    private fun logPerf(r: BenchResult) {
        val accounted = r.geminiMs + r.execMs + r.settleMs
        val overheadMs = (r.totalMs - accounted).coerceAtLeast(0L)
        val geminiPct = if (accounted > 0L) r.geminiMs * 100L / accounted else 0L
        val execPerStep = if (r.stepsOk > 0) r.execMs / r.stepsOk else -1L
        val replayPerStep = if (r.replaySteps > 0) r.replayMs / r.replaySteps else -1L
        val execVerdict = when {
            execPerStep < 0L -> "n/a"
            execPerStep <= 100L -> "BARE-METAL"
            else -> "SLOW"
        }
        val replayVerdict = when {
            r.replaySteps == 0 -> "n/a"
            !r.replayOk -> "REPLAY-FAILED"
            replayPerStep <= 400L -> "BARE-METAL"
            else -> "SLOW"
        }
        Log.i(
            TAG,
            "PERF ${r.id}: hops=${r.hops} steps=${r.stepsOk} gemini=${r.geminiMs}ms exec=${r.execMs}ms " +
                "settle=${r.settleMs}ms benchOverhead=${overheadMs}ms total=${r.totalMs}ms geminiShare=${geminiPct}% " +
                "execPerStep=${execPerStep}ms exec=$execVerdict | hotReplay=${r.replayMs}ms/${r.replaySteps}steps " +
                "perStep=${replayPerStep}ms replay=$replayVerdict (0 gemini calls)"
        )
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
        val gemSum = AtomicLong(0L)
        val execSum = AtomicLong(0L)
        val settleSum = AtomicLong(0L)
        val hopCount = AtomicLong(0L)
        val domUsSum = AtomicLong(0L)
        val ocrUsSum = AtomicLong(0L)
        val telUsSum = AtomicLong(0L)
        val histUsSum = AtomicLong(0L)
        val packUsSum = AtomicLong(0L)
        val wireUsSum = AtomicLong(0L)
        val ocrFusedSum = AtomicLong(0L)
        GeminiLiveVoiceSession.onBenchLatency = { g, e, s ->
            gemSum.addAndGet(g.coerceAtLeast(0L))
            execSum.addAndGet(e.coerceAtLeast(0L))
            settleSum.addAndGet(s.coerceAtLeast(0L))
            hopCount.incrementAndGet()
        }
        GeminiLiveVoiceSession.onBenchPerceptMetrics = { dUs, oUs, tUs, hUs, pUs, wUs, oCnt, _ ->
            domUsSum.addAndGet(dUs.toLong())
            ocrUsSum.addAndGet(oUs.toLong())
            telUsSum.addAndGet(tUs.toLong())
            histUsSum.addAndGet(hUs.toLong())
            packUsSum.addAndGet(pUs.toLong())
            wireUsSum.addAndGet(wUs.toLong())
            ocrFusedSum.addAndGet(oCnt.toLong())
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

        // Wait for multi-hop opcode chain to settle or hit the per-case hard timeout (14s normal, 32s long chains)
        val hardDeadline = tStart + tc.hardTimeoutMs
        var timedOut = true
        while (running.get() && SystemClock.elapsedRealtime() < hardDeadline) {
            val now = SystemClock.elapsedRealtime()
            val turnDone = lastTurnDoneAtMs.get()
            val lastTool = lastToolAtMs.get()
            if (GeminiLiveVoiceSession.benchHold()) {
                delay(80L)
                continue
            }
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
        GeminiLiveVoiceSession.onBenchPerceptMetrics = null
        GeminiLiveVoiceSession.onBenchLatency = null
        GeminiLiveVoiceSession.onBenchToolExecuted = null
        GeminiLiveVoiceSession.onBenchTurnComplete = null

        val recordedSnapshot: List<MacroStep> =
            GeminiLearnerService.activeSession?.recordedSteps.orEmpty().toList()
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

        // Hot replay: re-run the exact saved steps locally (no Gemini, no network) to measure bare-metal speed
        var replayOk = false
        var replayMs = 0L
        var replaySteps = 0
        if (savedOk && recordedSnapshot.isNotEmpty() && running.get()) {
            MyAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            delay(450L)
            val tReplay0 = SystemClock.elapsedRealtime()
            val (rOk, rDone) = FastAccessibilityActuator.executeFastBatch(recordedSnapshot)
            replayMs = (SystemClock.elapsedRealtime() - tReplay0).coerceAtLeast(1L)
            replayOk = rOk
            replaySteps = rDone.size
            Log.i(
                "HotCache",
                "BENCH REPLAY ${tc.id} ok=$rOk steps=$replaySteps/${recordedSnapshot.size} in ${replayMs}ms " +
                    "(local only, 0 gemini calls) fg=${FastAccessibilityActuator.currentForegroundPackage()}"
            )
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
            savedPhrase = savedPhrase,
            geminiMs = gemSum.get(),
            execMs = execSum.get(),
            settleMs = settleSum.get(),
            hops = hopCount.get().toInt(),
            replayOk = replayOk,
            replayMs = replayMs,
            replaySteps = replaySteps,
            domUs = domUsSum.get(),
            ocrUs = ocrUsSum.get(),
            telUs = telUsSum.get(),
            histUs = histUsSum.get(),
            packUs = packUsSum.get(),
            wireUs = wireUsSum.get(),
            ocrFused = ocrFusedSum.get().toInt()
        )
    }
}
