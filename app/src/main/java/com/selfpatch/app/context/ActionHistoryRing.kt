package com.selfpatch.app.context

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

/**
 * LAYER 4: Pre-Allocated 24-Slot Circular Action History Ring Buffer + Anti-Loop Diagnostics.
 * Zero steady-state heap allocations on write; deterministic <10us stuck-tap detection.
 */
object ActionHistoryRing {

    const val CAPACITY = 24
    const val RES_OK = 0
    const val RES_NODE_NOT_FOUND = 1
    const val RES_GESTURE_CANCELLED = 2
    const val RES_NO_UI_DELTA = 3
    const val RES_TIMEOUT = 4
    const val RES_SHIZUKU_FAIL = 5
    const val RES_FAILED = 6

    class Slot {
        var seqId: Int = 0
        var tsMs: Long = 0L
        var turnGen: Long = -1L
        var opcode: String = ""
        var label: String = ""
        var tx: Int = -1
        var ty: Int = -1
        var pkgBefore: String = ""
        var pkgAfter: String = ""
        var domHashBefore: Long = 0L
        var domHashAfter: Long = 0L
        var execUs: Int = 0
        var resultCode: Int = RES_OK
        var uiChanged: Boolean = false
    }

    private val ring = Array(CAPACITY) { Slot() }
    private val seqCounter = AtomicInteger(0)
    private var writeCursor = 0
    private var count = 0
    private val lock = Any()

    fun record(
        turnGen: Long,
        opcode: String,
        label: String,
        tx: Int,
        ty: Int,
        pkgBefore: String,
        pkgAfter: String,
        domHashBefore: Long,
        domHashAfter: Long,
        execUs: Int,
        ok: Boolean,
        resultCode: Int = if (ok) RES_OK else RES_FAILED
    ) {
        val uiChanged = (domHashBefore != 0L && domHashAfter != 0L && domHashBefore != domHashAfter) ||
            (pkgBefore.isNotEmpty() && pkgAfter.isNotEmpty() && pkgBefore != pkgAfter)
        val effCode = if (ok && !uiChanged && (opcode.startsWith("T:") || opcode.startsWith("C:") || opcode.startsWith("E:"))) {
            RES_NO_UI_DELTA
        } else {
            resultCode
        }
        val seq = seqCounter.incrementAndGet()
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val s = ring[writeCursor]
            s.seqId = seq
            s.tsMs = now
            s.turnGen = turnGen
            s.opcode = opcode.take(40)
            s.label = label.take(28)
            s.tx = tx
            s.ty = ty
            s.pkgBefore = pkgBefore.take(48)
            s.pkgAfter = pkgAfter.take(48)
            s.domHashBefore = domHashBefore
            s.domHashAfter = domHashAfter
            s.execUs = execUs.coerceAtLeast(1)
            s.resultCode = effCode
            s.uiChanged = uiChanged
            writeCursor = (writeCursor + 1) % CAPACITY
            if (count < CAPACITY) count++
        }
    }

    fun copyRecentForTurn(turnGen: Long, maxItems: Int = 6, out: MutableList<Slot>): Int {
        out.clear()
        val t0 = SystemClock.elapsedRealtimeNanos()
        synchronized(lock) {
            var idx = (writeCursor - 1 + CAPACITY) % CAPACITY
            var scanned = 0
            while (scanned < count && out.size < maxItems) {
                val s = ring[idx]
                if (turnGen < 0L || s.turnGen == turnGen) {
                    out.add(s)
                }
                idx = (idx - 1 + CAPACITY) % CAPACITY
                scanned++
            }
        }
        out.reverse()
        return ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).toInt().coerceAtLeast(1)
    }

    fun lastActionFailedOrNoDelta(turnGen: Long): Boolean {
        synchronized(lock) {
            if (count == 0) return false
            val s = ring[(writeCursor - 1 + CAPACITY) % CAPACITY]
            if (turnGen >= 0L && s.turnGen != turnGen) return false
            return s.resultCode != RES_OK
        }
    }

    /**
     * <10us deterministic anti-loop detector: checks if recent actions on this turn
     * stalled on the exact same DOM hash, failed, or repeated OpenApp on the active package.
     */
    fun detectLoopWarning(turnGen: Long, currentDomHash: Long, currentPkg: String = ""): String {
        synchronized(lock) {
            if (count == 0) return ""
            val latest = ring[(writeCursor - 1 + CAPACITY) % CAPACITY]
            if (turnGen >= 0L && latest.turnGen != turnGen) return ""

            if (latest.resultCode == RES_FAILED || latest.resultCode == RES_NODE_NOT_FOUND) {
                return "PREV_FAIL:${latest.opcode}(${latest.label})->TRY_ALT_OR_SCROLL_OR_OCR"
            }

            if (latest.opcode.startsWith("Open ", ignoreCase = true) || latest.opcode.startsWith("O:", ignoreCase = true)) {
                var sameOpenCount = 1
                var idx = (writeCursor - 2 + CAPACITY) % CAPACITY
                var scanned = 1
                while (scanned < count && scanned < 5) {
                    val prev = ring[idx]
                    if (prev.turnGen != turnGen) break
                    if (prev.opcode.equals(latest.opcode, ignoreCase = true)) sameOpenCount++
                    idx = (idx - 1 + CAPACITY) % CAPACITY
                    scanned++
                }
                if (sameOpenCount >= 2 || (currentPkg.isNotEmpty() && latest.pkgBefore.equals(currentPkg, ignoreCase = true) && latest.pkgAfter.equals(currentPkg, ignoreCase = true))) {
                    return "PREV_OPEN_ALREADY_FG:$currentPkg->DO_NOT_REOPEN_USE_D_NODES"
                }
            }

            if (latest.resultCode == RES_NO_UI_DELTA && (currentDomHash == 0L || latest.domHashAfter == currentDomHash)) {
                var sameCount = 1
                var idx = (writeCursor - 2 + CAPACITY) % CAPACITY
                var scanned = 1
                while (scanned < count && scanned < 5) {
                    val prev = ring[idx]
                    if (prev.turnGen != turnGen) break
                    if (prev.opcode == latest.opcode || (latest.tx >= 0 && prev.tx == latest.tx && prev.ty == latest.ty)) {
                        sameCount++
                    }
                    idx = (idx - 1 + CAPACITY) % CAPACITY
                    scanned++
                }
                if (sameCount >= 1) {
                    val xy = if (latest.tx >= 0 && latest.ty >= 0) "@(${latest.tx},${latest.ty})" else ""
                    return "PREV_NO_DELTA:${latest.opcode}$xy(x$sameCount)->TRY_OCR_OR_SCROLL_OR_COORDS"
                }
            }
            return ""
        }
    }
}
