package com.selfpatch.app.fastvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ForcedExecMetric(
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

internal class VoiceBenchmark(
    private val appCtx: Context,
    private val mainHandler: Handler,
    private val execPool: Executor,
    private val getIndex: () -> TwoStepVoiceIndex,
    private val getEngineLabel: () -> String,
    private val getRecognizer: () -> SpeechRecognizer?,
    private val getCursor: () -> Int,
    private val resetStreamState: () -> Unit,
    private val dispatchPartial: (String, (ForcedExecMetric) -> Unit) -> Unit,
    private val onSummary: (String) -> Unit
) {
    companion object {
        private const val TEST_TAG = "FastVoice"
    }

    private val testPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ForceExecRunner").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FastVoiceService.ACTION_FORCE_TEST) return
            val customPhrase = intent.getStringExtra(FastVoiceService.EXTRA_PHRASE)?.trim()?.takeIf { it.isNotEmpty() }
            Log.i(TEST_TAG, "ADB trigger received -> ${customPhrase ?: "FULL 3-TEST SUITE"}")
            trigger(customPhrase)
        }
    }

    fun register(ctx: Context) {
        if (registered) return
        runCatching {
            val filter = IntentFilter(FastVoiceService.ACTION_FORCE_TEST)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
            registered = true
        }.onFailure { err ->
            Log.w(TEST_TAG, "Failed to register force-test receiver: ${err.message}")
        }
    }

    fun unregister(ctx: Context) {
        if (!registered) return
        registered = false
        runCatching { ctx.unregisterReceiver(receiver) }
    }

    fun trigger(customPhrase: String?) {
        if (!running.compareAndSet(false, true)) {
            Log.w(TEST_TAG, "Forced execution test already running; ignoring duplicate trigger")
            return
        }
        testPool.execute {
            try {
                if (!customPhrase.isNullOrBlank()) runSingle(customPhrase)
                else runSuite()
            } catch (t: Throwable) {
                Log.e(TEST_TAG, "Forced execution suite crashed: ${t.message}", t)
            } finally {
                running.set(false)
            }
        }
    }

    private fun runOnMainSync(block: () -> Unit) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            try { block() } finally { latch.countDown() }
        }
        latch.await(2000L, TimeUnit.MILLISECONDS)
    }

    private fun injectPartial(phrase: String, resetStream: Boolean): ForcedExecMetric {
        val ref = AtomicReference<ForcedExecMetric>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            if (resetStream) resetStreamState()
            dispatchPartial(phrase) { metric ->
                ref.set(metric)
                latch.countDown()
            }
        }
        val completed = latch.await(4500L, TimeUnit.MILLISECONDS)
        return ref.get() ?: ForcedExecMetric(
            phrase, false, "", "-", "-", 0, 0, 0, 0,
            if (completed) "NULL" else "TIMEOUT", false,
            if (completed) "no callback" else "timed out >4500ms",
            getCursor()
        )
    }

    private fun runSingle(phrase: String) {
        Log.i(TEST_TAG, "=== FORCED SINGLE COMMAND: '$phrase' ===")
        val m = injectPartial(phrase, resetStream = true)
        Log.i(
            TEST_TAG,
            "[SINGLE] '${m.inputPhrase}' -> ok=${m.ok} [${m.method}] ${m.commandName} ${m.verb} | " +
                "match=${m.matchUs}us queue=${m.queueDelayUs}us exec=${m.execMs}ms e2e=${String.format(Locale.US, "%.2f", m.totalUs / 1000.0)}ms (${m.detail})"
        )
    }

    private fun runSuite() {
        val idx = getIndex()
        val results = ArrayList<ForcedExecMetric>(8)

        Log.i(TEST_TAG, "=================================================================")
        Log.i(TEST_TAG, "=== FORCED EXECUTION 3-TEST SPEED BENCHMARK STARTING ===")
        Log.i(TEST_TAG, "=================================================================")

        val shizukuReady = TwoStepCommands.isShizukuReady()
        var recBefore: SpeechRecognizer? = null
        runOnMainSync { recBefore = getRecognizer() }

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
                "engine=${getEngineLabel()}, recognizerAlive=${recBefore != null}, shizukuReady=$shizukuReady"
        )

        Log.i(TEST_TAG, "--- TEST 2/3: Continuous 0ms-Rearm Stream (single utterance cursor) ---")
        runOnMainSync { resetStreamState() }

        val m2a = injectPartial("flash on", resetStream = false)
        results.add(m2a); logStep("2.1", m2a); SystemClock.sleep(180L)

        val m2b = injectPartial("flash on flash off", resetStream = false)
        results.add(m2b); logStep("2.2", m2b); SystemClock.sleep(150L)

        val m2c = injectPartial("flash on flash off open camera", resetStream = false)
        results.add(m2c); logStep("2.3", m2c)

        var recAfterT2: SpeechRecognizer? = null
        runOnMainSync { recAfterT2 = getRecognizer() }
        val sameRecognizer = (recBefore != null && recBefore === recAfterT2)
        val cursorProgressed = (m2a.cursorAfter == 2 && m2b.cursorAfter == 4 && m2c.cursorAfter == 6)
        val t2Pass = m2a.ok && m2b.ok && m2c.ok && cursorProgressed
        Log.i(
            TEST_TAG,
            "[TEST 2/3] ${if (t2Pass) "PASS" else "FAIL"} | back-to-back 3/3 ok=${m2a.ok}/${m2b.ok}/${m2c.ok}, " +
                "cursor=${m2a.cursorAfter}->${m2b.cursorAfter}->${m2c.cursorAfter}, " +
                "rearmDelayMs=0, sameRecognizerInstance=$sameRecognizer"
        )

        SystemClock.sleep(500L)

        Log.i(TEST_TAG, "--- TEST 3/3: 'open flash' Fallback + Privileged Toggles ---")
        val flashItem = idx.items.firstOrNull { it.id == "flash" }
        val darkItem = idx.items.firstOrNull { it.id == "dark_mode" }
        val dndItem = idx.items.firstOrNull { it.id == "dnd" }
        val origDark = darkItem?.readState?.invoke(appCtx)
        val origDnd = dndItem?.readState?.invoke(appCtx)

        val m3a = injectPartial("close camera", resetStream = true)
        results.add(m3a); logStep("3.1", m3a); SystemClock.sleep(650L)

        val m3b = injectPartial("open flash", resetStream = true)
        results.add(m3b); logStep("3.2", m3b); SystemClock.sleep(180L)

        val m3c = injectPartial("dark mode on", resetStream = true)
        results.add(m3c); logStep("3.3", m3c); SystemClock.sleep(180L)

        val m3d = injectPartial("do not disturb on", resetStream = true)
        results.add(m3d); logStep("3.4", m3d)

        val t3OkCount = listOf(m3a, m3b, m3c, m3d).count { it.ok }
        Log.i(
            TEST_TAG,
            "[TEST 3/3] ${if (t3OkCount == 4) "PASS" else "PARTIAL ($t3OkCount/4)"} | " +
                "close camera=${m3a.method}(${m3a.execMs}ms), open flash=${m3b.method}(${m3b.execMs}ms), " +
                "dark mode=${m3c.method}(${m3c.execMs}ms), dnd=${m3d.method}(${m3d.execMs}ms)"
        )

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

        SystemClock.sleep(250L)
        execPool.execute {
            if (flashItem != null) TwoStepCommands.execute(appCtx, flashItem, false)
            if (darkItem != null && origDark == false) TwoStepCommands.execute(appCtx, darkItem, false)
            if (dndItem != null && origDnd == false) TwoStepCommands.execute(appCtx, dndItem, false)
            Log.i(TEST_TAG, "Restored post-test states (flash=OFF, dark=${origDark ?: "unchanged"}, dnd=${origDnd ?: "unchanged"})")
        }

        runOnMainSync { resetStreamState() }
        onSummary(
            "BENCH $okTotal/${results.size} OK | match ${String.format(Locale.US, "%.0f", avgMatchUs)}us | " +
                "exec ${String.format(Locale.US, "%.1f", avgExecMs)}ms | E2E ${String.format(Locale.US, "%.1f", avgE2eMs)}ms"
        )
    }

    private fun logStep(stepId: String, m: ForcedExecMetric) {
        Log.i(
            TEST_TAG,
            "[STEP $stepId] '${m.inputPhrase}' -> ok=${m.ok} [${m.method}] ${m.commandName} ${m.verb} | " +
                "match=${m.matchUs}us queue=${m.queueDelayUs}us exec=${m.execMs}ms " +
                "e2e=${String.format(Locale.US, "%.2f", m.totalUs / 1000.0)}ms cursor=${m.cursorAfter} (${m.detail})"
        )
    }
}