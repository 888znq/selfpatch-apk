package com.selfpatch.app.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * ADB / local trigger receiver for deterministic end-to-end verification of the headless
 * automation engine (ARM -> UiStateIndexer -> TaskExecutionEngine -> ExceptionRuleEngine -> DISARM -> Firebase).
 */
object HeadlessAutomationReceiver : BroadcastReceiver() {

    private const val TAG = "CommandRouter"
    const val ACTION_RUN = "com.selfpatch.app.HEADLESS_RUN"
    const val ACTION_EXCEPTION_REPLY = "com.selfpatch.app.HEADLESS_EXCEPTION_REPLY"
    const val ACTION_DISARM = "com.selfpatch.app.HEADLESS_DISARM"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var registered = false

    fun register(ctx: Context) {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_RUN)
            addAction(ACTION_EXCEPTION_REPLY)
            addAction(ACTION_DISARM)
        }
        runCatching {
            ContextCompat.registerReceiver(
                ctx.applicationContext,
                this,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            registered = true
            Log.i(TAG, "HEADLESS-RX registered ($ACTION_RUN)")
        }.onFailure {
            Log.w(TAG, "HEADLESS-RX register failed: ${it.message}")
        }
    }

    fun unregister(ctx: Context) {
        if (!registered) return
        runCatching { ctx.applicationContext.unregisterReceiver(this) }
        registered = false
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        when (intent?.action) {
            ACTION_RUN -> {
                val task = intent.getStringExtra("task")?.trim().orEmpty()
                val pkg = intent.getStringExtra("pkg")?.trim().orEmpty()
                val maxSteps = intent.getIntExtra("maxSteps", 12).coerceIn(1, 25)
                if (task.isEmpty()) {
                    Log.w(TAG, "HEADLESS-RX ignored: missing --es task")
                    return
                }
                Log.i(TAG, "HEADLESS-RX RUN task='$task' pkg='${pkg.ifBlank { "auto" }}' maxSteps=$maxSteps")
                scope.launch {
                    val res = TaskExecutionEngine.executeTask(
                        ctx = appCtx,
                        userIntent = task,
                        targetPackageHint = pkg,
                        maxSteps = maxSteps
                    )
                    Log.i(TAG, "HEADLESS-RX RESULT ok=${res.success} steps=${res.stepsExecuted} ms=${res.durationMs} summary=${res.summary}")
                }
            }
            ACTION_EXCEPTION_REPLY -> {
                val reply = intent.getStringExtra("reply")?.trim().orEmpty()
                val consumed = ExceptionRuleEngine.submitUserResponse(reply)
                Log.i(TAG, "HEADLESS-RX EXCEPTION_REPLY '$reply' consumed=$consumed")
            }
            ACTION_DISARM -> {
                AutomationSessionManager.disarm(appCtx, "adb_disarm", flushToFirebase = true)
            }
        }
    }
}
