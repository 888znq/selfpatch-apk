package com.selfpatch.app.fastvoice

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale

/**
 * Self-healing Failure -> Voice Teaching controller.
 * Keeps a conversational step-by-step teaching session open when Gemini fails to deliver a task
 * or when the user reports a wrong execution, captures stable replayable opcodes from executed steps,
 * and hands them to WorkflowPreferenceStore for permanent local + Firebase RTDB sync.
 */
object WorkflowTeachController {

    private const val TAG = "GeminiLearner"
    private const val INITIAL_TIMEOUT_MS = 35_000L
    private const val ACTIVE_TIMEOUT_MS = 45_000L

    data class PendingTeach(
        val intent: String,
        val taskPhrase: String,
        val questionHi: String,
        val failureReason: String,
        val turnGen: Long,
        val recordedOpcodes: MutableList<String> = mutableListOf(),
        var lastTargetPkg: String = "",
        var consecutiveNoActionTurns: Int = 0,
        var expiresAtMs: Long = SystemClock.elapsedRealtime() + INITIAL_TIMEOUT_MS
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var active: PendingTeach? = null
    private var timeoutRunnable: Runnable? = null

    private val CANCEL_PHRASES = setOf(
        "cancel", "abort", "stop teaching", "cancel teaching", "forget it", "never mind",
        "chhodo", "chodo", "rehne do", "rahne do", "mat sikho", "mat karo", "band karo",
        "छोड़ो", "रहने दो", "मत सीखो", "मत करो", "बंद करो", "कैंसल"
    )

    private val FINISH_PHRASES = setOf(
        "save", "done", "done save", "save it", "save this", "save karo", "save kar do",
        "save kar lo", "ho gaya", "hogaya", "bas", "bas ho gaya", "bas itna hi", "finish",
        "complete", "yaad rakhna", "yaad rakh lo", "hamesha yaad rakhna", "save permanently",
        "सेव", "सेव करो", "सेव कर दो", "सेव कर लो", "हो गया", "बस", "बस हो गया",
        "बस इतना ही", "याद रखना", "याद रख लो", "डन"
    )

    private val UNDO_PHRASES = setOf(
        "undo", "undo step", "undo last step", "remove last step", "galat step",
        "pichla hatao", "last step hatao", "गलत स्टेप", "पिछला हटाओ", "अनडू"
    )

    private val USER_FAILURE_TRIGGERS = setOf(
        "galat", "galat hai", "galat kiya", "galat kar diya", "galat hua", "wrong",
        "nahi hua", "nahin hua", "nahi khula", "kaam nahi kiya", "fail", "failed",
        "didnt work", "did not work", "aise nahi", "aise nahin",
        "main sikhata hun", "main sikhata hoon", "main batata hun", "main batata hoon",
        "sikho", "sikh lo", "seekho", "teach", "teach you", "let me teach",
        "गलत", "गलत है", "गलत किया", "नहीं हुआ", "नहीं खुला", "ऐसे नहीं",
        "मैं सिखाता हूँ", "मैं सिखाता हूं", "मैं बताता हूँ", "सीखो", "सीख लो"
    )

    fun buildDefaultIntentKey(taskPhrase: String): String {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(taskPhrase)
        val ascii = WorkflowPreferenceStore.sanitizeIntentKey(norm)
        return if (ascii.length >= 3) {
            if (ascii.startsWith("TAUGHT_")) ascii else "TAUGHT_${ascii.take(40)}"
        } else {
            "TAUGHT_${kotlin.math.abs(norm.hashCode())}"
        }
    }

    fun arm(
        intent: String,
        taskPhrase: String,
        questionHi: String,
        failureReason: String,
        turnGen: Long
    ): PendingTeach {
        val cleanTask = taskPhrase.trim()
        val key = WorkflowPreferenceStore.sanitizeIntentKey(intent)
            .ifBlank { buildDefaultIntentKey(cleanTask) }
        val item = PendingTeach(
            intent = key,
            taskPhrase = cleanTask,
            questionHi = questionHi.trim().ifBlank { "Ye main nahi kar paya, step by step sikhao — pehle kya karun?" },
            failureReason = failureReason.trim().take(120),
            turnGen = turnGen,
            expiresAtMs = SystemClock.elapsedRealtime() + INITIAL_TIMEOUT_MS
        )
        active = item
        scheduleWatchdog(item, INITIAL_TIMEOUT_MS)
        Log.i(TAG, "TEACH armed intent=$key task='$cleanTask' reason='${item.failureReason}'")
        return item
    }

    private fun scheduleWatchdog(item: PendingTeach, delayMs: Long) {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (active === item) {
                active = null
                Log.i(TAG, "TEACH timed out for ${item.intent} (steps=${item.recordedOpcodes.size})")
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
            }
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun touch() {
        val cur = active ?: return
        val budget = if (cur.recordedOpcodes.isEmpty()) INITIAL_TIMEOUT_MS else ACTIVE_TIMEOUT_MS
        cur.expiresAtMs = SystemClock.elapsedRealtime() + budget
        scheduleWatchdog(cur, budget)
    }

    /**
     * Tracks non-action / room-chatter turns during teaching so an unused 0-step teach session
     * automatically exits instead of hijacking later unrelated voice commands.
     */
    fun resetNoAction() {
        current()?.let {
            it.consecutiveNoActionTurns = 0
            touch()
        }
    }

    fun noteNoActionTurn(): Boolean {
        val cur = current() ?: return false
        cur.consecutiveNoActionTurns++
        val limit = if (cur.recordedOpcodes.isEmpty()) 2 else 4
        if (cur.consecutiveNoActionTurns >= limit) {
            Log.i(TAG, "TEACH auto-exit after ${cur.consecutiveNoActionTurns} non-action turns (steps=${cur.recordedOpcodes.size})")
            clear()
            return true
        }
        return false
    }

    fun current(): PendingTeach? {
        val cur = active ?: return null
        if (SystemClock.elapsedRealtime() >= cur.expiresAtMs) {
            clear()
            return null
        }
        return cur
    }

    fun isTeaching(): Boolean = current() != null

    fun stepCount(): Int = current()?.recordedOpcodes?.size ?: 0

    fun clear() {
        active = null
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    fun recordExecutedSteps(steps: List<MacroStep>, fgPkg: String) {
        val cur = current() ?: return
        cur.consecutiveNoActionTurns = 0
        for (st in steps) {
            val op = stepToStableOpcode(st)
            val repeatable = op == "B" || op.startsWith("S:") || op.startsWith("W:")
            if (op.isNotEmpty() && (repeatable || cur.recordedOpcodes.lastOrNull() != op)) {
                cur.recordedOpcodes.add(op)
            }
            if (st is MacroStep.OpenApp && st.packageName.isNotBlank()) {
                cur.lastTargetPkg = st.packageName.trim()
            }
        }
        touch()
        val cleanFg = fgPkg.trim()
        if (cur.lastTargetPkg.isBlank() && cleanFg.isNotEmpty() &&
            cleanFg != "com.selfpatch.app" &&
            cleanFg != "com.android.systemui" &&
            !cleanFg.contains("launcher", ignoreCase = true)
        ) {
            cur.lastTargetPkg = cleanFg
        }
        Log.i(TAG, "TEACH recorded ${steps.size} step(s) -> total=${cur.recordedOpcodes.size} ops=${cur.recordedOpcodes.joinToString(";")}")
    }

    fun popLastOpcode(): String? {
        val cur = current() ?: return null
        touch()
        if (cur.recordedOpcodes.isEmpty()) return null
        return cur.recordedOpcodes.removeAt(cur.recordedOpcodes.lastIndex)
    }

    fun joinedOpcodes(): String =
        current()?.recordedOpcodes?.joinToString(";").orEmpty()

    private fun stepToStableOpcode(st: MacroStep): String = when (st) {
        is MacroStep.OpenApp -> {
            val target = st.packageName.ifBlank { st.appLabel }.trim()
            if (target.isNotEmpty()) "O:$target" else ""
        }
        is MacroStep.ClickByTextOrId -> when {
            st.viewId.isNotBlank() -> "E:${st.viewId.trim()}"
            st.text.isNotBlank() -> "E:${st.text.trim()}"
            st.fallbackX >= 0 && st.fallbackY >= 0 -> "C:${st.fallbackX},${st.fallbackY}"
            else -> ""
        }
        is MacroStep.ClickCoordinates -> "C:${st.x},${st.y}"
        is MacroStep.InputText -> if (st.submit) "I:${st.text}" else "I0:${st.text}"
        is MacroStep.Scroll -> "S:${st.direction.lowercase(Locale.US).take(1).ifBlank { "u" }}"
        MacroStep.Back -> "B"
        MacroStep.Home -> "H"
        is MacroStep.Delay -> "W:${st.ms}"
        is MacroStep.SystemAction -> when (st.op) {
            SystemOp.OPEN_URL -> if (st.value.isNotBlank()) "U:${st.target}|${st.value}" else "U:${st.target}"
            SystemOp.MAPS_ROUTE -> "M:${st.target}"
            SystemOp.APP_SEARCH -> "Q:${st.target}|${st.value}"
            else -> buildString {
                append("K:").append(st.op.name)
                if (st.target.isNotBlank() || st.value.isNotBlank()) {
                    append('|').append(st.target)
                    if (st.value.isNotBlank()) append('|').append(st.value)
                }
            }
        }
        is MacroStep.WaitForNode -> ""
    }

    fun isCancelPhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.isEmpty()) return false
        return norm in CANCEL_PHRASES || CANCEL_PHRASES.any { norm.startsWith("$it ") }
    }

    fun isFinishPhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.isEmpty()) return false
        return norm in FINISH_PHRASES ||
            norm.startsWith("save ") ||
            norm.endsWith(" save karo") ||
            norm.endsWith(" save kar do") ||
            norm.endsWith(" ho gaya") ||
            norm.endsWith(" सेव करो") ||
            norm.endsWith(" हो गया")
    }

    fun isUndoPhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.isEmpty()) return false
        return norm in UNDO_PHRASES
    }

    fun isUserFailureOrTeachPhrase(raw: String): Boolean {
        val norm = WorkflowDisambiguator.normalizePreserveIndic(raw)
        if (norm.length < 3) return false
        return norm in USER_FAILURE_TRIGGERS ||
            USER_FAILURE_TRIGGERS.any { norm.startsWith("$it ") || norm.endsWith(" $it") }
    }

    fun formatStepPacket(
        guidance: String,
        cur: PendingTeach,
        nextGen: Long,
        liveDomPacket: String
    ): String {
        val cleanGuide = WorkflowDisambiguator.normalizePreserveIndic(guidance).replace('"', '\'').take(360)
        val cleanTask = cur.taskPhrase.replace('"', '\'').take(180)
        val soFar = cur.recordedOpcodes.joinToString(">").ifBlank { "none" }.take(220)
        val header = "G:$nextGen TEACH_STEP:\"$cleanGuide\" INTENT:${cur.intent} TASK:\"$cleanTask\" SO_FAR:\"$soFar\""
        return if (liveDomPacket.isBlank()) {
            WorkflowPreferenceStore.appendPrefsWire(header)
        } else {
            WorkflowPreferenceStore.appendPrefsWire("$header\n$liveDomPacket")
        }
    }

    fun formatFinishPacket(cur: PendingTeach, nextGen: Long): String {
        val cleanTask = cur.taskPhrase.replace('"', '\'').take(180)
        val ops = cur.recordedOpcodes.joinToString(";").take(360)
        val pkg = cur.lastTargetPkg.ifBlank { "unknown" }
        val packet = "G:$nextGen TEACH_FINISH INTENT:${cur.intent} TASK:\"$cleanTask\" TAUGHT_OPS:\"$ops\" TARGET_PKG:\"$pkg\""
        return WorkflowPreferenceStore.appendPrefsWire(packet)
    }

    fun formatManualStartPacket(
        cur: PendingTeach,
        nextGen: Long,
        liveDomPacket: String
    ): String {
        val cleanTask = cur.taskPhrase.replace('"', '\'').take(180)
        val header = "G:$nextGen TEACH_START INTENT:${cur.intent} TASK:\"$cleanTask\" REASON:\"user said last attempt failed and wants to teach step by step\""
        return if (liveDomPacket.isBlank()) {
            WorkflowPreferenceStore.appendPrefsWire(header)
        } else {
            WorkflowPreferenceStore.appendPrefsWire("$header\n$liveDomPacket")
        }
    }
}
