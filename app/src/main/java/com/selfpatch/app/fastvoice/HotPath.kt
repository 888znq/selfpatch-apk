package com.selfpatch.app.fastvoice

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Hardwired exec lane for the 2-step voice path.
 * Pre-started URGENT_AUDIO exec thread + spin-arm at speech onset (hand-off ~1us instead of a cold futex wake),
 * adaptive back-off so noise cannot pin a core, best-effort ADPF hint (API 31+) while armed.
 */
internal object HotPath {

    private const val TAG = "FastVoice"
    private const val SPIN_WINDOW_NS = 600_000_000L
    private const val SPIN_MAX_NS = 1_500_000_000L
    private const val COOLDOWN_BASE_NS = 150_000_000L
    private const val COOLDOWN_MAX_NS = 8_000_000_000L
    private const val HINT_TARGET_NS = 4_000_000L
    private const val HINT_REPORT_NS = 12_000_000L
    private const val HINT_REFRESH_NS = 100_000_000L

    @Volatile private var spinning = false
    @Volatile private var spinStartNs = 0L
    @Volatile private var spinDeadlineNs = 0L
    @Volatile private var nextArmNs = 0L
    @Volatile private var missStreak = 0
    @Volatile private var hintDisabled = false
    private var hintSession: Any? = null
    private var hintTid = 0

    /** Single pre-started URGENT_AUDIO exec thread (same ExecutorService contract as before). */
    fun newExecPool(): ThreadPoolExecutor =
        ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>(),
            ThreadFactory { r ->
                Thread({
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    r.run()
                }, "TwoStepVoiceExec").apply {
                    priority = Thread.MAX_PRIORITY
                    isDaemon = true
                }
            }
        ).also { it.prestartAllCoreThreads() }

    /** Speech onset / partial miss: spin the exec thread until a task is queued. O(1) no-op while armed or cooling down. */
    fun arm(appCtx: Context, pool: ThreadPoolExecutor) {
        val now = System.nanoTime()
        if (spinning) {
            spinDeadlineNs = now + SPIN_WINDOW_NS
            return
        }
        if (now - nextArmNs < 0L) return
        spinStartNs = now
        spinDeadlineNs = now + SPIN_WINDOW_NS
        spinning = true
        try {
            pool.execute { spinHold(appCtx, pool) }
        } catch (t: Throwable) {
            spinning = false
        }
    }

    /** A real command was dispatched: lift any back-off. */
    fun noteHit() {
        missStreak = 0
        nextArmNs = 0L
    }

    private fun spinHold(appCtx: Context, pool: ThreadPoolExecutor) {
        val q = pool.queue
        var hit = false
        var lastHintNs = 0L
        try {
            while (true) {
                if (!q.isEmpty()) {
                    hit = true
                    break
                }
                val now = System.nanoTime()
                if (now - spinDeadlineNs >= 0L || now - spinStartNs >= SPIN_MAX_NS) break
                if (now - lastHintNs >= HINT_REFRESH_NS) {
                    lastHintNs = now
                    reportHint(appCtx)
                }
            }
        } finally {
            if (hit) {
                missStreak = 0
                nextArmNs = 0L
            } else {
                val s = (missStreak + 1).coerceAtMost(6)
                missStreak = s
                nextArmNs = System.nanoTime() + (COOLDOWN_BASE_NS shl s).coerceAtMost(COOLDOWN_MAX_NS)
            }
            spinning = false
        }
    }

    private fun reportHint(appCtx: Context) {
        if (hintDisabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val tid = Process.myTid()
            var s = hintSession as? PerformanceHintManager.Session
            if (s == null || hintTid != tid) {
                runCatching { s?.close() }
                s = appCtx.getSystemService(PerformanceHintManager::class.java)
                    ?.createHintSession(intArrayOf(Process.myPid(), tid), HINT_TARGET_NS)
                hintSession = s
                hintTid = tid
                if (s == null) {
                    hintDisabled = true
                    return
                }
                Log.i(TAG, "HOT ADPF hint session armed (main + exec tid=$tid)")
            }
            s?.reportActualWorkDuration(HINT_REPORT_NS)
        } catch (t: Throwable) {
            hintDisabled = true
            hintSession = null
        }
    }
}
