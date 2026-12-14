package com.selfpatch.app.context

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.automation.UiStateIndexer
import com.selfpatch.app.context.fb.UiFlags
import com.selfpatch.app.fastvoice.FastAccessibilityActuator
import kotlinx.coroutines.delay
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * LAYER 1: Always-Hot Event-Driven UI DOM Tree & Semantic Structural Graph.
 * Continuously coalesces Accessibility events on a background thread so multi-window
 * semantic DOM + visual screenshot state stay pre-warmed in RAM without stalling local audio.
 */
object LiveDomIndex {

    private const val SELF_PKG = "com.selfpatch.app"
    private const val SYSTEMUI_PKG = "com.android.systemui"
    private const val EVENT_COALESCE_MS = 45L
    private const val CONTENT_COALESCE_MS = 180L
    private const val CLEAN_CACHE_TTL_MS = 15_000L

    data class RichDomNode(
        val id: Int,
        val parentId: Int,
        val zLayer: Int,
        val windowType: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val cx: Int,
        val cy: Int,
        val nx: Int,
        val ny: Int,
        val flags: Int,
        val scrollMask: Int,
        val shortId: String,
        val fullViewId: String,
        val cls: String,
        val pkg: String,
        val text: String,
        val desc: String,
        val hint: String,
        val stateDesc: String,
        val targetUrl: String,
        val paneTitle: String = "",
        val colInfo: String = "",
        val rangeInfo: String = ""
    ) {
        val isOcrVirtual: Boolean get() = (flags and UiFlags.OCR_VIRTUAL) != 0
        val isClickable: Boolean get() = (flags and UiFlags.CLICKABLE) != 0
        val isEditable: Boolean get() = (flags and UiFlags.EDITABLE) != 0
        val isScrollable: Boolean get() = (flags and UiFlags.SCROLLABLE) != 0

        fun toLegacyDomElement(): FastAccessibilityActuator.DomElement =
            FastAccessibilityActuator.DomElement(
                index = id,
                codeName = if (isOcrVirtual) "OCR:$shortId" else fullViewId.ifBlank { "$cls:$shortId" },
                shortCode = shortId,
                fullViewId = fullViewId,
                className = cls,
                packageName = pkg,
                text = text,
                contentDesc = desc,
                hintText = hint,
                clickable = isClickable,
                editable = isEditable,
                scrollable = isScrollable,
                checkable = (flags and UiFlags.CHECKABLE) != 0,
                checked = (flags and UiFlags.CHECKED) != 0,
                selected = (flags and UiFlags.SELECTED) != 0,
                bounds = Rect(left, top, right, bottom),
                cx = cx,
                cy = cy
            )
    }

    data class RichDomSnapshot(
        val screenW: Int,
        val screenH: Int,
        val activePkg: String,
        val domHash64: Long,
        val nodes: List<RichDomNode>,
        val capturedAtMs: Long,
        val captureUs: Int,
        val imeVisible: Boolean,
        val imeTopY: Int,
        val shadeOpen: Boolean,
        val qsOpen: Boolean,
        val hasFocusedEditable: Boolean,
        val focusedTextPreview: String,
        val selStart: Int,
        val selEnd: Int
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            r.run()
        }, "LiveDomIndex").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }

    private val snapshotRef = AtomicReference<RichDomSnapshot?>(null)
    private val activeFusedRef = AtomicReference<List<RichDomNode>>(emptyList())
    // Per-package dynamic Hot-Cache DOM map: every opened app's clickable tree stays pre-indexed in RAM.
    private val pkgHotCache = ConcurrentHashMap<String, RichDomSnapshot>()
    private val scrapeScheduled = AtomicBoolean(false)
    private val trailingDirty = AtomicBoolean(false)
    private val highPriDirty = AtomicBoolean(false)
    @Volatile private var lastScheduleMs = 0L
    @Volatile private var lastUiMutationMs = 0L

    fun onServiceConnected(svc: AccessibilityService) {
        scheduleScrape(svc, force = true)
    }

    fun onServiceDisconnected() {
        snapshotRef.set(null)
        activeFusedRef.set(emptyList())
        trailingDirty.set(false)
        highPriDirty.set(false)
        lastUiMutationMs = 0L
    }

    fun getPackageHotSnapshot(pkg: String): RichDomSnapshot? =
        if (pkg.isBlank()) null else pkgHotCache[pkg]

    fun cachedPackageCount(): Int = pkgHotCache.size

    fun onAccessibilityEvent(svc: AccessibilityService, event: AccessibilityEvent?) {
        if (event == null || FastAccessibilityActuator.isBatchRunning || !DeviceTelemetryStore.screenInteractive) return
        val pkg = event.packageName?.toString().orEmpty()
        val type = event.eventType
        if (pkg == SELF_PKG && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val highPri = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        lastUiMutationMs = SystemClock.elapsedRealtime()
        if (highPri) highPriDirty.set(true)
        scheduleScrape(svc, force = highPri)
    }

    fun scheduleScrape(svc: AccessibilityService, force: Boolean = false) {
        if (!scrapeScheduled.compareAndSet(false, true)) {
            trailingDirty.set(true)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val minGap = if (force) EVENT_COALESCE_MS else CONTENT_COALESCE_MS
        val waitMs = (minGap - (now - lastScheduleMs)).coerceAtLeast(0L)
        worker.execute {
            try {
                if (waitMs > 0L) SystemClock.sleep(waitMs)
                var passes = 0
                while (true) {
                    trailingDirty.set(false)
                    lastScheduleMs = SystemClock.elapsedRealtime()
                    val snap = scrapeNow(svc, maxElements = 150)
                    DeviceTelemetryStore.updateFromDom(snap)
                    if (snap.nodes.isNotEmpty() && snap.activePkg != SELF_PKG && snap.activePkg != "offline") {
                        HardwareFrameGrabber.refreshHotFrameAsync(snap.domHash64, snap.activePkg, force = false)
                    }
                    passes++
                    if (passes >= 3 || !trailingDirty.get()) break
                    SystemClock.sleep(EVENT_COALESCE_MS)
                }
            } finally {
                scrapeScheduled.set(false)
            }
        }
    }

    fun getHotSnapshot(maxAgeMs: Long = 1200L, maxElements: Int = 150, forceFresh: Boolean = false): RichDomSnapshot {
        val svc = MyAccessibilityService.instance
        val cached = snapshotRef.get()
        if (!forceFresh && cached != null && cached.nodes.isNotEmpty()) {
            val age = SystemClock.elapsedRealtime() - cached.capturedAtMs
            val livePkg = MyAccessibilityService.lastPackage
            val pkgMatches = livePkg.isEmpty() || livePkg == "(none)" || livePkg == SYSTEMUI_PKG || livePkg == cached.activePkg
            if (pkgMatches && !highPriDirty.get()) {
                val uiClean = lastUiMutationMs <= cached.capturedAtMs && !trailingDirty.get()
                val effectiveMaxAge = if (uiClean) maxOf(maxAgeMs, CLEAN_CACHE_TTL_MS) else maxAgeMs
                if (age in 0L..effectiveMaxAge) {
                    return cached
                }
            }
        }
        return if (svc != null) scrapeNow(svc, maxElements) else (cached ?: emptySnapshot())
    }

    suspend fun awaitDomChanged(
        hashBefore: Long,
        maxMs: Long = 140L,
        minElements: Int = 4,
        maxElements: Int = 150
    ): RichDomSnapshot {
        val svc = MyAccessibilityService.instance ?: return (snapshotRef.get() ?: emptySnapshot())
        val deadline = SystemClock.elapsedRealtime() + maxMs.coerceAtLeast(10L)
        var latest = scrapeNow(svc, maxElements = maxElements)
        while (true) {
            if (latest.domHash64 != hashBefore && latest.nodes.size >= minElements) return latest
            if (SystemClock.elapsedRealtime() >= deadline) return latest
            delay(10L)
            latest = scrapeNow(svc, maxElements = maxElements)
        }
    }

    fun currentDomHash64(): Long = snapshotRef.get()?.domHash64 ?: 0L

    fun isFreshFor(pkg: String, maxAgeMs: Long = 180L): Boolean {
        val snap = snapshotRef.get() ?: return false
        if (snap.nodes.isEmpty()) return false
        val age = SystemClock.elapsedRealtime() - snap.capturedAtMs
        if (age !in 0L..maxAgeMs) return false
        return pkg.isBlank() || snap.activePkg.equals(pkg, ignoreCase = true)
    }

    fun setActiveFusedElements(elements: List<RichDomNode>) {
        activeFusedRef.set(elements)
    }

    fun resolveFusedNode(domId: Int): RichDomNode? {
        if (domId <= 0) return null
        val fused = activeFusedRef.get()
        if (fused.isNotEmpty()) {
            fused.firstOrNull { it.id == domId }?.let { return it }
        }
        return snapshotRef.get()?.nodes?.firstOrNull { it.id == domId }
    }

    fun scrapeNow(svc: AccessibilityService, maxElements: Int = 110): RichDomSnapshot {
        highPriDirty.set(false)
        val t0 = SystemClock.elapsedRealtimeNanos()
        val dm = svc.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val screenArea = screenW.toLong() * screenH.toLong()

        var imeVisible = false
        var imeTopY = screenH
        var shadeOpen = false
        var qsOpen = false
        var hasFocusedEditable = false
        var focusedPreview = ""
        var selStart = -1
        var selEnd = -1

        val obtainedNodes = IdentityHashMap<AccessibilityNodeInfo, Boolean>(256)
        try {
        val occluders = ArrayList<Rect>(4)
        val rawWindows = ArrayList<Triple<AccessibilityNodeInfo, Int, Int>>(6) // root, zLayer, winType
        var detectedAppPkg = ""
        val winRect = Rect()

        runCatching {
            val wins = svc.windows
            if (wins != null && wins.isNotEmpty()) {
                val sorted = wins.sortedByDescending { it.layer }
                for (w in sorted) {
                    val wType = w.type
                    if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        w.getBoundsInScreen(winRect)
                        if (!winRect.isEmpty && winRect.height() > 40) {
                            imeVisible = true
                            imeTopY = minOf(imeTopY, winRect.top.coerceIn(0, screenH))
                            occluders.add(Rect(winRect))
                        }
                        continue
                    }
                    if (wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                    val r = w.root ?: continue
                    obtainedNodes[r] = true
                    val wPkg = r.packageName?.toString().orEmpty()
                    if (wPkg == SYSTEMUI_PKG) {
                        w.getBoundsInScreen(winRect)
                        val coversLarge = winRect.width().toLong() * winRect.height().toLong() * 100L >= screenArea * 45L
                        if (!coversLarge) continue
                        shadeOpen = true
                    } else if (detectedAppPkg.isEmpty() && wType == AccessibilityWindowInfo.TYPE_APPLICATION && wPkg.isNotBlank() && wPkg != SELF_PKG) {
                        detectedAppPkg = wPkg
                    }
                    rawWindows.add(Triple(r, w.layer, wType))
                }
            }
        }
        val activeRoot = if (rawWindows.isEmpty()) FastAccessibilityActuator.foregroundRoot(svc)?.also { obtainedNodes[it] = true } else null
        val activePkg = detectedAppPkg
            .ifBlank { activeRoot?.packageName?.toString().orEmpty() }
            .ifBlank { rawWindows.firstOrNull()?.first?.packageName?.toString().orEmpty() }
            .ifBlank { FastAccessibilityActuator.currentForegroundPackage() }
        val skipSelf = activePkg.isNotBlank() && activePkg != SELF_PKG

        val windowRoots = ArrayList<Triple<AccessibilityNodeInfo, Int, Int>>(rawWindows.size.coerceAtLeast(1))
        for (entry in rawWindows) {
            val wPkg = entry.first.packageName?.toString().orEmpty()
            if (skipSelf && wPkg == SELF_PKG) continue
            windowRoots.add(entry)
        }
        if (windowRoots.isEmpty() && activeRoot != null) {
            windowRoots.add(Triple(activeRoot, 0, AccessibilityWindowInfo.TYPE_APPLICATION))
        }

        if (windowRoots.isEmpty()) {
            val us = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).toInt().coerceAtLeast(1)
            return emptySnapshot(screenW, screenH, us).also { snapshotRef.set(it) }
        }

        val isBrowserPkg = activePkg.contains("chrome", ignoreCase = true) ||
            activePkg.contains("brave", ignoreCase = true) ||
            activePkg.contains("firefox", ignoreCase = true) ||
            activePkg.contains("webview", ignoreCase = true)

        val collected = ArrayList<RichDomNode>(160)
        val seenRectKey = HashMap<Long, Int>(256)
        val rect = Rect()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>(256)
        val maxVisited = 1800
        var visited = 0
        var nextTentativeId = 1

        for ((rootNode, zLayer, winType) in windowRoots) {
            queue.clear()
            queue.addLast(rootNode to 0)

            // Record window rect as occluder for lower-layer windows AFTER we finish this window
            val curWinRect = Rect()
            rootNode.getBoundsInScreen(curWinRect)

            while (queue.isNotEmpty() && visited < maxVisited) {
                val (n, parentId) = queue.removeFirst()
                visited++

                // Prune invisible, self-overlay, and off-screen subtrees BEFORE enqueuing children
                if (!n.isVisibleToUser) continue
                val nodePkg = n.packageName?.toString().orEmpty()
                if (skipSelf && nodePkg == SELF_PKG) continue

                n.getBoundsInScreen(rect)
                if (rect.width() <= 2 || rect.height() <= 2) continue
                if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenW || rect.top >= screenH) continue

                val cx = rect.centerX().coerceIn(0, screenW - 1)
                val cy = rect.centerY().coerceIn(0, screenH - 1)

                // Occlusion skip: if a higher window (e.g. IME keyboard or modal dialog) covers entire bounds
                var occluded = false
                for (occ in occluders) {
                    if (occ.contains(cx, cy) && occ.contains(rect.left + 4, rect.top + 4) && occ.contains(rect.right - 4, rect.bottom - 4)) {
                        occluded = true
                        break
                    }
                }
                if (occluded) continue

                val childCount = n.childCount
                val fullVid = n.viewIdResourceName?.trim().orEmpty()
                val shortVid = if (fullVid.contains(":id/")) fullVid.substringAfter(":id/") else fullVid
                val rawCls = n.className?.toString().orEmpty()
                val simpleCls = rawCls.substringAfterLast('.', rawCls).ifBlank { "View" }
                val txt = n.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    n.hintText?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                } else ""
                val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    n.stateDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                } else ""
                val paneTitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    n.paneTitle?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                } else ""
                val targetUrl = if (isBrowserPkg || simpleCls.contains("WebView", ignoreCase = true)) {
                    runCatching {
                        n.extras?.getCharSequence("AccessibilityNodeInfo.targetUrl")?.toString()?.trim().orEmpty()
                    }.getOrDefault("")
                } else ""

                if (shadeOpen && !qsOpen && (shortVid.contains("qs_", true) || desc.contains("quick settings", true))) {
                    qsOpen = true
                }

                val editable = n.isEditable
                val focused = n.isFocused
                if (editable && focused && !hasFocusedEditable) {
                    hasFocusedEditable = true
                    focusedPreview = txt.takeLast(120)
                    selStart = n.textSelectionStart
                    selEnd = n.textSelectionEnd
                }

                val clickable = n.isClickable
                val scrollable = n.isScrollable
                val checkable = n.isCheckable
                val isLeaf = childCount == 0
                val meaningful = clickable || editable || scrollable || checkable ||
                    fullVid.isNotEmpty() || txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() ||
                    paneTitle.isNotEmpty() || targetUrl.isNotEmpty() || isLeaf

                var childParentId = parentId
                val coversScreen = rect.width() >= (screenW * 0.96f) && rect.height() >= (screenH * 0.90f)
                val skipCover = coversScreen && !clickable && !editable && txt.isEmpty() && desc.isEmpty() && fullVid.isEmpty()

                if (meaningful && !skipCover) {
                    var flags = 0
                    if (clickable) flags = flags or UiFlags.CLICKABLE
                    if (n.isLongClickable) flags = flags or UiFlags.LONG_CLICKABLE
                    if (editable) flags = flags or UiFlags.EDITABLE
                    if (scrollable) flags = flags or UiFlags.SCROLLABLE
                    if (checkable) flags = flags or UiFlags.CHECKABLE
                    if (n.isChecked) flags = flags or UiFlags.CHECKED
                    if (n.isSelected) flags = flags or UiFlags.SELECTED
                    if (focused) flags = flags or UiFlags.FOCUSED
                    if (n.isEnabled) flags = flags or UiFlags.ENABLED
                    if (n.isPassword) flags = flags or UiFlags.PASSWORD
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && n.isHeading) flags = flags or UiFlags.HEADING
                    if (n.isDismissable) flags = flags or UiFlags.DISMISSABLE

                    var scrollMask = 0
                    if (scrollable) {
                        val acts = n.actionList
                        if (acts != null) {
                            for (a in acts) {
                                when (a.id) {
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scrollMask = scrollMask or UiFlags.SCROLL_UP
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
                                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scrollMask = scrollMask or UiFlags.SCROLL_DOWN
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id -> scrollMask = scrollMask or UiFlags.SCROLL_LEFT
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id -> scrollMask = scrollMask or UiFlags.SCROLL_RIGHT
                                }
                            }
                        }
                    }

                    val colInfo = n.collectionInfo?.let { "${it.rowCount}x${it.columnCount}" }
                        ?: n.collectionItemInfo?.let { "r${it.rowIndex}c${it.columnIndex}" }
                        ?: ""
                    val rangeInfo = n.rangeInfo?.let {
                        "${it.current.toInt()}/${it.min.toInt()}..${it.max.toInt()}"
                    } ?: ""

                    val shortId = when {
                        shortVid.isNotEmpty() -> shortVid.take(20)
                        desc.isNotEmpty() -> desc.take(18)
                        txt.isNotEmpty() -> txt.take(18)
                        hint.isNotEmpty() -> hint.take(18)
                        paneTitle.isNotEmpty() -> paneTitle.take(18)
                        else -> simpleCls.take(16)
                    }

                    val nx = ((cx.toLong() * 1000L) / screenW).toInt().coerceIn(0, 1000)
                    val ny = ((cy.toLong() * 1000L) / screenH).toInt().coerceIn(0, 1000)

                    val rk = (((rect.left shr 2).toLong() and 0xFFFFL) shl 48) or
                        (((rect.top shr 2).toLong() and 0xFFFFL) shl 32) or
                        (((rect.right shr 2).toLong() and 0xFFFFL) shl 16) or
                        ((rect.bottom shr 2).toLong() and 0xFFFFL)

                    val prevIdx = seenRectKey[rk]
                    val assignedId = if (prevIdx != null) collected[prevIdx].id else nextTentativeId++

                    val candidate = RichDomNode(
                        id = assignedId,
                        parentId = parentId,
                        zLayer = zLayer,
                        windowType = winType,
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                        cx = cx,
                        cy = cy,
                        nx = nx,
                        ny = ny,
                        flags = flags,
                        scrollMask = scrollMask,
                        shortId = shortId,
                        fullViewId = fullVid,
                        cls = simpleCls,
                        pkg = nodePkg.ifBlank { activePkg },
                        text = txt.take(96),
                        desc = desc.take(72),
                        hint = hint.take(48),
                        stateDesc = stateDesc.take(32),
                        targetUrl = targetUrl.take(96),
                        paneTitle = paneTitle.take(36),
                        colInfo = colInfo.take(20),
                        rangeInfo = rangeInfo.take(24)
                    )

                    if (prevIdx != null) {
                        if (richnessScore(candidate) > richnessScore(collected[prevIdx])) {
                            collected[prevIdx] = candidate
                        }
                    } else {
                        seenRectKey[rk] = collected.size
                        collected.add(candidate)
                    }
                    childParentId = assignedId
                }

                for (i in 0 until childCount) {
                    n.getChild(i)?.let { child ->
                        obtainedNodes[child] = true
                        queue.addLast(child to childParentId)
                    }
                }
            }

            if (!curWinRect.isEmpty && curWinRect.width() > screenW / 2 && curWinRect.height() > screenH / 3) {
                occluders.add(curWinRect)
            }
        }

        val topRaw = collected
            .sortedWith(
                compareByDescending<RichDomNode> {
                    it.isEditable || ((it.isClickable || it.fullViewId.isNotEmpty()) &&
                        (it.text.isNotEmpty() || it.desc.isNotEmpty() || it.fullViewId.isNotEmpty()))
                }
                    .thenByDescending { it.isClickable || it.isScrollable }
                    .thenBy { it.top / 24 }
                    .thenBy { it.left }
            )
            .take(maxElements.coerceIn(64, 240))

        val idRemap = HashMap<Int, Int>(topRaw.size * 2)
        for (i in topRaw.indices) {
            idRemap[topRaw[i].id] = i + 1
        }
        val ranked = topRaw.mapIndexed { idx, el ->
            el.copy(id = idx + 1, parentId = idRemap[el.parentId] ?: 0)
        }

        val hash64 = computeFnv1a64(activePkg, ranked)
        val us = ((SystemClock.elapsedRealtimeNanos() - t0) / 1000L).toInt().coerceAtLeast(1)

        val snap = RichDomSnapshot(
            screenW = screenW,
            screenH = screenH,
            activePkg = activePkg,
            domHash64 = hash64,
            nodes = ranked,
            capturedAtMs = SystemClock.elapsedRealtime(),
            captureUs = us,
            imeVisible = imeVisible,
            imeTopY = imeTopY,
            shadeOpen = shadeOpen,
            qsOpen = qsOpen,
            hasFocusedEditable = hasFocusedEditable,
            focusedTextPreview = focusedPreview,
            selStart = selStart,
            selEnd = selEnd
        )
        snapshotRef.set(snap)
        FastAccessibilityActuator.syncFromLiveDom(snap)
        if (activePkg.isNotBlank() && activePkg != "offline" && activePkg != SELF_PKG && activePkg != SYSTEMUI_PKG && ranked.isNotEmpty()) {
            pkgHotCache[activePkg] = snap
        }
        return snap
        } finally {
            for (node in obtainedNodes.keys) {
                UiStateIndexer.safeRecycle(node)
            }
            obtainedNodes.clear()
        }
    }

    private fun richnessScore(n: RichDomNode): Int {
        var s = 0
        if (n.fullViewId.isNotEmpty()) s += 5
        if (n.isEditable) s += 4
        if (n.isClickable) s += 3
        if (n.text.isNotEmpty()) s += 2
        if (n.desc.isNotEmpty()) s += 2
        if (n.targetUrl.isNotEmpty()) s += 2
        if (n.isScrollable) s += 1
        return s
    }

    private fun computeFnv1a64(pkg: String, nodes: List<RichDomNode>): Long {
        var h = -3750763034362895579L // FNV offset basis 0xcbf29ce484222325
        val prime = 1099511628211L
        for (i in pkg.indices) {
            h = (h xor pkg[i].code.toLong()) * prime
        }
        h = (h xor nodes.size.toLong()) * prime
        for (el in nodes) {
            h = (h xor el.cx.toLong()) * prime
            h = (h xor el.cy.toLong()) * prime
            h = (h xor el.flags.toLong()) * prime
            for (i in el.shortId.indices) h = (h xor el.shortId[i].code.toLong()) * prime
            for (i in el.text.indices) h = (h xor el.text[i].code.toLong()) * prime
        }
        return h
    }

    private fun emptySnapshot(w: Int = 1080, h: Int = 2400, us: Int = 1): RichDomSnapshot =
        RichDomSnapshot(
            screenW = w, screenH = h, activePkg = "offline", domHash64 = 0L,
            nodes = emptyList(), capturedAtMs = SystemClock.elapsedRealtime(), captureUs = us,
            imeVisible = false, imeTopY = h, shadeOpen = false, qsOpen = false,
            hasFocusedEditable = false, focusedTextPreview = "", selStart = -1, selEnd = -1
        )
}
