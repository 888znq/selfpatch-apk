package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled Instant Broadcast & Asynchronous Execution Queue.
 * Both 1-step DirectSystemActions and complex RecordedMacroActions dispatch immediately
 * at identical ~90-130ms latency without ever blocking the audio capture loop.
 */
object CommandRouter {

    private const val TAG = "CommandRouter"
    const val ACTION_COMMAND_DISPATCHED = "com.selfpatch.app.ACTION_COMMAND_DISPATCHED"

    private data class MacroJob(
        val triggerName: String,
        val steps: List<MacroStep>
    )

    private val directExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "DirectSystemExec").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }

    private val macroScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val macroChannel = Channel<MacroJob>(Channel.BUFFERED)

    val totalDispatches = AtomicLong(0L)
    @Volatile var lastTrigger: String = "(none)"
        private set
    @Volatile var lastScore: Float = 0f
        private set
    @Volatile var lastDispatchMs: Long = 0L
        private set
    @Volatile var lastDirectExecMs: Long = 0L
        private set
    @Volatile var lastResultSummary: String = "idle"
        private set

    init {
        macroScope.launch {
            for (job in macroChannel) {
                runMacroJob(job)
            }
        }
    }

    /**
     * Non-blocking instant dispatch called directly from the Hot Cache match path.
     * Returns immediately so the mic capture loop resets to listening with zero delay.
     */
    fun dispatch(
        context: Context,
        hit: CommandRegistry.MatchResult.Hit,
        embedding: FloatArray,
        utteranceEndNanos: Long
    ) {
        val appCtx = context.applicationContext
        val rec = hit.record
        val dispatchMs = ((SystemClock.elapsedRealtimeNanos() - utteranceEndNanos) / 1_000_000L).coerceAtLeast(1L)

        lastTrigger = rec.triggerName
        lastScore = hit.score
        lastDispatchMs = dispatchMs
        totalDispatches.incrementAndGet()

        // Fire internal high-priority dispatch broadcast immediately (zero UI/audio side-effects)
        runCatching {
            val bcast = Intent(ACTION_COMMAND_DISPATCHED).apply {
                setPackage(appCtx.packageName)
                putExtra("triggerName", rec.triggerName)
                putExtra("score", hit.score)
                putExtra("dispatchMs", dispatchMs)
            }
            appCtx.sendBroadcast(bcast)
        }

        CommandRegistry.recordHitAndMaybeAdapt(rec, embedding, hit.score, hit.inAdaptBand)
        Log.i(TAG, "DISPATCH '${rec.triggerName}' score=${"%.3f".format(hit.score)} latency=${dispatchMs}ms -> ${rec.preWarmedAction.compactLabel()}")

        dispatchActionAsync(appCtx, rec.triggerName, rec.preWarmedAction)
    }

    fun dispatchActionAsync(context: Context, triggerLabel: String, action: ActionSpec) {
        val appCtx = context.applicationContext
        when (action) {
            is ActionSpec.DirectSystemAction -> {
                directExecutor.execute {
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    val res = executeDirectSystem(appCtx, action)
                    val ms = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
                    lastDirectExecMs = ms
                    lastResultSummary = "$triggerLabel -> $res (${ms}ms)"
                    Log.i(TAG, "DIRECT [$ms ms] $triggerLabel -> $res")
                }
            }
            is ActionSpec.RecordedMacroAction -> {
                val enqueued = macroChannel.trySend(MacroJob(triggerLabel, action.steps)).isSuccess
                lastResultSummary = if (enqueued) "$triggerLabel -> queued macro (${action.steps.size} steps)" else "macro queue full"
            }
        }
    }

    private suspend fun runMacroJob(job: MacroJob) {
        Log.i(TAG, "MACRO START '${job.triggerName}' (${job.steps.size} steps)")
        for ((idx, step) in job.steps.withIndex()) {
            val ok = runCatching { FastAccessibilityActuator.executeStep(step) }.getOrDefault(false)
            Log.i(TAG, "MACRO [${idx + 1}/${job.steps.size}] ${step.summary()} -> ok=$ok")
            if (!ok) {
                lastResultSummary = "${job.triggerName} stopped at step ${idx + 1}: ${step.summary()}"
                return
            }
            if (step !is MacroStep.Delay && idx < job.steps.lastIndex) {
                delay(220L)
            }
        }
        lastResultSummary = "${job.triggerName} macro done (${job.steps.size} steps)"
        Log.i(TAG, "MACRO DONE '${job.triggerName}'")
    }

    fun executeDirectSystem(ctx: Context, action: ActionSpec.DirectSystemAction): String {
        return runCatching {
            when (action.op) {
                SystemOp.TORCH_ON -> setTorch(ctx, true)
                SystemOp.TORCH_OFF -> setTorch(ctx, false)
                SystemOp.TORCH_TOGGLE -> setTorch(ctx, !CommandRegistry.torchState)
                SystemOp.WIFI_ON -> setRadioViaShizukuOrSettings(ctx, "svc wifi enable", Settings.ACTION_WIFI_SETTINGS, "wifi_on")
                SystemOp.WIFI_OFF -> setRadioViaShizukuOrSettings(ctx, "svc wifi disable", Settings.ACTION_WIFI_SETTINGS, "wifi_off")
                SystemOp.BT_ON -> setRadioViaShizukuOrSettings(ctx, "cmd bluetooth_manager enable", Settings.ACTION_BLUETOOTH_SETTINGS, "bt_on")
                SystemOp.BT_OFF -> setRadioViaShizukuOrSettings(ctx, "cmd bluetooth_manager disable", Settings.ACTION_BLUETOOTH_SETTINGS, "bt_off")
                SystemOp.BRIGHTNESS_UP -> adjustBrightness(ctx, +20, null)
                SystemOp.BRIGHTNESS_DOWN -> adjustBrightness(ctx, -20, null)
                SystemOp.BRIGHTNESS_SET -> adjustBrightness(ctx, 0, action.value.toIntOrNull() ?: 60)
                SystemOp.VOLUME_UP -> adjustVolume(ctx, AudioManager.ADJUST_RAISE)
                SystemOp.VOLUME_DOWN -> adjustVolume(ctx, AudioManager.ADJUST_LOWER)
                SystemOp.VOLUME_MUTE -> adjustVolume(ctx, AudioManager.ADJUST_TOGGLE_MUTE)
                SystemOp.LAUNCH_APP -> {
                    val intent = CommandRegistry.resolvePreWarmedIntent(action.target)
                        ?: ctx.packageManager.getLaunchIntentForPackage(action.target)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        }
                        ?: return "app_not_found:${action.target}"
                    ctx.startActivity(intent)
                    "launched:${action.target}"
                }
                SystemOp.DIRECT_CALL -> {
                    val num = action.target.filter { it.isDigit() || it == '+' }
                    if (num.isEmpty()) return "empty_number"
                    val hasCallPerm = ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    val i = Intent(if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$num"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i)
                    "dial:$num"
                }
                SystemOp.GLOBAL_HOME -> globalA11y(AccessibilityService.GLOBAL_ACTION_HOME, "home")
                SystemOp.GLOBAL_BACK -> globalA11y(AccessibilityService.GLOBAL_ACTION_BACK, "back")
                SystemOp.GLOBAL_RECENTS -> globalA11y(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents")
                SystemOp.GLOBAL_NOTIFICATIONS -> globalA11y(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "notifications")
                SystemOp.GLOBAL_SCREENSHOT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "screenshot")
                } else "api_too_low"
                SystemOp.GLOBAL_LOCK -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    globalA11y(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "lock")
                } else "api_too_low"
            }
        }.getOrElse { "err:${it.message}" }
    }

    private fun setTorch(ctx: Context, on: Boolean): String {
        val cm = CommandRegistry.cameraManager ?: (ctx.getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager)
        val id = CommandRegistry.torchCameraId ?: cm?.cameraIdList?.firstOrNull()
        if (cm == null || id == null) return "no_torch"
        cm.setTorchMode(id, on)
        CommandRegistry.torchState = on
        return if (on) "torch_on" else "torch_off"
    }

    private fun adjustBrightness(ctx: Context, deltaPct: Int, absolutePct: Int?): String {
        if (!Settings.System.canWrite(ctx)) return "need_write_settings"
        val cr = ctx.contentResolver
        val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
        val pct = (absolutePct ?: (cur + deltaPct)).coerceIn(5, 100)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (pct * 255 / 100).coerceIn(4, 255))
        return "brightness_$pct"
    }

    private fun adjustVolume(ctx: Context, dir: Int): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "no_audio_mgr"
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        return "vol_adjusted"
    }

    private fun globalA11y(actionId: Int, label: String): String {
        val ok = MyAccessibilityService.instance?.performGlobalAction(actionId) == true
        return if (ok) label else "a11y_offline"
    }

    private fun setRadioViaShizukuOrSettings(ctx: Context, shellCmd: String, settingsAction: String, okTag: String): String {
        if (runShizukuShell(shellCmd)) return okTag
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && settingsAction == Settings.ACTION_WIFI_SETTINGS) {
            ctx.startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "opened_wifi_panel"
        }
        ctx.startActivity(Intent(settingsAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "opened_settings"
    }

    private fun runShizukuShell(cmd: String): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val proc = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? java.lang.Process ?: return false
            val finished = proc.waitFor(1200L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroy()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }
}