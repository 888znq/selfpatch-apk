package com.selfpatch.app.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.fastvoice.CommandRegistry
import com.selfpatch.app.fastvoice.ShizukuShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Closed-Loop Multi-Screen Orchestrator, Native Accessibility Actuator, and Post-Action State Validator.
 */
object TaskExecutionEngine {

    private const val TAG = "GeminiLearner"
    private const val MAX_CONSECUTIVE_STALLS = 2
    private const val DEFAULT_VALIDATION_TIMEOUT_MS = 2500L
    private const val ASYNC_LOAD_TIMEOUT_MS = 5500L

    private val MODELS = listOf(
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite"
    )
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val runMutex = Mutex()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var workingModel: String? = null

    suspend fun executeTask(
        ctx: Context,
        userIntent: String,
        targetPackageHint: String = "",
        maxSteps: Int = 18,
        onExceptionPrompt: ((PendingExceptionPrompt) -> Unit)? = null
    ): TaskResult = runMutex.withLock {
        val appCtx = ctx.applicationContext
        val t0 = SystemClock.elapsedRealtime()
        val cleanIntent = userIntent.trim()
        if (cleanIntent.isEmpty()) {
            return@withLock TaskResult(false, "empty_intent", 0, 1L)
        }

        val resolvedPkg = targetPackageHint.trim().ifBlank { inferTargetPackage(cleanIntent) }
        val recordedTransitions = ArrayList<TransitionEdge>()
        val progressLog = ArrayList<String>()
        var stepsExecuted = 0
        var consecutiveStalls = 0
        var finalSuccess = false
        var finalSummary = "incomplete"

        AutomationSessionManager.arm(appCtx, resolvedPkg, cleanIntent)
        try {
            AutomationSessionManager.markExecuting()

            if (resolvedPkg.isNotEmpty() && !MyAccessibilityService.lastPackage.equals(resolvedPkg, ignoreCase = true)) {
                val launched = launchPackage(appCtx, resolvedPkg)
                if (launched) {
                    progressLog.add("OPEN_APP($resolvedPkg)")
                    stepsExecuted++
                    UiStateIndexer.awaitNextSnapshot(SystemClock.elapsedRealtime(), timeoutMs = 3500L)
                }
            }

            val apiKey = CommandRegistry.effectiveGeminiKey()
            if (apiKey.isBlank()) {
                finalSummary = "missing_gemini_api_key"
                return@withLock TaskResult(false, finalSummary, stepsExecuted, elapsedSince(t0))
            }

            for (stepIdx in 1..maxSteps) {
                if (!AutomationSessionManager.isArmed()) {
                    finalSummary = "cancelled"
                    break
                }

                var snap = DynamicHotCache.getActiveSnapshot() ?: UiStateIndexer.captureImmediate()
                if (snap == null || snap.nodes.isEmpty() || snap.isLoadingState) {
                    snap = UiStateIndexer.awaitNextSnapshot(SystemClock.elapsedRealtime(), timeoutMs = ASYNC_LOAD_TIMEOUT_MS)
                }
                if (snap == null || snap.nodes.isEmpty()) {
                    finalSummary = "accessibility_tree_unavailable"
                    break
                }
                AutomationSessionManager.noteActivePackage(snap.packageName)

                val cachedExceptionRule = ExceptionRuleEngine.lookupRule(snap.screenSignature)
                if (cachedExceptionRule != null) {
                    val actionEndMs = SystemClock.elapsedRealtime()
                    val exOk = executeAtomicAction(appCtx, cachedExceptionRule.resolutionAction, snap)
                    if (exOk) {
                        stepsExecuted++
                        progressLog.add("AUTO_EXCEPTION:${cachedExceptionRule.resolutionAction.summary()}")
                        UiStateIndexer.awaitStateMutation(
                            afterMs = actionEndMs,
                            beforeSignature = snap.screenSignature,
                            beforeHash = snap.structuralHash,
                            beforePkg = snap.packageName,
                            expectedChange = "dialog_dismissed",
                            targetKey = cachedExceptionRule.resolutionAction.targetKey,
                            expectedText = cachedExceptionRule.resolutionAction.text,
                            timeoutMs = DEFAULT_VALIDATION_TIMEOUT_MS
                        )
                        consecutiveStalls = 0
                        continue
                    }
                }

                val knownTransitions = DynamicHotCache.getTransitionsFor(snap.packageName, snap.screenSignature)
                val nextAction = requestNextActionFromGemini(
                    apiKey = apiKey,
                    userIntent = cleanIntent,
                    stepIndex = stepIdx,
                    maxSteps = maxSteps,
                    progressLog = progressLog,
                    snapshot = snap,
                    knownTransitions = knownTransitions
                )

                if (nextAction == null) {
                    finalSummary = "gemini_reasoning_failed"
                    break
                }
                Log.i(TAG, "ORCH [$stepIdx/$maxSteps] pkg=${snap.packageName} sig=${snap.screenSignature} -> ${nextAction.summary()}")

                if (nextAction.type == AtomicActionType.COMPLETE) {
                    DynamicHotCache.markScreenVerified(snap)
                    finalSuccess = true
                    finalSummary = nextAction.reason.ifBlank { "task_completed" }
                    break
                }

                if (nextAction.type == AtomicActionType.EXCEPTION) {
                    val recovered = handleExceptionFlow(
                        ctx = appCtx,
                        snapshot = snap,
                        reason = nextAction.reason.ifBlank { "unexpected_screen" },
                        onExceptionPrompt = onExceptionPrompt
                    )
                    if (!recovered) {
                        finalSummary = "exception_unresolved:${nextAction.reason}"
                        break
                    }
                    stepsExecuted++
                    consecutiveStalls = 0
                    continue
                }

                if (nextAction.type == AtomicActionType.WAIT) {
                    UiStateIndexer.awaitStateMutation(
                        afterMs = SystemClock.elapsedRealtime(),
                        beforeSignature = snap.screenSignature,
                        beforeHash = snap.structuralHash,
                        beforePkg = snap.packageName,
                        expectedChange = nextAction.expectedChange,
                        targetKey = "",
                        expectedText = "",
                        timeoutMs = nextAction.waitMs.coerceIn(400L, ASYNC_LOAD_TIMEOUT_MS)
                    )
                    progressLog.add(nextAction.summary())
                    continue
                }

                val beforeSig = snap.screenSignature
                val beforeHash = snap.structuralHash
                val beforePkg = snap.packageName
                val actionStartMs = SystemClock.elapsedRealtime()
                val execOk = executeAtomicAction(appCtx, nextAction, snap)

                if (!execOk) {
                    consecutiveStalls++
                    progressLog.add("MISS:${nextAction.summary()}")
                    if (consecutiveStalls >= MAX_CONSECUTIVE_STALLS || ScreenSignatureGenerator.isLikelyBlockingModal(snap)) {
                        val recovered = handleExceptionFlow(
                            ctx = appCtx,
                            snapshot = snap,
                            reason = "element_missing:${nextAction.targetKey.ifBlank { nextAction.type.name }}",
                            onExceptionPrompt = onExceptionPrompt
                        )
                        if (!recovered) {
                            finalSummary = "action_failed:${nextAction.summary()}"
                            break
                        }
                        stepsExecuted++
                        consecutiveStalls = 0
                    }
                    continue
                }

                stepsExecuted++
                progressLog.add(nextAction.summary())

                val valTimeout = when {
                    nextAction.type == AtomicActionType.OPEN_APP -> ASYNC_LOAD_TIMEOUT_MS
                    nextAction.expectedChange == "window_change" -> 3500L
                    else -> DEFAULT_VALIDATION_TIMEOUT_MS
                }
                val (mutated, postSnap) = UiStateIndexer.awaitStateMutation(
                    afterMs = actionStartMs,
                    beforeSignature = beforeSig,
                    beforeHash = beforeHash,
                    beforePkg = beforePkg,
                    expectedChange = nextAction.expectedChange,
                    targetKey = nextAction.targetKey,
                    expectedText = nextAction.text,
                    timeoutMs = valTimeout
                )

                if (mutated && postSnap != null) {
                    consecutiveStalls = 0
                    DynamicHotCache.markScreenVerified(snap)
                    DynamicHotCache.markScreenVerified(postSnap)
                    val edge = TransitionEdge(
                        packageName = beforePkg,
                        fromSignature = beforeSig,
                        actionSummary = nextAction.summary(),
                        targetKey = nextAction.targetKey,
                        toSignature = postSnap.screenSignature
                    )
                    DynamicHotCache.recordTransition(edge)
                    recordedTransitions.add(edge)
                } else {
                    consecutiveStalls++
                    Log.w(TAG, "ORCH validation timeout step=$stepIdx stalls=$consecutiveStalls sig=$beforeSig")
                    if (consecutiveStalls >= MAX_CONSECUTIVE_STALLS) {
                        val latestSnap = postSnap ?: snap
                        val recovered = handleExceptionFlow(
                            ctx = appCtx,
                            snapshot = latestSnap,
                            reason = "no_state_change_after_${nextAction.type.name.lowercase(Locale.US)}",
                            onExceptionPrompt = onExceptionPrompt
                        )
                        if (!recovered) {
                            finalSummary = "validation_timeout_at_step_$stepIdx"
                            break
                        }
                        consecutiveStalls = 0
                    }
                }
            }

            return@withLock TaskResult(
                success = finalSuccess,
                summary = finalSummary,
                stepsExecuted = stepsExecuted,
                durationMs = elapsedSince(t0),
                transitions = recordedTransitions
            )
        } finally {
            AutomationSessionManager.disarm(
                ctx = appCtx,
                reason = if (finalSuccess) "task_complete" else finalSummary,
                flushToFirebase = true
            )
        }
    }

    private suspend fun handleExceptionFlow(
        ctx: Context,
        snapshot: ScreenSnapshot,
        reason: String,
        onExceptionPrompt: ((PendingExceptionPrompt) -> Unit)?
    ): Boolean {
        val existingRule = ExceptionRuleEngine.lookupRule(snapshot.screenSignature)
        val ruleToApply = if (existingRule != null) {
            existingRule
        } else {
            AutomationSessionManager.markAwaitingUserException()
            val learned = ExceptionRuleEngine.askUserOnceAndLearn(
                ctx = ctx,
                snapshot = snapshot,
                reason = reason,
                customPromptCallback = onExceptionPrompt
            )
            AutomationSessionManager.markExecuting()
            learned
        } ?: return false

        val actionStartMs = SystemClock.elapsedRealtime()
        val ok = executeAtomicAction(ctx, ruleToApply.resolutionAction, snapshot)
        if (!ok) return false

        UiStateIndexer.awaitStateMutation(
            afterMs = actionStartMs,
            beforeSignature = snapshot.screenSignature,
            beforeHash = snapshot.structuralHash,
            beforePkg = snapshot.packageName,
            expectedChange = "dialog_dismissed",
            targetKey = ruleToApply.resolutionAction.targetKey,
            expectedText = ruleToApply.resolutionAction.text,
            timeoutMs = DEFAULT_VALIDATION_TIMEOUT_MS
        )
        return true
    }

    private suspend fun executeAtomicAction(
        ctx: Context,
        action: AtomicAction,
        snapshot: ScreenSnapshot
    ): Boolean {
        val svc = MyAccessibilityService.instance ?: return false
        return when (action.type) {
            AtomicActionType.OPEN_APP -> launchPackage(ctx, action.packageName)
            AtomicActionType.BACK -> svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            AtomicActionType.CLICK -> executeClickNativeWithBoundsFallback(svc, action, snapshot)
            AtomicActionType.INPUT_TEXT -> executeInputNative(svc, action, snapshot)
            AtomicActionType.SCROLL -> executeScrollNativeWithGestureFallback(svc, action, snapshot)
            AtomicActionType.WAIT -> {
                delay(action.waitMs.coerceIn(150L, 4000L))
                true
            }
            AtomicActionType.COMPLETE, AtomicActionType.EXCEPTION -> true
        }
    }

    private suspend fun executeClickNativeWithBoundsFallback(
        svc: AccessibilityService,
        action: AtomicAction,
        snapshot: ScreenSnapshot
    ): Boolean {
        val cachedNode = resolveCachedNode(action, snapshot)
        val obtained = IdentityHashMap<AccessibilityNodeInfo, Boolean>(128)
        var liveBounds: Rect? = null
        try {
            val liveNode = findLiveNode(svc, cachedNode, action.targetKey, obtained)
            if (liveNode != null) {
                val r = Rect()
                liveNode.getBoundsInScreen(r)
                if (!r.isEmpty) liveBounds = r

                var cur: AccessibilityNodeInfo? = liveNode
                var depth = 0
                while (cur != null && depth < 5) {
                    if (cur.isClickable && cur.isEnabled) {
                        if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    }
                    val parent = cur.parent
                    if (parent != null) obtained[parent] = true
                    cur = parent
                    depth++
                }
            }
        } finally {
            for (n in obtained.keys) UiStateIndexer.safeRecycle(n)
            obtained.clear()
        }

        val fallbackRect = liveBounds ?: cachedNode?.bounds
        if (fallbackRect != null && !fallbackRect.isEmpty) {
            return dispatchTapGesture(svc, fallbackRect.exactCenterX(), fallbackRect.exactCenterY())
        }
        return false
    }

    private suspend fun executeInputNative(
        svc: AccessibilityService,
        action: AtomicAction,
        snapshot: ScreenSnapshot
    ): Boolean {
        val cachedNode = resolveCachedNode(action, snapshot)
        val obtained = IdentityHashMap<AccessibilityNodeInfo, Boolean>(128)
        try {
            var target = findLiveNode(svc, cachedNode, action.targetKey, obtained)
            if (target == null || !target.isEditable) {
                val root = svc.rootInActiveWindow
                if (root != null) {
                    obtained[root] = true
                    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null) {
                        obtained[focused] = true
                        target = focused
                    } else {
                        target = findFirstEditableNode(root, obtained)
                    }
                }
            }
            if (target == null) return false

            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
            }
            val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (setOk && action.submit) {
                val enterOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else false
                if (!enterOk) ShizukuShell.runFast("input keyevent 66")
            }
            return setOk
        } finally {
            for (n in obtained.keys) UiStateIndexer.safeRecycle(n)
            obtained.clear()
        }
    }

    private suspend fun executeScrollNativeWithGestureFallback(
        svc: AccessibilityService,
        action: AtomicAction,
        snapshot: ScreenSnapshot
    ): Boolean {
        val cachedNode = resolveCachedNode(action, snapshot)
        val obtained = IdentityHashMap<AccessibilityNodeInfo, Boolean>(128)
        val forward = action.direction == "down" || action.direction == "right"
        var containerRect: Rect? = null
        try {
            val target = findLiveNode(svc, cachedNode, action.targetKey, obtained)
                ?: findFirstScrollableNode(svc, obtained)
            if (target != null) {
                val r = Rect()
                target.getBoundsInScreen(r)
                if (!r.isEmpty) containerRect = r
                val nativeAct = if (forward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (target.isScrollable && target.performAction(nativeAct)) {
                    return true
                }
            }
        } finally {
            for (n in obtained.keys) UiStateIndexer.safeRecycle(n)
            obtained.clear()
        }

        val dm = svc.resources.displayMetrics
        val box = containerRect ?: Rect(0, 0, dm.widthPixels, dm.heightPixels)
        val path = Path()
        when (action.direction) {
            "up" -> {
                path.moveTo(box.exactCenterX(), box.top + box.height() * 0.25f)
                path.lineTo(box.exactCenterX(), box.top + box.height() * 0.75f)
            }
            "left" -> {
                path.moveTo(box.left + box.width() * 0.20f, box.exactCenterY())
                path.lineTo(box.left + box.width() * 0.80f, box.exactCenterY())
            }
            "right" -> {
                path.moveTo(box.left + box.width() * 0.80f, box.exactCenterY())
                path.lineTo(box.left + box.width() * 0.20f, box.exactCenterY())
            }
            else -> {
                path.moveTo(box.exactCenterX(), box.top + box.height() * 0.75f)
                path.lineTo(box.exactCenterX(), box.top + box.height() * 0.25f)
            }
        }
        return dispatchStrokeGesture(svc, path, 140L)
    }

    private fun resolveCachedNode(action: AtomicAction, snapshot: ScreenSnapshot): IndexedNode? {
        if (action.targetKey.isNotEmpty()) {
            snapshot.nodes.firstOrNull {
                it.nodeKey == action.targetKey ||
                    it.viewId == action.targetKey ||
                    it.shortViewId == action.targetKey
            }?.let { return it }
        }
        if (action.nodeIndex > 0) {
            snapshot.nodes.firstOrNull { it.index == action.nodeIndex }?.let { return it }
        }
        if (action.targetKey.isNotEmpty()) {
            val low = action.targetKey.lowercase(Locale.US)
            snapshot.nodes.firstOrNull {
                it.text.equals(low, true) || it.contentDescription.equals(low, true)
            }?.let { return it }
        }
        return null
    }

    private fun findLiveNode(
        svc: AccessibilityService,
        cached: IndexedNode?,
        rawKey: String,
        obtained: IdentityHashMap<AccessibilityNodeInfo, Boolean>
    ): AccessibilityNodeInfo? {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching {
            svc.windows?.sortedByDescending { it.layer }?.forEach { w ->
                if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                ) {
                    w.root?.let { r ->
                        obtained[r] = true
                        roots.add(r)
                    }
                }
            }
        }
        if (roots.isEmpty()) {
            runCatching { svc.rootInActiveWindow }.getOrNull()?.let { r ->
                obtained[r] = true
                roots.add(r)
            }
        }
        if (roots.isEmpty()) return null

        val targetViewId = cached?.viewId?.takeIf { it.contains(":id/") }
            ?: rawKey.takeIf { it.contains(":id/") }
        if (!targetViewId.isNullOrEmpty()) {
            val rect = Rect()
            var best: AccessibilityNodeInfo? = null
            var bestDist = Long.MAX_VALUE
            for (root in roots) {
                val hits = runCatching { root.findAccessibilityNodeInfosByViewId(targetViewId) }.getOrNull().orEmpty()
                for (h in hits) {
                    obtained[h] = true
                    if (!h.isVisibleToUser) continue
                    if (cached == null) return h
                    h.getBoundsInScreen(rect)
                    val dx = (rect.centerX() - cached.cx).toLong()
                    val dy = (rect.centerY() - cached.cy).toLong()
                    val dist = dx * dx + dy * dy
                    if (dist < bestDist) {
                        bestDist = dist
                        best = h
                    }
                }
            }
            if (best != null) return best
        }

        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String>>(256)

        for ((wIdx, root) in roots.withIndex()) {
            queue.clear()
            queue.addLast(root to "$wIdx")
            var visited = 0
            while (queue.isNotEmpty() && visited < 1500) {
                val (n, path) = queue.removeFirst()
                visited++
                if (!n.isVisibleToUser) continue

                var score = 0
                val vid = n.viewIdResourceName.orEmpty()
                val txt = n.text?.toString()?.trim().orEmpty()
                val dsc = n.contentDescription?.toString()?.trim().orEmpty()
                val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()

                if (cached != null) {
                    if (cached.hierarchyPath == path && cls == cached.className) score += 50
                    if (cached.viewId.isNotEmpty() && vid == cached.viewId) score += 60
                    if (cached.text.isNotEmpty() && txt.equals(cached.text, true)) score += 45
                    if (cached.contentDescription.isNotEmpty() && dsc.equals(cached.contentDescription, true)) score += 45
                    n.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        val dx = kotlin.math.abs(rect.centerX() - cached.cx)
                        val dy = kotlin.math.abs(rect.centerY() - cached.cy)
                        if (dx <= 40 && dy <= 40) score += 25
                    }
                } else if (rawKey.isNotEmpty()) {
                    if (vid.endsWith(rawKey, true) || txt.equals(rawKey, true) || dsc.equals(rawKey, true)) {
                        score += 70
                    }
                }

                if (score > bestScore) {
                    bestScore = score
                    best = n
                    if (score >= 120) return n
                }

                for (i in 0 until n.childCount) {
                    val child = n.getChild(i) ?: continue
                    obtained[child] = true
                    queue.addLast(child to "$path/$i")
                }
            }
        }
        return if (bestScore >= 45) best else null
    }

    private fun findFirstEditableNode(
        root: AccessibilityNodeInfo,
        obtained: IdentityHashMap<AccessibilityNodeInfo, Boolean>
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>(64)
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited++
            if (n.isEditable && n.isVisibleToUser && n.isEnabled) return n
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                obtained[c] = true
                queue.addLast(c)
            }
        }
        return null
    }

    private fun findFirstScrollableNode(
        svc: AccessibilityService,
        obtained: IdentityHashMap<AccessibilityNodeInfo, Boolean>
    ): AccessibilityNodeInfo? {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        obtained[root] = true
        val queue = ArrayDeque<AccessibilityNodeInfo>(64)
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited++
            if (n.isScrollable && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                obtained[c] = true
                queue.addLast(c)
            }
        }
        return null
    }

    private suspend fun dispatchTapGesture(svc: AccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchStrokeGesture(svc, path, 35L)
    }

    private suspend fun dispatchStrokeGesture(
        svc: AccessibilityService,
        path: Path,
        durationMs: Long
    ): Boolean = withTimeoutOrNull(maxOf(500L, durationMs + 350L)) {
        suspendCancellableCoroutine { cont ->
            val gd = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            val ok = runCatching {
                svc.dispatchGesture(gd, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
            }.getOrDefault(false)
            if (!ok && cont.isActive) cont.resume(false)
        }
    } ?: false

    private fun launchPackage(ctx: Context, packageName: String): Boolean {
        val clean = packageName.trim()
        if (clean.isEmpty()) return false
        val intent = CommandRegistry.resolvePreWarmedIntent(clean)
            ?: ctx.packageManager.getLaunchIntentForPackage(clean)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            ?: return false
        return runCatching {
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun inferTargetPackage(intentText: String): String {
        val low = intentText.lowercase(Locale.US)
        if (low.contains("gmail") || low.contains("email") || low.contains("@gmail.com")) {
            return "com.google.android.gm"
        }
        if (low.contains("canva")) return "com.canva.editor"
        for ((label, pkg) in CommandRegistry.installedAppLabels) {
            val l = label.trim().lowercase(Locale.US)
            if (l.length >= 3 && low.contains(l)) return pkg
        }
        return ""
    }

    private suspend fun requestNextActionFromGemini(
        apiKey: String,
        userIntent: String,
        stepIndex: Int,
        maxSteps: Int,
        progressLog: List<String>,
        snapshot: ScreenSnapshot,
        knownTransitions: List<TransitionEdge>
    ): AtomicAction? = withContext(Dispatchers.IO) {
        val stateJson = JSONObject().apply {
            put("intent", userIntent)
            put("step", stepIndex)
            put("maxSteps", maxSteps)
            put("progress", JSONArray().apply { progressLog.takeLast(8).forEach { put(it) } })
            put("screen", snapshot.toGeminiJson(maxNodes = 80))
            if (knownTransitions.isNotEmpty()) {
                put("knownTransitions", JSONArray().apply {
                    knownTransitions.forEach { t ->
                        put(JSONObject().apply {
                            put("action", t.actionSummary)
                            put("targetKey", t.targetKey)
                            put("toSig", t.toSignature)
                        })
                    }
                })
            }
        }

        val prompt = buildString(1024) {
            append("You are a headless Android UI automation planner. Map the user intent and live Accessibility DOM JSON to the single next atomic action.\n")
            append("RULES:\n")
            append("1) Use ONLY elements in screen.nodes (reference both targetKey=node.k and nodeIndex=node.i).\n")
            append("2) Return STRICT JSON ONLY matching: ")
            append("{\"action\":\"CLICK|INPUT_TEXT|SCROLL|BACK|WAIT|COMPLETE|OPEN_APP|EXCEPTION\",")
            append("\"targetKey\":\"\",\"nodeIndex\":-1,\"text\":\"\",\"submit\":false,\"direction\":\"down\",")
            append("\"packageName\":\"\",\"waitMs\":1200,\"expectedChange\":\"any\",\"reason\":\"\"}\n")
            append("3) Use WAIT if screen.loading=true. Use EXCEPTION if an unexpected blocking dialog/login/paywall blocks progress. Use COMPLETE once the goal state is verified on screen.\n")
            append("STATE_JSON:\n")
            append(stateJson.toString())
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.1)
            })
        }

        val orderedModels = buildList {
            workingModel?.let { add(it) }
            for (m in MODELS) if (m != workingModel) add(m)
        }
        val baseUrls = listOf(
            "https://generativelanguage.googleapis.com/v1beta/models",
            "https://aiplatform.googleapis.com/v1/publishers/google/models"
        )

        for (base in baseUrls) {
            for (model in orderedModels) {
                val url = "$base/$model:generateContent"
                val req = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey)
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()
                val parsed = runCatching {
                    httpClient.newCall(req).execute().use { res ->
                        if (!res.isSuccessful) return@use null
                        val body = res.body?.string().orEmpty()
                        val text = JSONObject(body)
                            .optJSONArray("candidates")?.optJSONObject(0)
                            ?.optJSONObject("content")?.optJSONArray("parts")
                            ?.optJSONObject(0)?.optString("text", "").orEmpty()
                            .replace("```json", "")
                            .replace("```", "")
                            .trim()
                        if (text.startsWith("{")) AtomicAction.fromJson(JSONObject(text)) else null
                    }
                }.getOrNull()
                if (parsed != null) {
                    workingModel = model
                    return@withContext parsed
                }
            }
        }
        null
    }

    private fun elapsedSince(t0: Long): Long =
        (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
}
