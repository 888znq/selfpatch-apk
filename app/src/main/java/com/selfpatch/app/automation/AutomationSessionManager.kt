package com.selfpatch.app.automation

import android.content.Context
import android.util.Log
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference

/**
 * On-Demand Arm / Disarm Lifecycle Controller.
 * Explicit states: IDLE -> ARMED -> EXECUTING <-> AWAITING_USER_EXCEPTION -> DISARMING -> IDLE.
 */
object AutomationSessionManager {

    private const val TAG = "CommandRouter"

    data class ActiveSession(
        val sessionId: String,
        val targetPackage: String,
        val taskIntent: String,
        val armedAtMs: Long,
        val touchedPackages: MutableSet<String> = mutableSetOf()
    )

    private val lock = Any()
    private val _state = MutableStateFlow(AutomationState.IDLE)
    val state: StateFlow<AutomationState> = _state.asStateFlow()

    private val activeSessionRef = AtomicReference<ActiveSession?>(null)

    fun initApp(ctx: Context) {
        val appCtx = ctx.applicationContext
        DynamicHotCache.hydrateFromLocalDisk(appCtx)
        ExceptionRuleEngine.hydrateLocal(appCtx)
        FirebaseSyncRepository.hydrateAllAsync(appCtx)
        Log.i(TAG, "SESSION-INIT hydrated offline caches (rules=${ExceptionRuleEngine.ruleCount()}) -> state=IDLE")
    }

    fun currentState(): AutomationState = _state.value

    fun isArmed(): Boolean {
        val s = _state.value
        return s == AutomationState.ARMED ||
            s == AutomationState.EXECUTING ||
            s == AutomationState.AWAITING_USER_EXCEPTION
    }

    fun isAwaitingUserException(): Boolean =
        _state.value == AutomationState.AWAITING_USER_EXCEPTION

    fun activeSession(): ActiveSession? = activeSessionRef.get()

    fun arm(ctx: Context, targetPackage: String, taskIntent: String): ActiveSession {
        val appCtx = ctx.applicationContext
        synchronized(lock) {
            if (_state.value != AutomationState.IDLE) {
                disarmInternal(appCtx, "preempted_by_new_task", flushToFirebase = true)
            }
            val cleanPkg = targetPackage.trim()
            val session = ActiveSession(
                sessionId = "sess_${System.currentTimeMillis()}",
                targetPackage = cleanPkg,
                taskIntent = taskIntent.trim(),
                armedAtMs = System.currentTimeMillis()
            )
            if (cleanPkg.isNotEmpty()) session.touchedPackages.add(cleanPkg)
            activeSessionRef.set(session)
            _state.value = AutomationState.ARMED

            DynamicHotCache.hydrateFromLocalDisk(appCtx)
            ExceptionRuleEngine.hydrateLocal(appCtx)
            FirebaseSyncRepository.hydrateAllAsync(appCtx, cleanPkg)
            UiStateIndexer.arm(MyAccessibilityService.instance, cleanPkg)

            Log.i(TAG, "SESSION ARMED id=${session.sessionId} pkg=${cleanPkg.ifBlank { "*" }} task='${session.taskIntent.take(60)}'")
            return session
        }
    }

    fun noteActivePackage(packageName: String) {
        val clean = packageName.trim()
        if (clean.isEmpty() || clean == "com.selfpatch.app" || clean == "com.android.systemui") return
        activeSessionRef.get()?.touchedPackages?.add(clean)
    }

    fun markExecuting() {
        synchronized(lock) {
            if (_state.value == AutomationState.ARMED || _state.value == AutomationState.AWAITING_USER_EXCEPTION) {
                _state.value = AutomationState.EXECUTING
                Log.i(TAG, "SESSION -> EXECUTING")
            }
        }
    }

    fun markAwaitingUserException() {
        synchronized(lock) {
            if (_state.value == AutomationState.EXECUTING || _state.value == AutomationState.ARMED) {
                _state.value = AutomationState.AWAITING_USER_EXCEPTION
                Log.i(TAG, "SESSION -> AWAITING_USER_EXCEPTION")
            }
        }
    }

    fun disarm(ctx: Context, reason: String, flushToFirebase: Boolean = true) {
        synchronized(lock) {
            disarmInternal(ctx.applicationContext, reason, flushToFirebase)
        }
    }

    private fun disarmInternal(appCtx: Context, reason: String, flushToFirebase: Boolean) {
        if (_state.value == AutomationState.IDLE && activeSessionRef.get() == null) return
        _state.value = AutomationState.DISARMING
        val finished = activeSessionRef.getAndSet(null)

        UiStateIndexer.disarmAndClear()
        ExceptionRuleEngine.cancelPendingPrompt()

        if (flushToFirebase && finished != null) {
            val pkgs = finished.touchedPackages.toList()
            for (pkg in pkgs) {
                val verifiedMaps = DynamicHotCache.getVerifiedSnapshotsForPackage(pkg)
                val transitions = DynamicHotCache.getAllTransitionsForPackage(pkg)
                if (verifiedMaps.isNotEmpty() || transitions.isNotEmpty()) {
                    FirebaseSyncRepository.persistSessionArtifactsAsync(appCtx, pkg, verifiedMaps, transitions)
                }
            }
        }

        DynamicHotCache.releaseTransient()
        _state.value = AutomationState.IDLE
        Log.i(TAG, "SESSION DISARMED -> IDLE (reason=$reason id=${finished?.sessionId ?: "none"})")
    }
}
