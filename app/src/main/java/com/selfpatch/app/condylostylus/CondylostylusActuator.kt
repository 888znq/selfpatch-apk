package com.selfpatch.app.condylostylus

import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.cerberus.PrivacySafeZone
import com.selfpatch.app.vani.SystemControl
import com.selfpatch.app.vani.Tier0Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Task 3 (CONDYLOSTYLUS): Deterministic logic-less actuator.
 * Accepts Cerberus-verified binary opcode frames and executes immediately
 * across Hardware APIs, Shizuku Shell, Accessibility Gestures, or Android Intents.
 */
object CondylostylusActuator {

    data class ExecutionReport(
        val ok: Boolean,
        val opcode: Byte,
        val latencyUs: Long,
        val result: String,
    )

    private val execPool = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "CondylostylusActuator").apply { priority = Thread.MAX_PRIORITY }
    }

    val totalExecutions = AtomicLong(0L)
    @Volatile var lastLatencyUs: Long = 0L
        private set
    @Volatile var lastResult: String = "idle"
        private set

    fun warmUp(ctx: Context) {
        SystemControl.warmUpFlash(ctx.applicationContext)
    }

    fun executeAsync(
        ctx: Context,
        signedFrame: ByteArray,
        hmacKey: ByteArray,
        onComplete: ((ExecutionReport) -> Unit)? = null,
    ) {
        execPool.execute {
            val rep = executeSync(ctx, signedFrame, hmacKey)
            onComplete?.invoke(rep)
        }
    }

    fun executeSync(
        ctx: Context,
        signedFrame: ByteArray,
        hmacKey: ByteArray,
    ): ExecutionReport {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val appCtx = ctx.applicationContext
        val frame = CondylostylusOpCodes.decodeVerified(signedFrame, hmacKey)
            ?: return finalizeReport(false, CondylostylusOpCodes.OP_NOOP, t0, "CERBERUS_SIG_REJECT")

        val outcome = runCatching {
            when (frame.opcode) {
                CondylostylusOpCodes.OP_FLASH_SET -> {
                    SystemControl.flashFast(appCtx, frame.boolArg)
                }
                CondylostylusOpCodes.OP_WIFI_SET -> {
                    runBlocking(Dispatchers.IO) { Tier0Shell.wifi(frame.boolArg) }
                        ?: "SHIZUKU_UNAVAILABLE"
                }
                CondylostylusOpCodes.OP_BT_SET -> {
                    runBlocking(Dispatchers.IO) { Tier0Shell.bluetooth(frame.boolArg) }
                        ?: "SHIZUKU_UNAVAILABLE"
                }
                CondylostylusOpCodes.OP_AIRPLANE_SET -> {
                    runBlocking(Dispatchers.IO) { Tier0Shell.airplane(frame.boolArg) }
                        ?: "SHIZUKU_UNAVAILABLE"
                }
                CondylostylusOpCodes.OP_DATA_SET -> {
                    runBlocking(Dispatchers.IO) { Tier0Shell.mobileData(frame.boolArg) }
                        ?: "SHIZUKU_UNAVAILABLE"
                }
                CondylostylusOpCodes.OP_DARK_MODE_SET -> {
                    runBlocking(Dispatchers.IO) { Tier0Shell.darkMode(appCtx, frame.boolArg) }
                        ?: "SECURE_SETTINGS_UNAVAILABLE"
                }
                CondylostylusOpCodes.OP_GLOBAL_ACTION -> {
                    val ok = MyAccessibilityService.triggerGlobalAction(frame.arg1)
                    if (ok) "GLOBAL_ACTION_${frame.arg1}" else "A11Y_NOT_CONNECTED"
                }
                CondylostylusOpCodes.OP_A11Y_TAP -> {
                    val svc = MyAccessibilityService.instance ?: return@runCatching "A11Y_NOT_CONNECTED"
                    val activePkg = MyAccessibilityService.lastPackage
                    if (PrivacySafeZone.isBlockedPackage(activePkg)) return@runCatching "SAFEZONE_BLOCKED"
                    val ok = runBlocking(Dispatchers.Default) { svc.driver().tapAt(frame.arg1, frame.arg2) }
                    if (ok) "TAP_${frame.arg1}_${frame.arg2}" else "TAP_CANCELLED"
                }
                CondylostylusOpCodes.OP_A11Y_SWIPE -> {
                    val svc = MyAccessibilityService.instance ?: return@runCatching "A11Y_NOT_CONNECTED"
                    val activePkg = MyAccessibilityService.lastPackage
                    if (PrivacySafeZone.isBlockedPackage(activePkg)) return@runCatching "SAFEZONE_BLOCKED"
                    val dir = frame.payload.ifBlank { "up" }
                    val ok = runBlocking(Dispatchers.Default) { svc.driver().swipe(dir, frame.boolArg) }
                    if (ok) "SWIPE_$dir" else "SWIPE_CANCELLED"
                }
                CondylostylusOpCodes.OP_INTENT_LAUNCH -> {
                    val pkg = frame.payload.trim()
                    if (pkg.isEmpty()) return@runCatching "EMPTY_PKG"
                    if (PrivacySafeZone.isBlockedPackage(pkg)) return@runCatching "SAFEZONE_BLOCKED"
                    val intent = appCtx.packageManager.getLaunchIntentForPackage(pkg)
                        ?: return@runCatching "PKG_NOT_FOUND:$pkg"
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    appCtx.startActivity(intent)
                    "LAUNCH_$pkg"
                }
                CondylostylusOpCodes.OP_SHIZUKU_SHELL -> {
                    val cmd = frame.payload.trim()
                    if (cmd.isEmpty()) return@runCatching "EMPTY_CMD"
                    val res = runBlocking(Dispatchers.IO) { Tier0Shell.exec(cmd, 2000L) }
                        ?: return@runCatching "SHIZUKU_UNAVAILABLE"
                    if (res.ok) res.out.ifBlank { "OK" } else "ERR(${res.code}):${res.err}"
                }
                else -> "NOOP"
            }
        }

        val ok = outcome.isSuccess && !outcome.getOrDefault("").startsWith("ERR") &&
            outcome.getOrDefault("") != "SAFEZONE_BLOCKED"
        val msg = outcome.getOrElse { "EXC:${it.message}" }
        return finalizeReport(ok, frame.opcode, t0, msg)
    }

    private fun finalizeReport(ok: Boolean, opcode: Byte, t0: Long, result: String): ExecutionReport {
        val us = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).coerceAtLeast(1L)
        totalExecutions.incrementAndGet()
        lastLatencyUs = us
        lastResult = result
        return ExecutionReport(ok, opcode, us, result)
    }
}