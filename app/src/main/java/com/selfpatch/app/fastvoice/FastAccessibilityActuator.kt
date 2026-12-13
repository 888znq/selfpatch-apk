package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.context.ActionHistoryRing
import com.selfpatch.app.context.LiveDomIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Deterministic local offline Accessibility macro executor + screen context provider for GeminiLearnerService.
 */
object FastAccessibilityActuator {

    data class DomElement(
        val index: Int,
        val codeName: String,
        val shortCode: String,
        val fullViewId: String,
        val className: String,
        val packageName: String,
        val text: String,
        val contentDesc: String,
        val hintText: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val bounds: Rect,
        val cx: Int,
        val cy: Int
    )

    data class DomSnapshot(
        val screenW: Int,
        val screenH: Int,
        val activePkg: String,
        val elements: List<DomElement>,
        val neuralDump: String
    )

    private const val TAG = "CommandRouter"
    private const val SELF_PKG = "com.selfpatch.app"
    private const val FAST_TAP_DURATION_MS = 18L
    private const val FAST_SWIPE_DURATION_MS = 45L
    private const val FAST_POLL_MS = 4L
    private const val SYSTEMUI_PKG = "com.android.systemui"
    private val DIRECT_UI_OPS = setOf(
        SystemOp.APP_SEARCH,
        SystemOp.MAPS_ROUTE,
        SystemOp.MAPS_SEARCH,
        SystemOp.OPEN_URL,
        SystemOp.GLOBAL_QUICK_SETTINGS,
        SystemOp.GLOBAL_NOTIFICATIONS
    )
    private val screenshotExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FastA11yShot").apply { isDaemon = true }
    }
    private val hotDomExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HotDomCache").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var lastDomSnapshot: DomSnapshot? = null
        private set
    @Volatile var lastDomUpdatedAtMs: Long = 0L
        private set
    @Volatile var isBatchRunning: Boolean = false
    @Volatile private var lastWarmScheduleMs: Long = 0L

    suspend fun executeStep(step: MacroStep, waitBudgetMs: Long = 1600L): Boolean {
        val svc = MyAccessibilityService.instance
        return when (step) {
            is MacroStep.OpenApp -> {
                val ctx = svc ?: return false
                val intent = CommandRegistry.resolvePreWarmedIntent(step.packageName.ifBlank { step.appLabel })
                    ?: CommandRegistry.resolvePreWarmedIntent(step.appLabel)
                    ?: ctx.packageManager.getLaunchIntentForPackage(step.packageName)
                    ?: return false
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                runCatching { ctx.startActivity(intent); true }.getOrDefault(false)
            }
            is MacroStep.ClickByTextOrId -> {
                if (svc == null) return false
                clickNodeByQueryFast(svc, step.text, step.viewId, step.fallbackX, step.fallbackY, waitBudgetMs)
            }
            is MacroStep.ClickCoordinates -> {
                if (svc == null) return false
                dispatchTap(svc, step.x.toFloat(), step.y.toFloat(), "Tap(${step.x},${step.y})")
            }
            is MacroStep.InputText -> {
                if (svc == null) return false
                inputTextToFocusedOrEditable(svc, step.text, step.submit, waitBudgetMs)
            }
            is MacroStep.Scroll -> {
                if (svc == null) return false
                dispatchSwipe(svc, step.direction)
            }
            is MacroStep.WaitForNode -> {
                if (svc == null) return false
                waitForNode(svc, step.query, step.timeoutMs)
            }
            is MacroStep.SystemAction -> {
                val ctx = svc ?: return false
                val res = CommandRouter.executeDirectSystem(ctx, ActionSpec.DirectSystemAction(step.op, step.target, step.value))
                !res.startsWith("err:")
            }
            MacroStep.Back -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
            MacroStep.Home -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
            is MacroStep.Delay -> {
                delay(step.ms.coerceIn(15L, 10_000L))
                true
            }
        }
    }

    fun isImePackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val low = pkg.lowercase()
        return low.contains("inputmethod") || low.contains("keyboard") ||
            low.contains("gboard") || low.contains("swiftkey")
    }

    /**
     * Root of the REAL foreground app window. SystemUI and IME/keyboard windows (e.g. Gboard popping up
     * on Gmail Compose) often steal rootInActiveWindow; skip them so the underlying app DOM is scraped.
     */
    fun foregroundRoot(svc: AccessibilityService): AccessibilityNodeInfo? {
        val active = runCatching { svc.rootInActiveWindow }.getOrNull()
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && activePkg != SYSTEMUI_PKG && !isImePackage(activePkg)) return active
        val dm = svc.resources.displayMetrics
        val screenArea = (dm.widthPixels.toLong() * dm.heightPixels.toLong()).coerceAtLeast(1L)
        if (active != null && !isImePackage(activePkg)) {
            val r = Rect()
            active.getBoundsInScreen(r)
            if (r.width().toLong() * r.height().toLong() * 100L >= screenArea * 45L) return active
        }
        var best: AccessibilityNodeInfo? = null
        var bestLayer = Int.MIN_VALUE
        runCatching {
            val wins = svc.windows
            if (wins != null) {
                for (w in wins) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val r = w.root ?: continue
                    val wPkg = r.packageName?.toString().orEmpty()
                    if (wPkg == SYSTEMUI_PKG || isImePackage(wPkg)) continue
                    if (w.layer > bestLayer) {
                        bestLayer = w.layer
                        best = r
                    }
                }
            }
        }
        return best ?: active
    }

    suspend fun waitForAppWindow(expectedPkgOrLabel: String, timeoutMs: Long = 1800L): Boolean {
        val svc = MyAccessibilityService.instance ?: return false
        val needle = expectedPkgOrLabel.trim().lowercase()
        if (needle.isEmpty()) return true
        val startPkg = runCatching { foregroundRoot(svc)?.packageName?.toString()?.lowercase().orEmpty() }.getOrDefault("")
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(80L, 2500L)
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = runCatching { foregroundRoot(svc) }.getOrNull()
            val curPkg = root?.packageName?.toString()?.lowercase().orEmpty()
            if (curPkg.isNotEmpty() && curPkg != SYSTEMUI_PKG &&
                (curPkg == needle || curPkg.contains(needle) || (startPkg.isNotEmpty() && curPkg != startPkg))
            ) {
                // window must also have real content, not just an empty starting window
                if (root != null && root.childCount > 0) return true
            }
            delay(FAST_POLL_MS)
        }
        return false
    }

    private suspend fun clickNodeByQueryFast(
        svc: AccessibilityService,
        text: String,
        viewId: String,
        fallbackX: Int,
        fallbackY: Int,
        waitBudgetMs: Long
    ): Boolean {
        val cleanText = text.trim()
        val cleanId = viewId.trim()
        val hasQuery = cleanText.isNotEmpty() || cleanId.isNotEmpty()
        val deadline = SystemClock.elapsedRealtime() + waitBudgetMs.coerceIn(0L, 3000L)

        if (hasQuery) {
            while (true) {
                val root = foregroundRoot(svc)
                val target = if (root != null) findMatchingNode(root, cleanText, cleanId) else null
                if (target != null) {
                    var clickable: AccessibilityNodeInfo? = target
                    while (clickable != null && !clickable.isClickable) {
                        clickable = clickable.parent
                    }
                    val rect = Rect()
                    target.getBoundsInScreen(rect)
                    val tapLbl = cleanText.ifBlank { cleanId.substringAfter(":id/", cleanId) }.ifBlank { "Element" }
                    if (clickable != null && clickable.isEnabled && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        val cx = if (!rect.isEmpty) rect.exactCenterX() else -1f
                        val cy = if (!rect.isEmpty) rect.exactCenterY() else -1f
                        TeachOverlayController.flashTapAt(cx, cy, tapLbl)
                        return true
                    }
                    if (!rect.isEmpty) {
                        return dispatchTap(svc, rect.exactCenterX(), rect.exactCenterY(), tapLbl)
                    }
                }
                if (SystemClock.elapsedRealtime() >= deadline) break
                delay(FAST_POLL_MS)
            }
        }
        if (fallbackX >= 0 && fallbackY >= 0) {
            val tapLbl = cleanText.ifBlank { cleanId.substringAfter(":id/", cleanId) }.ifBlank { "Tap" }
            return dispatchTap(svc, fallbackX.toFloat(), fallbackY.toFloat(), tapLbl)
        }
        if (hasQuery) {
            val qLow = cleanText.lowercase()
            val idLow = cleanId.lowercase()
            val hotHit = LiveDomIndex.getHotSnapshot(maxAgeMs = 1500L, maxElements = 110, forceFresh = false)
                .nodes
                .firstOrNull { n ->
                    (idLow.isNotEmpty() && n.fullViewId.lowercase().contains(idLow)) ||
                        (qLow.isNotEmpty() && (n.text.equals(qLow, true) || n.desc.equals(qLow, true) || n.shortId.equals(qLow, true)))
                }
            if (hotHit != null) {
                val tapLbl = cleanText.ifBlank { hotHit.shortId }.ifBlank { "HotTap" }
                return dispatchTap(svc, hotHit.cx.toFloat(), hotHit.cy.toFloat(), tapLbl)
            }
        }
        return false
    }

    private suspend fun inputTextToFocusedOrEditable(
        svc: AccessibilityService,
        text: String,
        submit: Boolean,
        waitBudgetMs: Long = 1000L
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + waitBudgetMs.coerceIn(80L, 1500L)
        var target: AccessibilityNodeInfo? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = foregroundRoot(svc)
            if (root != null) {
                target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
                if (target != null) break
            }
            delay(FAST_POLL_MS)
        }
        val focused = target ?: return false
        focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submit) {
            val enterOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else false
            if (!enterOk) ShizukuShell.runFast("input keyevent 66")
        }
        return ok
    }

    private suspend fun waitForNode(svc: AccessibilityService, query: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(80L, 12_000L)
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = foregroundRoot(svc)
            if (root != null && findMatchingNode(root, query, query) != null) return true
            delay(FAST_POLL_MS)
        }
        return false
    }

    private fun isClickableOrParent(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun symbolAliases(qLow: String): List<String> = when (qLow) {
        "plus", "add" -> listOf("+", "plus")
        "minus", "subtract" -> listOf("−", "-", "minus")
        "multiply", "times" -> listOf("×", "*", "multiply")
        "divide", "divided" -> listOf("÷", "/", "divide")
        "equals", "equal" -> listOf("=", "equals")
        "point", "dot" -> listOf(".", "point")
        "percent" -> listOf("%", "percent")
        "clear", "ac" -> listOf("ac", "c", "clear")
        else -> emptyList()
    }

    private fun scoreCandidateNode(n: AccessibilityNodeInfo, qLow: String, aliases: List<String>): Int {
        val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
        val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        var matchScore = 0
        if (t == qLow || d == qLow) {
            matchScore = 60
        } else if (aliases.isNotEmpty() && (aliases.any { it == t || it == d })) {
            matchScore = 58
        } else if (t.contains(qLow) || d.contains(qLow)) {
            matchScore = 30
        } else if (aliases.isNotEmpty() && aliases.any { t.contains(it) || d.contains(it) }) {
            matchScore = 25
        }
        if (matchScore == 0) return 0
        var s = matchScore
        if (n.isVisibleToUser) s += 20
        if (isClickableOrParent(n)) s += 25
        return s
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, text: String, viewId: String): AccessibilityNodeInfo? {
        if (viewId.isNotEmpty() && viewId.contains(":id/")) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            if (!byId.isNullOrEmpty()) {
                return byId.firstOrNull { it.isVisibleToUser && isClickableOrParent(it) }
                    ?: byId.firstOrNull { it.isVisibleToUser }
                    ?: byId.first()
            }
        }
        val qLow = text.trim().lowercase()
        val aliases = if (qLow.isNotEmpty()) symbolAliases(qLow) else emptyList()
        if (qLow.isNotEmpty()) {
            val byText = runCatching { root.findAccessibilityNodeInfosByText(text) }.getOrNull()
            if (!byText.isNullOrEmpty()) {
                var best: AccessibilityNodeInfo? = null
                var bestScore = -1
                for (n in byText) {
                    val sc = scoreCandidateNode(n, qLow, aliases)
                    if (sc > bestScore) {
                        bestScore = sc
                        best = n
                    }
                }
                if (best != null && bestScore >= 45) return best
            }
        }
        // BFS fallback checking contentDescription, operator aliases & partial viewId
        val idLow = viewId.trim().lowercase()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        while (queue.isNotEmpty() && visited < 1800) {
            val n = queue.removeFirst()
            visited++
            if (qLow.isNotEmpty()) {
                val sc = scoreCandidateNode(n, qLow, aliases)
                if (sc > bestScore) {
                    bestScore = sc
                    best = n
                    if (sc >= 100) return n
                }
            }
            if (idLow.isNotEmpty()) {
                val vid = n.viewIdResourceName?.lowercase().orEmpty()
                if (vid.contains(idLow)) {
                    val sc = 40 + (if (n.isVisibleToUser) 20 else 0) + (if (isClickableOrParent(n)) 25 else 0)
                    if (sc > bestScore) {
                        bestScore = sc
                        best = n
                    }
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return best
    }

    private fun findFirstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 300) {
            val n = queue.removeFirst()
            visited++
            if (n.isEditable && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
        }
        return null
    }

    suspend fun dispatchTap(svc: AccessibilityService, x: Float, y: Float, label: String = ""): Boolean {
        TeachOverlayController.flashTapAt(x, y, label)
        val path = Path().apply { moveTo(x, y) }
        val fg = currentForegroundPackage().lowercase()
        val dur = if (fg.contains("brave") || fg.contains("chrome") || fg.contains("webview") || label.startsWith("OCR")) {
            35L
        } else {
            FAST_TAP_DURATION_MS
        }
        return dispatchStroke(svc, path, dur)
    }

    fun domHash64(): Long = LiveDomIndex.currentDomHash64()

    fun resolveDomElement(domId: Int): DomElement? {
        LiveDomIndex.resolveFusedNode(domId)?.let { return it.toLegacyDomElement() }
        return lastDomSnapshot?.elements?.firstOrNull { it.index == domId }
    }

    fun domElementToStep(el: DomElement): MacroStep {
        if (el.codeName.startsWith("OCR:")) {
            return MacroStep.ClickCoordinates(el.cx, el.cy)
        }
        val label = el.text.ifBlank { el.contentDesc }
        return if (el.fullViewId.isNotBlank() || label.isNotBlank()) {
            MacroStep.ClickByTextOrId(
                text = label,
                viewId = el.fullViewId,
                fallbackX = el.cx,
                fallbackY = el.cy
            )
        } else {
            MacroStep.ClickCoordinates(el.cx, el.cy)
        }
    }

    /**
     * Executes a multi-step list at bare-metal local speed (8ms taps, 12ms polls, 12ms gap)
     * so Gemini Live gets the exact same execution speed as Fastest Mode with zero round-trips between steps.
     */
    suspend fun waitForPackageRam(expectedPkgOrLabel: String, prevPkg: String, timeoutMs: Long = 550L): Boolean {
        val needle = expectedPkgOrLabel.trim().lowercase()
        if (needle.isEmpty()) return true
        val prev = prevPkg.trim().lowercase()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(80L, 2500L)
        while (SystemClock.elapsedRealtime() < deadline) {
            val cur = MyAccessibilityService.lastPackage.trim().lowercase()
            if (cur.isNotEmpty() && cur != "(none)" && cur != SYSTEMUI_PKG && cur != SELF_PKG) {
                if (cur == needle || cur.contains(needle)) return true
                if (cur != prev && !cur.contains("launcher")) return true
            }
            delay(FAST_POLL_MS)
        }
        return false
    }

    suspend fun executeFastBatch(steps: List<MacroStep>): Pair<Boolean, List<MacroStep>> {
        val executed = ArrayList<MacroStep>(steps.size)
        var justOpenedTarget: String? = null
        var prevPkgBeforeOpen = ""
        var prevWasUiTransition = false
        isBatchRunning = true
        try {
            for ((idx, step) in steps.withIndex()) {
                if (justOpenedTarget != null &&
                    (step is MacroStep.ClickByTextOrId || step is MacroStep.ClickCoordinates ||
                        step is MacroStep.InputText || step is MacroStep.Scroll)
                ) {
                    waitForPackageRam(justOpenedTarget, prevPkgBeforeOpen, timeoutMs = 550L)
                    if (step is MacroStep.ClickCoordinates) delay(120L)
                    prevWasUiTransition = true
                }
                val waitBudget = when {
                    prevWasUiTransition && step is MacroStep.ClickByTextOrId && step.fallbackX >= 0 && step.fallbackY >= 0 -> 450L
                    step is MacroStep.ClickByTextOrId && step.fallbackX >= 0 && step.fallbackY >= 0 -> 0L
                    prevWasUiTransition -> 1100L
                    else -> 160L
                }
                val pkgBefore = currentForegroundPackage()
                val hashBefore = LiveDomIndex.currentDomHash64()
                val stepT0 = SystemClock.elapsedRealtimeNanos()
                val ok = runCatching { executeStep(step, waitBudgetMs = waitBudget) }.getOrDefault(false)
                val stepUs = ((SystemClock.elapsedRealtimeNanos() - stepT0) / 1000L).toInt().coerceAtLeast(1)
                val (tx, ty) = when (step) {
                    is MacroStep.ClickCoordinates -> step.x to step.y
                    is MacroStep.ClickByTextOrId -> step.fallbackX to step.fallbackY
                    else -> -1 to -1
                }
                ActionHistoryRing.record(
                    turnGen = GeminiLiveVoiceSession.currentTurnGen(),
                    opcode = step.summary(),
                    label = step.summary(),
                    tx = tx,
                    ty = ty,
                    pkgBefore = pkgBefore,
                    pkgAfter = currentForegroundPackage(),
                    domHashBefore = hashBefore,
                    domHashAfter = LiveDomIndex.currentDomHash64(),
                    execUs = stepUs,
                    ok = ok
                )
                Log.i(TAG, "FAST-BATCH [${idx + 1}/${steps.size}] ${step.summary()} -> ok=$ok")
                if (!ok) return false to executed
                executed.add(step)
                if (step is MacroStep.OpenApp) {
                    justOpenedTarget = step.packageName.ifBlank { step.appLabel }
                    prevPkgBeforeOpen = pkgBefore
                    prevWasUiTransition = true
                } else {
                    justOpenedTarget = null
                    prevWasUiTransition = step is MacroStep.ClickByTextOrId ||
                        step is MacroStep.ClickCoordinates ||
                        step is MacroStep.Back ||
                        step is MacroStep.Home ||
                        (step is MacroStep.SystemAction && step.op in DIRECT_UI_OPS)
                }
            }
            return true to executed
        } finally {
            isBatchRunning = false
        }
    }

    fun domSignature(s: DomSnapshot?): Int {
        if (s == null) return 0
        var h = s.activePkg.hashCode()
        for (el in s.elements) {
            h = h * 31 + el.shortCode.hashCode()
            h = h * 31 + el.text.hashCode()
        }
        return h * 31 + s.elements.size
    }

    /**
     * Waits (<= maxMs) until the UI changed vs sigBefore AND is stable across two polls with real content,
     * so the fresh D: returned to Gemini reflects the new screen instead of the pre-tap one.
     */
    suspend fun awaitUiChangedFast(
        sigBefore: Int,
        maxMs: Long = 100L,
        minElements: Int = 4,
        maxElements: Int = 45
    ): DomSnapshot {
        val deadline = SystemClock.elapsedRealtime() + maxMs.coerceAtLeast(10L)
        var latest = scrapeFullDom(maxElements = maxElements, publishToOverlay = false, buildDump = false)
        while (true) {
            val sig = domSignature(latest)
            if (sig != sigBefore && latest.elements.size >= minElements) return latest
            if (SystemClock.elapsedRealtime() >= deadline) return latest
            delay(10L)
            latest = scrapeFullDom(maxElements = maxElements, publishToOverlay = false, buildDump = false)
        }
    }

    suspend fun awaitUiSettled(sigBefore: Int, maxMs: Long = 150L, minElements: Int = 4) {
        awaitUiChangedFast(sigBefore, maxMs = maxMs, minElements = minElements)
    }

    fun warmHotDomAsync(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastWarmScheduleMs < 110L) return
        lastWarmScheduleMs = now
        hotDomExec.execute {
            runCatching { scrapeFullDom(maxElements = 95, publishToOverlay = false) }
        }
    }

    fun getHotDomFast(maxAgeMs: Long = 350L, maxElements: Int = 95, buildDump: Boolean = true): DomSnapshot {
        val cached = lastDomSnapshot
        val age = SystemClock.elapsedRealtime() - lastDomUpdatedAtMs
        val curPkg = currentForegroundPackage()
        if (cached != null && age in 0L..maxAgeMs && cached.elements.isNotEmpty() &&
            (!buildDump || cached.neuralDump.isNotEmpty()) &&
            (curPkg.isEmpty() || curPkg == cached.activePkg)
        ) {
            return cached
        }
        return scrapeFullDom(maxElements = maxElements, publishToOverlay = false, buildDump = buildDump)
    }

    fun currentForegroundPackage(): String {
        val svc = MyAccessibilityService.instance
        val live = if (svc != null) {
            runCatching { foregroundRoot(svc)?.packageName?.toString().orEmpty() }.getOrDefault("")
        } else ""
        if (live.isNotBlank()) return live
        val last = MyAccessibilityService.lastPackage
        return if (last == SYSTEMUI_PKG) "" else last
    }

    /**
     * Non-suspending <15ms bare-metal local reflex tap for a pre-matched Hot DOM element.
     * Tries instant ACTION_CLICK on matching live node first (1-3ms), then falls back to an 8ms GestureDescription tap.
     */
    fun executeDomElementReflex(el: DomElement): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        val root = foregroundRoot(svc)
        val rect = Rect()

        if (root != null) {
            val targetNode = findLiveNodeNear(root, el, rect)
            if (targetNode != null) {
                var clickable: AccessibilityNodeInfo? = targetNode
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent
                }
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    TeachOverlayController.flashTapAt(el.cx.toFloat(), el.cy.toFloat(), "HOT-DOM · ${el.shortCode}")
                    mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 140L)
                    return true to "HOT-DOM-CLICK"
                }
            }
        }

        val path = Path().apply { moveTo(el.cx.toFloat(), el.cy.toFloat()) }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, FAST_TAP_DURATION_MS))
            .build()
        val dispatched = runCatching { svc.dispatchGesture(gd, null, null) }.getOrDefault(false)
        if (dispatched) {
            TeachOverlayController.flashTapAt(el.cx.toFloat(), el.cy.toFloat(), "HOT-DOM · ${el.shortCode}")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 140L)
            return true to "HOT-DOM-TAP"
        }
        return false to "dispatch_failed"
    }

    private fun findLiveNodeNear(
        root: AccessibilityNodeInfo,
        el: DomElement,
        scratchRect: Rect
    ): AccessibilityNodeInfo? {
        fun pickClosest(nodes: List<AccessibilityNodeInfo>?): AccessibilityNodeInfo? {
            if (nodes.isNullOrEmpty()) return null
            if (nodes.size == 1) return nodes[0]
            var best: AccessibilityNodeInfo? = null
            var bestDist = Int.MAX_VALUE
            for (n in nodes) {
                n.getBoundsInScreen(scratchRect)
                val dx = scratchRect.centerX() - el.cx
                val dy = scratchRect.centerY() - el.cy
                val d = dx * dx + dy * dy
                if (d < bestDist) {
                    bestDist = d
                    best = n
                }
            }
            return best
        }

        if (el.fullViewId.contains(":id/")) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(el.fullViewId) }.getOrNull()
            pickClosest(byId)?.let { return it }
        }
        if (el.text.isNotEmpty()) {
            val byText = runCatching { root.findAccessibilityNodeInfosByText(el.text) }.getOrNull()
            pickClosest(byText)?.let { return it }
        }
        return null
    }

    fun hasEditableFieldFast(): Boolean {
        val cached = lastDomSnapshot
        if (cached != null && (SystemClock.elapsedRealtime() - lastDomUpdatedAtMs) < 500L) {
            if (cached.elements.any { it.editable }) return true
        }
        val root = MyAccessibilityService.instance?.rootInActiveWindow ?: return false
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != null || findFirstEditable(root) != null
    }

    fun executeScrollReflex(swipeDir: String, label: String): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        val dm = svc.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val path = Path()
        when (swipeDir.lowercase()) {
            "up" -> { path.moveTo(w * 0.5f, h * 0.74f); path.lineTo(w * 0.5f, h * 0.24f) }
            "down" -> { path.moveTo(w * 0.5f, h * 0.26f); path.lineTo(w * 0.5f, h * 0.76f) }
            "left" -> { path.moveTo(w * 0.82f, h * 0.5f); path.lineTo(w * 0.18f, h * 0.5f) }
            else -> { path.moveTo(w * 0.18f, h * 0.5f); path.lineTo(w * 0.82f, h * 0.5f) }
        }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, FAST_SWIPE_DURATION_MS))
            .build()
        val ok = runCatching { svc.dispatchGesture(gd, null, null) }.getOrDefault(false)
        if (ok) {
            TeachOverlayController.flashFastestTask(label, "HOT-SCROLL")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 180L)
        }
        return ok to if (ok) "HOT-SCROLL" else "dispatch_failed"
    }

    fun executeGlobalNavReflex(actionId: Int, label: String): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        val ok = runCatching { svc.performGlobalAction(actionId) }.getOrDefault(false)
        if (ok) {
            TeachOverlayController.flashFastestTask(label, "HOT-NAV")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 150L)
        }
        return ok to if (ok) "HOT-NAV" else "global_action_failed"
    }

    fun executeTypeTextReflex(text: String, submit: Boolean): Pair<Boolean, String> {
        val ctx = MyAccessibilityService.instance ?: return false to "a11y_offline"
        return executeWriteOrSearchHotCache(ctx, appHint = "", text = text, isSearch = false, submit = submit)
    }

    /**
     * Bare-metal Hot Cache writing & searching engine:
     * 1) For Maps/YouTube/Browser/PlayStore searches, fires direct OS deep-link/route intent (~15ms, zero UI taps).
     * 2) For any other app, launches app if hinted, auto-clicks its Hot DOM search/input bar if needed,
     *    and injects text directly via ACTION_SET_TEXT + IME_ENTER/Enter in local Hot Cache.
     */
    fun executeWriteOrSearchHotCache(
        ctx: Context,
        appHint: String,
        text: String,
        isSearch: Boolean,
        submit: Boolean
    ): Pair<Boolean, String> {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return false to "empty_text"

        val hintLow = appHint.trim().lowercase()
        val fgPkg = currentForegroundPackage().lowercase()
        val effectiveApp = hintLow.ifBlank { fgPkg }

        // 1) Direct bare-metal OS intent shortcuts for high-frequency search/route apps (~10-15ms!)
        if (isSearch) {
            when {
                effectiveApp.contains("maps") || effectiveApp == "map" -> {
                    val res = CommandRouter.executeDirectSystem(
                        ctx.applicationContext,
                        ActionSpec.DirectSystemAction(SystemOp.MAPS_SEARCH, target = cleanText)
                    )
                    val ok = !res.startsWith("err:")
                    if (ok) {
                        TeachOverlayController.flashFastestTask("Maps: ${cleanText.take(26)}", "HOT-MAPS")
                        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 260L)
                    }
                    return ok to "HOT-MAPS"
                }
                effectiveApp.contains("youtube.music") || effectiveApp.contains("yt music") || effectiveApp.contains("youtube music") -> {
                    val res = CommandRouter.executeDirectSystem(
                        ctx.applicationContext,
                        ActionSpec.DirectSystemAction(SystemOp.APP_SEARCH, target = "com.google.android.apps.youtube.music", value = cleanText)
                    )
                    val ok = !res.startsWith("err:")
                    if (ok) {
                        TeachOverlayController.flashFastestTask("YT Music: ${cleanText.take(24)}", "HOT-SEARCH")
                        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 260L)
                    }
                    return ok to "HOT-YT-MUSIC"
                }
                effectiveApp.contains("youtube") || effectiveApp == "yt" -> {
                    val res = CommandRouter.executeDirectSystem(
                        ctx.applicationContext,
                        ActionSpec.DirectSystemAction(SystemOp.APP_SEARCH, target = "com.google.android.youtube", value = cleanText)
                    )
                    val ok = !res.startsWith("err:")
                    if (ok) {
                        TeachOverlayController.flashFastestTask("YouTube: ${cleanText.take(24)}", "HOT-SEARCH")
                        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 260L)
                    }
                    return ok to "HOT-YOUTUBE"
                }
                effectiveApp.contains("play") || effectiveApp.contains("vending") -> {
                    val res = CommandRouter.executeDirectSystem(
                        ctx.applicationContext,
                        ActionSpec.DirectSystemAction(SystemOp.APP_SEARCH, target = "com.android.vending", value = cleanText)
                    )
                    val ok = !res.startsWith("err:")
                    if (ok) {
                        TeachOverlayController.flashFastestTask("Play: ${cleanText.take(24)}", "HOT-SEARCH")
                        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 260L)
                    }
                    return ok to "HOT-PLAY"
                }
                effectiveApp.contains("brave") || effectiveApp.contains("chrome") || effectiveApp == "google" -> {
                    val res = CommandRouter.executeDirectSystem(
                        ctx.applicationContext,
                        ActionSpec.DirectSystemAction(SystemOp.APP_SEARCH, target = effectiveApp, value = cleanText)
                    )
                    val ok = !res.startsWith("err:")
                    if (ok) {
                        TeachOverlayController.flashFastestTask("Search: ${cleanText.take(24)}", "HOT-WEB")
                        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 260L)
                    }
                    return ok to "HOT-WEB"
                }
            }
        }

        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"

        // 2) If an explicit app was hinted and isn't foreground yet, launch via pre-warmed intent & wait up to 1s
        if (hintLow.isNotEmpty() && !fgPkg.contains(hintLow)) {
            val launch = CommandRegistry.resolvePreWarmedIntent(hintLow)
            if (launch != null) {
                runCatching { ctx.applicationContext.startActivity(launch) }
                val targetPkg = launch.component?.packageName?.lowercase().orEmpty().ifBlank { hintLow }
                val deadline = SystemClock.elapsedRealtime() + 600L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val cur = currentForegroundPackage().lowercase()
                    if (cur.isNotEmpty() && (cur == targetPkg || cur.contains(hintLow) || cur != fgPkg)) break
                    runCatching { Thread.sleep(6L) }
                }
            }
        }

        // 3) Check if an editable field is already ready in the active window
        var editable = findActiveEditableBlocking(svc, timeoutMs = 80L)

        // 3b) Chatter guard: casual speech misheard as "write ..." must not trigger a blind
        // trigger-click + 900ms wait. With no app hint and no ready field, only short payloads may auto-open an input.
        if (editable == null && hintLow.isEmpty() && !isSearch) {
            val wordCount = cleanText.split(Regex("\\s+")).size
            if (wordCount > 6) {
                Log.i(TAG, "HOT-WRITE-CACHE SKIP chatter ($wordCount words, no editable, no appHint)")
                return false to "no_editable"
            }
        }

        // 4) No editable field yet -> auto-click the best search/input trigger from Hot DOM and wait for EditText
        if (editable == null) {
            val dom = scrapeFullDom(maxElements = 95, publishToOverlay = false, buildDump = false)
            val trigger = findBestInputTrigger(dom.elements, preferSearch = isSearch)
            if (trigger != null) {
                executeDomElementReflex(trigger)
                editable = findActiveEditableBlocking(svc, timeoutMs = 550L)
            }
        }

        val targetNode = editable ?: return false to "no_editable"
        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanText)
        }
        val ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return false to "set_text_failed"

        if (submit || isSearch) {
            val enterOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else false
            if (!enterOk) ShizukuShell.runFast("input keyevent 66")
        }

        val tag = if (isSearch) "HOT-SEARCH" else if (submit) "HOT-TYPE+ENTER" else "HOT-TYPE"
        TeachOverlayController.flashFastestTask("Write \"${cleanText.take(24)}\"", tag)
        mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 160L)
        return true to tag
    }

    private fun findActiveEditableBlocking(svc: AccessibilityService, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(0L, 1500L)
        while (true) {
            val root = foregroundRoot(svc)
            if (root != null) {
                val hit = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
                if (hit != null) return hit
            }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            runCatching { Thread.sleep(5L) }
        }
    }

    private fun findBestInputTrigger(elements: List<DomElement>, preferSearch: Boolean): DomElement? {
        var best: DomElement? = null
        var bestScore = 0
        for (el in elements) {
            if (!el.clickable && !el.editable) continue
            val blob = "${el.shortCode} ${el.text} ${el.contentDesc} ${el.hintText}".lowercase()
            var score = 0
            if (el.editable) score += 60
            if (preferSearch) {
                if (blob.contains("search_box") || blob.contains("search_bar") || blob.contains("search here") || blob.contains("search_omnibox")) score += 55
                else if (blob.contains("url_bar") || blob.contains("search_button") || blob.contains("search")) score += 45
                else if (blob.contains("find") || blob.contains("query")) score += 30
            } else {
                if (blob.contains("message") || blob.contains("type") || blob.contains("input") || blob.contains("compose") || blob.contains("write") || blob.contains("url_bar")) score += 48
                else if (blob.contains("search") || blob.contains("comment") || blob.contains("reply")) score += 35
            }
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return if (bestScore >= 30) best else null
    }

    fun executeClearTextReflex(): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        val root = svc.rootInActiveWindow ?: return false to "no_window"
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false to "no_editable"
        focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            TeachOverlayController.flashFastestTask("Clear text", "HOT-CLEAR")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 140L)
        }
        return ok to if (ok) "HOT-CLEAR" else "clear_failed"
    }

    fun executePressEnterReflex(): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        var ok = false
        val root = svc.rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ok = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        if (ShizukuShell.runFast("input keyevent 66")) ok = true
        if (ok) {
            TeachOverlayController.flashFastestTask("Enter", "HOT-KEY")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 140L)
        }
        return ok to if (ok) "HOT-KEY" else "enter_failed"
    }

    fun executeBackspaceReflex(): Pair<Boolean, String> {
        val ok = ShizukuShell.runFast("input keyevent 67")
        if (ok) {
            TeachOverlayController.flashFastestTask("Backspace", "HOT-KEY")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 120L)
        }
        return ok to if (ok) "HOT-KEY" else "backspace_failed"
    }

    fun executeClipboardReflex(op: String, label: String = ""): Pair<Boolean, String> {
        val svc = MyAccessibilityService.instance ?: return false to "a11y_offline"
        val root = svc.rootInActiveWindow ?: return false to "no_window"
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return false to "no_target_node"

        fun selectAllOnNode(target: AccessibilityNodeInfo): Boolean {
            val len = target.text?.length ?: 0
            if (len <= 0) return false
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
            }
            return target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
        }

        val ok = when (op.lowercase()) {
            "select_all" -> {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                selectAllOnNode(node)
            }
            "copy" -> {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val hadSel = node.textSelectionStart >= 0 && node.textSelectionEnd > node.textSelectionStart
                if (!hadSel) selectAllOnNode(node)
                node.performAction(AccessibilityNodeInfo.ACTION_COPY)
            }
            "cut" -> {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val hadSel = node.textSelectionStart >= 0 && node.textSelectionEnd > node.textSelectionStart
                if (!hadSel) selectAllOnNode(node)
                node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            }
            "paste" -> {
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            else -> false
        }
        if (ok) {
            TeachOverlayController.flashFastestTask(label.ifBlank { op.uppercase() }, "HOT-CLIP")
            mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 120L)
        }
        return ok to if (ok) "HOT-CLIP" else "clip_${op}_failed"
    }

    fun executeHardwareControlReflex(
        ctx: Context,
        op: SystemOp,
        target: String = "",
        value: String = "",
        label: String = ""
    ): Pair<Boolean, String> {
        val res = CommandRouter.executeDirectSystem(ctx.applicationContext, ActionSpec.DirectSystemAction(op, target, value))
        val ok = !res.startsWith("err:") && res != "no_audio_mgr" && res != "a11y_offline" && res != "need_write_settings"
        if (ok) {
            TeachOverlayController.flashFastestTask(label.ifBlank { op.label }, "HOT-CTRL")
            if (op == SystemOp.OPEN_URL || op == SystemOp.GLOBAL_QUICK_SETTINGS || op == SystemOp.GLOBAL_DISMISS_SHADE) {
                mainHandler.postDelayed({ warmHotDomAsync(force = true) }, 180L)
            }
        }
        return ok to res
    }

    private val YT_DURATION_RE = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b|\\d+\\s*(?:minutes?|seconds?)\\s*(?:,|-|and)", RegexOption.IGNORE_CASE)
    private val YT_SKIP_RE = Regex("shorts|sponsored|advert", RegexOption.IGNORE_CASE)

    @Volatile private var lastWatchTapTop = -1

    /** Real touch (45ms). Chromium ignores ACTION_CLICK / 2ms taps on web links, so web content needs a genuine gesture. */
    private fun realTapWeb(svc: AccessibilityService, x: Float, y: Float, durationMs: Long = 45L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gd = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        val ok = runCatching { svc.dispatchGesture(gd, null, null) }.getOrDefault(false)
        if (ok) TeachOverlayController.flashTapAt(x, y, "YT-PLAY")
        return ok
    }

    /** Top Y of the highest visible /watch link in Brave, or -1 when none. */
    private fun topWatchLinkTop(h: Int): Int {
        val svc = MyAccessibilityService.instance ?: return -1
        val root = foregroundRoot(svc) ?: return -1
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val r = Rect()
        val minY = (h * 0.12f).toInt()
        var visited = 0
        var best = -1
        while (queue.isNotEmpty() && visited < 2500) {
            val n = queue.removeFirst()
            visited++
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
            if (!n.isVisibleToUser) continue
            val url = runCatching { n.extras?.getCharSequence("AccessibilityNodeInfo.targetUrl")?.toString() }
                .getOrNull().orEmpty()
            if (!url.contains("/watch")) continue
            n.getBoundsInScreen(r)
            if (r.isEmpty || r.top < minY || r.top >= h) continue
            if (best == -1 || r.top < best) best = r.top
        }
        return best
    }

    /** True once the results list is gone / changed (topmost /watch link moved away from prevTop). */
    private fun waitLeftResults(prevTop: Int, h: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        runCatching { Thread.sleep(220L) }
        while (SystemClock.elapsedRealtime() < deadline) {
            if (topWatchLinkTop(h) != prevTop) return true
            runCatching { Thread.sleep(90L) }
        }
        return false
    }

    /** On the watch page: if the player shows "Play" tap it; if it shows "Pause" it is already playing. */
    private fun ensurePlayingInBrave(h: Int, timeoutMs: Long) {
        val svc = MyAccessibilityService.instance ?: return
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val r = Rect()
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = foregroundRoot(svc)
            if (root != null) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 1500) {
                    val n = queue.removeFirst()
                    visited++
                    for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
                    if (!n.isVisibleToUser) continue
                    val d = ((n.contentDescription?.toString().orEmpty()) + " " + (n.text?.toString().orEmpty()))
                        .trim().lowercase()
                    if (d.isEmpty() || d.length > 24) continue
                    n.getBoundsInScreen(r)
                    if (r.isEmpty || r.top > h * 0.5f) continue
                    if (d.contains("pause video") || d == "pause") {
                        Log.i(TAG, "PLAY-RULE player already playing")
                        return
                    }
                    if (d.contains("play video") || d == "play") {
                        realTapWeb(svc, r.exactCenterX(), r.exactCenterY())
                        Log.i(TAG, "PLAY-RULE tapped player Play button")
                        return
                    }
                }
            }
            runCatching { Thread.sleep(150L) }
        }
        Log.i(TAG, "PLAY-RULE no play/pause control seen (assuming autoplay)")
    }

    /**
     * Primary pick: Chromium exposes each web link's destination in node extras ("AccessibilityNodeInfo.targetUrl").
     * Click the topmost visible link whose URL is a /watch video (shorts use /shorts/, so they are skipped).
     */
    private fun tapFirstYoutubeWatchLink(h: Int): Boolean {
        val svc = MyAccessibilityService.instance ?: return false
        val root = foregroundRoot(svc) ?: return false
        if (root.packageName?.toString()?.contains("brave", ignoreCase = true) != true) return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val r = Rect()
        val minY = (h * 0.12f).toInt()
        var visited = 0
        var best: AccessibilityNodeInfo? = null
        var bestTop = Int.MAX_VALUE
        var bestCx = 0
        var bestCy = 0
        while (queue.isNotEmpty() && visited < 2500) {
            val n = queue.removeFirst()
            visited++
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
            if (!n.isVisibleToUser) continue
            val url = runCatching { n.extras?.getCharSequence("AccessibilityNodeInfo.targetUrl")?.toString() }
                .getOrNull().orEmpty()
            if (url.isEmpty() || !url.contains("/watch")) continue
            n.getBoundsInScreen(r)
            if (r.isEmpty || r.top < minY || r.top >= h) continue
            if (r.top < bestTop) {
                bestTop = r.top
                best = n
                bestCx = r.centerX()
                bestCy = r.centerY()
            }
        }
        if (best == null) return false
        val ok = realTapWeb(svc, bestCx.toFloat(), bestCy.toFloat())
        Log.i(TAG, "PLAY-RULE watch-link TOUCH($bestCx,$bestCy) top=$bestTop ok=$ok visited=$visited")
        if (ok) lastWatchTapTop = bestTop
        return ok
    }

    /** Fallback pick: topmost sizeable tappable card below the header (clickable not required, short title links allowed). */
    private fun pickFirstYoutubeVideo(els: List<DomElement>, w: Int, h: Int): DomElement? {
        val minY = h * 0.18f
        val maxY = h * 0.96f
        var withDuration: DomElement? = null
        var anyCard: DomElement? = null
        for (el in els) {
            if (!el.packageName.contains("brave", ignoreCase = true)) continue
            if (el.editable) continue
            if (!el.clickable && el.text.isEmpty() && el.contentDesc.isEmpty()) continue
            if (el.bounds.width() < w * 0.40f || el.bounds.height() < h * 0.035f) continue
            if (el.cy < minY || el.cy > maxY) continue
            val blob = "${el.text} ${el.contentDesc}"
            if (YT_SKIP_RE.containsMatchIn(blob)) continue
            if (anyCard == null || el.bounds.top < anyCard.bounds.top) anyCard = el
            if (YT_DURATION_RE.containsMatchIn(blob) && (withDuration == null || el.bounds.top < withDuration.bounds.top)) {
                withDuration = el
            }
        }
        return withDuration ?: anyCard
    }

    /**
     * Blocking (called from the direct/macro executor threads): waits for the YouTube results in Brave
     * and taps the first video. Returns (ok, tag).
     */
    fun playFirstYoutubeResultInBrave(query: String, timeoutMs: Long = 6000L): Pair<Boolean, String> {
        val (w, h) = screenDimensions()
        val hint = query.trim().lowercase().split(Regex("\\s+")).firstOrNull { it.length >= 3 }.orEmpty()
        val t0 = SystemClock.elapsedRealtime()
        val deadline = t0 + timeoutMs.coerceIn(1000L, 12_000L)
        runCatching { Thread.sleep(250L) }
        while (SystemClock.elapsedRealtime() < deadline) {
            val snap = scrapeFullDom(maxElements = 120, publishToOverlay = false, buildDump = false)
            if (snap.activePkg.contains("brave", ignoreCase = true) && snap.elements.size >= 6) {
                val hintSeen = hint.isEmpty() || snap.elements.any {
                    it.text.lowercase().contains(hint) || it.contentDesc.lowercase().contains(hint)
                }
                val relaxed = SystemClock.elapsedRealtime() - t0 >= 2800L
                if (hintSeen || relaxed) {
                    if (tapFirstYoutubeWatchLink(h)) {
                        val tappedTop = lastWatchTapTop
                        if (!waitLeftResults(tappedTop, h, 1600L)) {
                            // Title link ignored the touch: tap the thumbnail that sits just above the title.
                            val svc = MyAccessibilityService.instance
                            if (svc != null) {
                                val ty = (tappedTop - h * 0.10f).coerceAtLeast(h * 0.20f)
                                realTapWeb(svc, w * 0.5f, ty)
                                Log.i(TAG, "PLAY-RULE retry thumbnail tap y=${ty.toInt()}")
                                waitLeftResults(tappedTop, h, 1600L)
                            }
                        }
                        ensurePlayingInBrave(h, 2500L)
                        TeachOverlayController.flashFastestTask("Play: ${query.take(24)}", "HOT-YT-PLAY")
                        Log.i(TAG, "PLAY-RULE played in ${SystemClock.elapsedRealtime() - t0}ms")
                        return true to "HOT-YT-PLAY"
                    }
                    val pick = pickFirstYoutubeVideo(snap.elements, w, h)
                    if (pick != null) {
                        val (ok, _) = executeDomElementReflex(pick)
                        if (ok) {
                            TeachOverlayController.flashFastestTask("Play: ${query.take(24)}", "HOT-YT-PLAY")
                            Log.i(TAG, "PLAY-RULE tapped first result '${pick.shortCode}' in ${SystemClock.elapsedRealtime() - t0}ms")
                            return true to "HOT-YT-PLAY"
                        }
                    }
                }
            }
            runCatching { Thread.sleep(120L) }
        }
        Log.w(TAG, "PLAY-RULE no playable result found for '$query'")
        lastDomSnapshot?.let { s ->
            Log.w(TAG, "PLAY-RULE DUMP pkg=${s.activePkg} n=${s.elements.size} screen=${s.screenW}x${s.screenH}")
            for (el in s.elements.take(30)) {
                Log.w(
                    TAG,
                    "PLAY-RULE DUMP #${el.index} ${el.className} c=${el.clickable} " +
                        "b=${el.bounds.left},${el.bounds.top},${el.bounds.right},${el.bounds.bottom} " +
                        "t='${el.text.take(30)}' d='${el.contentDesc.take(30)}'"
                )
            }
        }
        return false to "yt_result_not_found"
    }

    suspend fun dispatchSwipe(svc: AccessibilityService, direction: String): Boolean {
        val dm = svc.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val path = Path()
        when (direction.lowercase()) {
            "up" -> { path.moveTo(w * 0.5f, h * 0.72f); path.lineTo(w * 0.5f, h * 0.28f) }
            "down" -> { path.moveTo(w * 0.5f, h * 0.28f); path.lineTo(w * 0.5f, h * 0.72f) }
            "left" -> { path.moveTo(w * 0.80f, h * 0.5f); path.lineTo(w * 0.20f, h * 0.5f) }
            else -> { path.moveTo(w * 0.20f, h * 0.5f); path.lineTo(w * 0.80f, h * 0.5f) }
        }
        return dispatchStroke(svc, path, FAST_SWIPE_DURATION_MS)
    }

    private suspend fun dispatchStroke(svc: AccessibilityService, path: Path, durationMs: Long): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(maxOf(450L, durationMs + 350L)) {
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
        } ?: true

    fun screenDimensions(): Pair<Int, Int> {
        val dm = MyAccessibilityService.instance?.resources?.displayMetrics ?: return 1080 to 2400
        return dm.widthPixels to dm.heightPixels
    }

    fun scrapeFullDom(
        maxElements: Int = 260,
        publishToOverlay: Boolean = true,
        buildDump: Boolean = true
    ): DomSnapshot {
        val svc = MyAccessibilityService.instance
        if (svc == null) {
            return DomSnapshot(1080, 2400, "offline", emptyList(), "ACCESSIBILITY_NOT_CONNECTED")
        }
        val dm = svc.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        val activeRoot = foregroundRoot(svc)
        val activePkg = activeRoot?.packageName?.toString().orEmpty().ifBlank { currentForegroundPackage() }
        val skipSelf = activePkg.isNotBlank() && activePkg != SELF_PKG
        val skipSysUi = activePkg != SYSTEMUI_PKG

        val roots = ArrayList<AccessibilityNodeInfo>(8)
        if (activeRoot != null) roots.add(activeRoot)
        runCatching {
            val wins = svc.windows
            if (wins != null) {
                for (w in wins) {
                    val r = w.root ?: continue
                    val wPkg = r.packageName?.toString().orEmpty()
                    if (skipSelf && wPkg == SELF_PKG) continue
                    if (skipSysUi && wPkg == SYSTEMUI_PKG) continue
                    if (roots.none { it == r }) roots.add(r)
                }
            }
        }

        if (roots.isEmpty()) {
            val emptySnap = DomSnapshot(screenW, screenH, "none", emptyList(), "SCREEN=${screenW}x${screenH}\nNO_ACTIVE_WINDOW")
            lastDomSnapshot = emptySnap
            if (publishToOverlay) TeachOverlayController.updateDomElements(emptyList())
            return emptySnap
        }

        val collected = ArrayList<DomElement>(128)
        val seenRectKey = HashMap<String, Int>(256)
        val rect = Rect()
        val queue = ArrayDeque<AccessibilityNodeInfo>(256)
        for (r in roots) queue.addLast(r)

        val maxVisited = if (maxElements <= 60) 1800 else 3000
        var visited = 0
        while (queue.isNotEmpty() && visited < maxVisited) {
            val n = queue.removeFirst()
            visited++

            val childCount = n.childCount
            for (i in 0 until childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }

            if (!n.isVisibleToUser) continue
            val nodePkg = n.packageName?.toString().orEmpty()
            if (skipSelf && nodePkg == SELF_PKG) continue

            n.getBoundsInScreen(rect)
            if (rect.width() <= 2 || rect.height() <= 2) continue
            if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenW || rect.top >= screenH) continue

            val fullVid = n.viewIdResourceName?.trim().orEmpty()
            val shortVid = if (fullVid.contains(":id/")) fullVid.substringAfter(":id/") else fullVid
            val rawCls = n.className?.toString().orEmpty()
            val simpleCls = rawCls.substringAfterLast('.', rawCls).ifBlank { "View" }
            val txt = n.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                n.hintText?.toString()?.replace('\n', ' ')?.trim().orEmpty()
            } else ""

            val clickable = n.isClickable
            val editable = n.isEditable
            val scrollable = n.isScrollable
            val checkable = n.isCheckable
            val isLeaf = childCount == 0

            val meaningful = clickable || editable || scrollable || checkable ||
                fullVid.isNotEmpty() || txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || isLeaf
            if (!meaningful) continue

            val coversScreen = rect.width() >= (screenW * 0.96f) && rect.height() >= (screenH * 0.90f)
            if (coversScreen && !clickable && !editable && txt.isEmpty() && desc.isEmpty() && fullVid.isEmpty()) continue

            val codeName = when {
                fullVid.isNotEmpty() -> fullVid
                desc.isNotEmpty() -> "$simpleCls:${slugifyCode(desc)}"
                txt.isNotEmpty() -> "$simpleCls:${slugifyCode(txt)}"
                hint.isNotEmpty() -> "$simpleCls:${slugifyCode(hint)}"
                else -> simpleCls
            }
            val shortCode = when {
                shortVid.isNotEmpty() -> shortVid.take(22)
                desc.isNotEmpty() -> desc.take(18)
                txt.isNotEmpty() -> txt.take(18)
                hint.isNotEmpty() -> hint.take(18)
                else -> simpleCls.take(16)
            }

            val cx = rect.centerX().coerceIn(0, screenW - 1)
            val cy = rect.centerY().coerceIn(0, screenH - 1)
            val rectKey = "${rect.left / 4},${rect.top / 4},${rect.right / 4},${rect.bottom / 4}"

            val candidate = DomElement(
                index = 0,
                codeName = codeName,
                shortCode = shortCode,
                fullViewId = fullVid,
                className = simpleCls,
                packageName = nodePkg.ifBlank { activePkg },
                text = txt.take(60),
                contentDesc = desc.take(50),
                hintText = hint.take(40),
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                checkable = checkable,
                checked = n.isChecked,
                selected = n.isSelected,
                bounds = Rect(rect),
                cx = cx,
                cy = cy
            )

            val prevIdx = seenRectKey[rectKey]
            if (prevIdx != null) {
                val prev = collected[prevIdx]
                if (domRichnessScore(candidate) > domRichnessScore(prev)) {
                    collected[prevIdx] = candidate
                }
            } else {
                seenRectKey[rectKey] = collected.size
                collected.add(candidate)
            }
        }

        val ranked = collected
            .sortedWith(
                compareByDescending<DomElement> { it.clickable || it.editable || it.fullViewId.isNotEmpty() }
                    .thenBy { it.bounds.top / 24 }
                    .thenBy { it.bounds.left }
            )
            .take(maxElements.coerceIn(40, 400))
            .mapIndexed { idx, el -> el.copy(index = idx + 1) }

        val dumpStr = if (buildDump) {
            val sb = StringBuilder(ranked.size * 56 + 96)
            sb.append("SCR=").append(screenW).append('x').append(screenH)
                .append(" PKG=").append(activePkg.ifBlank { "unknown" })
                .append(" N=").append(ranked.size).append('\n')

            for (el in ranked) {
                val tag = when {
                    el.editable -> "E"
                    el.clickable -> "C"
                    el.scrollable -> "S"
                    else -> "T"
                }
                sb.append('#').append(el.index).append(tag).append(' ').append(el.shortCode)
                if (el.text.isNotEmpty() && !el.text.equals(el.shortCode, ignoreCase = true)) {
                    sb.append(" \"").append(el.text.take(32).replace('"', '\'')).append('"')
                } else if (el.contentDesc.isNotEmpty() && !el.contentDesc.equals(el.shortCode, ignoreCase = true)) {
                    sb.append(" \"").append(el.contentDesc.take(28).replace('"', '\'')).append('"')
                }
                sb.append('@').append(el.cx).append(',').append(el.cy).append('\n')
            }
            sb.toString()
        } else ""

        val snap = DomSnapshot(screenW, screenH, activePkg, ranked, dumpStr)
        lastDomSnapshot = snap
        lastDomUpdatedAtMs = SystemClock.elapsedRealtime()
        if (publishToOverlay) TeachOverlayController.updateDomElements(ranked)
        return snap
    }

    private fun domRichnessScore(el: DomElement): Int {
        var s = 0
        if (el.fullViewId.isNotEmpty()) s += 5
        if (el.editable) s += 4
        if (el.clickable) s += 3
        if (el.text.isNotEmpty()) s += 2
        if (el.contentDesc.isNotEmpty()) s += 2
        if (el.scrollable) s += 1
        return s
    }

    private fun slugifyCode(raw: String): String {
        val sb = StringBuilder(24)
        var lastUnder = false
        for (ch in raw.lowercase()) {
            if ((ch in 'a'..'z') || (ch in '0'..'9')) {
                sb.append(ch)
                lastUnder = false
            } else if (!lastUnder && sb.isNotEmpty()) {
                sb.append('_')
                lastUnder = true
            }
            if (sb.length >= 24) break
        }
        return sb.toString().trimEnd('_').ifBlank { "node" }
    }

    fun dumpCompactUiTree(maxNodes: Int = 95): String =
        getHotDomFast(maxAgeMs = 350L, maxElements = maxNodes).neuralDump

    suspend fun captureScreenshotBase64(maxSide: Int = 720, quality: Int = 55): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val svc = MyAccessibilityService.instance ?: return null
        return suspendCancellableCoroutine { cont ->
            runCatching {
                svc.takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExec, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val b64 = runCatching {
                            val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            if (bmp != null) {
                                val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                                val small = if (scale < 1f) {
                                    Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
                                } else bmp
                                val out = ByteArrayOutputStream()
                                small.compress(Bitmap.CompressFormat.JPEG, quality, out)
                                if (small !== bmp) small.recycle()
                                bmp.recycle()
                                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                            } else null
                        }.onFailure { Log.w(TAG, "Screenshot encode failed: ${it.message}") }.getOrNull()
                        runCatching { result.hardwareBuffer.close() }
                        if (cont.isActive) cont.resume(b64)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}