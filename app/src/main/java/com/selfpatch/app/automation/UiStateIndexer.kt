package com.selfpatch.app.automation

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Strictly event-driven, task-scoped Accessibility Tree Scraper & Smart Debouncer.
 * Zero background drain when disarmed; debounces rapid transitions (160-220ms settle, 350ms max cap);
 * traverses active app & dialog windows with strict AccessibilityNodeInfo recycling.
 */
object UiStateIndexer {

    private const val TAG = "HotCache"
    private const val SELF_PKG = "com.selfpatch.app"
    private const val SYSTEMUI_PKG = "com.android.systemui"
    private const val WINDOW_CHANGE_DEBOUNCE_MS = 160L
    private const val CONTENT_CHANGE_DEBOUNCE_MS = 220L
    private const val MAX_DEBOUNCE_DELAY_MS = 350L
    private const val MAX_VISITED_NODES = 1600
    private const val MAX_EXTRACTED_NODES = 110

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            r.run()
        }, "UiStateIndexer").apply {
            isDaemon = true
        }
    }

    private val debounceLock = Any()
    private var pendingTask: ScheduledFuture<*>? = null
    private var firstBurstAtMs = 0L

    private val armed = AtomicBoolean(false)
    private val scraping = AtomicBoolean(false)
    private val lastCaptureAtMs = AtomicLong(0L)

    @Volatile private var lastWindowClass: String = ""
    @Volatile private var targetPackageFilter: String = ""

    private val _snapshotsFlow = MutableSharedFlow<ScreenSnapshot>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val snapshotsFlow: SharedFlow<ScreenSnapshot> = _snapshotsFlow.asSharedFlow()

    fun isArmed(): Boolean = armed.get()

    fun arm(svc: AccessibilityService?, targetPkg: String = "") {
        targetPackageFilter = targetPkg.trim()
        armed.set(true)
        synchronized(debounceLock) {
            pendingTask?.cancel(false)
            pendingTask = null
            firstBurstAtMs = 0L
        }
        Log.i(TAG, "INDEXER ARMED target=${targetPackageFilter.ifBlank { "*" }}")
        if (svc != null) {
            scheduler.execute {
                if (armed.get()) {
                    scrapeAndPublish(svc)
                }
            }
        }
    }

    fun disarmAndClear() {
        armed.set(false)
        targetPackageFilter = ""
        lastWindowClass = ""
        synchronized(debounceLock) {
            pendingTask?.cancel(false)
            pendingTask = null
            firstBurstAtMs = 0L
        }
        Log.i(TAG, "INDEXER DISARMED (zero idle drain)")
    }

    fun onAccessibilityEvent(svc: AccessibilityService, event: AccessibilityEvent?) {
        if (!armed.get() || event == null) return

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            return
        }

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString().orEmpty()
            if (cls.isNotBlank() && !cls.contains("Toast", ignoreCase = true)) {
                lastWindowClass = cls
            }
        }

        val settleMs = if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        ) {
            WINDOW_CHANGE_DEBOUNCE_MS
        } else {
            CONTENT_CHANGE_DEBOUNCE_MS
        }

        scheduleDebouncedScrape(svc, settleMs)
    }

    private fun scheduleDebouncedScrape(svc: AccessibilityService, delayMs: Long) {
        val now = SystemClock.elapsedRealtime()
        synchronized(debounceLock) {
            if (!armed.get()) return
            if (firstBurstAtMs == 0L) firstBurstAtMs = now
            val elapsedSinceBurst = now - firstBurstAtMs
            val effectiveDelay = if (elapsedSinceBurst >= MAX_DEBOUNCE_DELAY_MS) 0L else delayMs

            pendingTask?.cancel(false)
            pendingTask = scheduler.schedule({
                synchronized(debounceLock) {
                    pendingTask = null
                    firstBurstAtMs = 0L
                }
                if (armed.get()) {
                    scrapeAndPublish(svc)
                }
            }, effectiveDelay, TimeUnit.MILLISECONDS)
        }
    }

    fun captureImmediate(): ScreenSnapshot? {
        val svc = MyAccessibilityService.instance ?: return DynamicHotCache.getActiveSnapshot()
        return scrapeAndPublish(svc)
    }

    suspend fun awaitNextSnapshot(afterMs: Long, timeoutMs: Long = 2200L): ScreenSnapshot? {
        val existing = DynamicHotCache.getActiveSnapshot()
        if (existing != null && existing.capturedAtMs >= afterMs && existing.nodes.isNotEmpty() && !existing.isLoadingState) {
            return existing
        }
        val arrived = withTimeoutOrNull(timeoutMs.coerceIn(150L, 8000L)) {
            snapshotsFlow.firstOrNull { snap ->
                snap.capturedAtMs >= afterMs && snap.nodes.isNotEmpty() && !snap.isLoadingState
            }
        }
        return arrived ?: captureImmediate()
    }

    suspend fun awaitStateMutation(
        afterMs: Long,
        beforeSignature: String,
        beforeHash: Long,
        beforePkg: String,
        expectedChange: String,
        targetKey: String,
        expectedText: String,
        timeoutMs: Long = 2500L
    ): Pair<Boolean, ScreenSnapshot?> {
        fun isMutated(snap: ScreenSnapshot): Boolean {
            if (snap.capturedAtMs < afterMs) return false
            if (snap.packageName != beforePkg && snap.packageName.isNotBlank()) return true
            if (snap.screenSignature != beforeSignature) return true
            if (snap.structuralHash != beforeHash) return true
            if (expectedText.isNotEmpty()) {
                val needle = expectedText.trim().lowercase(Locale.US)
                if (snap.nodes.any { it.text.lowercase(Locale.US).contains(needle) }) return true
            }
            if (expectedChange == "focus_change" && targetKey.isNotEmpty()) {
                if (snap.nodes.any { (it.nodeKey == targetKey || it.viewId == targetKey) && it.focused }) return true
            }
            return false
        }

        val current = DynamicHotCache.getActiveSnapshot()
        if (current != null && !current.isLoadingState && isMutated(current)) {
            return true to current
        }

        val mutated = withTimeoutOrNull(timeoutMs.coerceIn(200L, 8000L)) {
            snapshotsFlow.firstOrNull { snap ->
                !snap.isLoadingState && isMutated(snap)
            }
        }
        if (mutated != null) return true to mutated

        val finalSnap = captureImmediate()
        val ok = finalSnap != null && (
            finalSnap.screenSignature != beforeSignature ||
                finalSnap.structuralHash != beforeHash ||
                finalSnap.packageName != beforePkg ||
                (expectedText.isNotEmpty() && finalSnap.nodes.any {
                    it.text.contains(expectedText.trim(), ignoreCase = true)
                })
            )
        return ok to finalSnap
    }

    fun scrapeAndPublish(svc: AccessibilityService): ScreenSnapshot? {
        if (!scraping.compareAndSet(false, true)) {
            return DynamicHotCache.getActiveSnapshot()
        }
        val obtained = IdentityHashMap<AccessibilityNodeInfo, Boolean>(256)
        try {
            val dm = svc.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(1)
            val screenH = dm.heightPixels.coerceAtLeast(1)
            val screenArea = screenW.toLong() * screenH.toLong()

            val windowRoots = ArrayList<Triple<AccessibilityNodeInfo, Int, Int>>(6)
            var activePkg = ""
            val winRect = Rect()

            runCatching {
                val wins = svc.windows
                if (!wins.isNullOrEmpty()) {
                    val sorted = wins.sortedByDescending { it.layer }
                    for (w in sorted) {
                        val wType = w.type
                        if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                            wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                        ) {
                            continue
                        }
                        val root = w.root ?: continue
                        obtained[root] = true
                        val wPkg = root.packageName?.toString().orEmpty()
                        if (wPkg == SELF_PKG) continue
                        if (wPkg == SYSTEMUI_PKG) {
                            w.getBoundsInScreen(winRect)
                            val large = winRect.width().toLong() * winRect.height().toLong() * 100L >= screenArea * 40L
                            if (!large) continue
                        }
                        if (activePkg.isEmpty() && wPkg.isNotBlank() && wPkg != SYSTEMUI_PKG) {
                            activePkg = wPkg
                        }
                        windowRoots.add(Triple(root, w.layer, wType))
                    }
                }
            }

            if (windowRoots.isEmpty()) {
                val fallbackRoot = runCatching { svc.rootInActiveWindow }.getOrNull()
                if (fallbackRoot != null) {
                    obtained[fallbackRoot] = true
                    val pkg = fallbackRoot.packageName?.toString().orEmpty()
                    if (pkg.isNotBlank() && pkg != SELF_PKG) {
                        activePkg = pkg
                        windowRoots.add(Triple(fallbackRoot, 0, AccessibilityWindowInfo.TYPE_APPLICATION))
                    }
                }
            }

            if (windowRoots.isEmpty()) return DynamicHotCache.getActiveSnapshot()

            val collected = ArrayList<IndexedNode>(128)
            val seenBounds = HashMap<Long, Int>(256)
            val rect = Rect()
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String>>(256)
            var visited = 0
            var hasProgressBar = false
            var loadingTextSeen = false

            for ((wIdx, entry) in windowRoots.withIndex()) {
                val (rootNode, zLayer, wType) = entry
                queue.clear()
                queue.addLast(rootNode to "$wIdx")

                while (queue.isNotEmpty() && visited < MAX_VISITED_NODES) {
                    val (node, path) = queue.removeFirst()
                    visited++

                    if (!node.isVisibleToUser) continue
                    val nodePkg = node.packageName?.toString().orEmpty()
                    if (nodePkg == SELF_PKG) continue

                    node.getBoundsInScreen(rect)
                    if (rect.width() <= 2 || rect.height() <= 2) continue
                    if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenW || rect.top >= screenH) continue

                    val rawCls = node.className?.toString().orEmpty()
                    val simpleCls = rawCls.substringAfterLast('.', rawCls).ifBlank { "View" }
                    if (simpleCls.contains("ProgressBar", ignoreCase = true)) {
                        hasProgressBar = true
                    }

                    val viewId = node.viewIdResourceName?.trim().orEmpty()
                    val txt = node.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        node.hintText?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                    } else ""

                    if (!loadingTextSeen && (txt.equals("loading", true) || txt.equals("sending...", true) || txt.equals("please wait", true))) {
                        loadingTextSeen = true
                    }

                    val clickable = node.isClickable
                    val editable = node.isEditable
                    val scrollable = node.isScrollable
                    val focused = node.isFocused
                    val enabled = node.isEnabled
                    val checkable = node.isCheckable
                    val checked = node.isChecked
                    val selected = node.isSelected
                    val childCount = node.childCount

                    val meaningful = clickable || editable || scrollable || checkable || focused ||
                        viewId.isNotEmpty() || txt.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty()
                    val fullScreenCover = rect.width() >= (screenW * 0.96f) && rect.height() >= (screenH * 0.90f)
                    val skipCover = fullScreenCover && !clickable && !editable && txt.isEmpty() && desc.isEmpty() && viewId.isEmpty()

                    if (meaningful && !skipCover) {
                        val nodeKey = buildDeterministicKey(viewId, simpleCls, path, txt, desc, hint)
                        val boundsKey = (((rect.left shr 2).toLong() and 0xFFFFL) shl 48) or
                            (((rect.top shr 2).toLong() and 0xFFFFL) shl 32) or
                            (((rect.right shr 2).toLong() and 0xFFFFL) shl 16) or
                            ((rect.bottom shr 2).toLong() and 0xFFFFL)

                        val item = IndexedNode(
                            index = 0,
                            nodeKey = nodeKey,
                            viewId = viewId,
                            className = simpleCls,
                            text = txt.take(80),
                            contentDescription = desc.take(64),
                            hintText = hint.take(48),
                            hierarchyPath = path,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            focused = focused,
                            enabled = enabled,
                            checkable = checkable,
                            checked = checked,
                            selected = selected,
                            bounds = Rect(rect),
                            windowType = wType,
                            zLayer = zLayer
                        )

                        val prevIdx = seenBounds[boundsKey]
                        if (prevIdx != null) {
                            if (nodeScore(item) > nodeScore(collected[prevIdx])) {
                                collected[prevIdx] = item
                            }
                        } else {
                            seenBounds[boundsKey] = collected.size
                            collected.add(item)
                        }
                    }

                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: continue
                        obtained[child] = true
                        queue.addLast(child to "$path/$i")
                    }
                }
            }

            val ranked = collected
                .sortedWith(
                    compareByDescending<IndexedNode> { it.editable || it.focused }
                        .thenByDescending { it.clickable || it.scrollable }
                        .thenByDescending { it.viewId.isNotEmpty() }
                        .thenBy { it.bounds.top / 24 }
                        .thenBy { it.bounds.left }
                )
                .take(MAX_EXTRACTED_NODES)
                .mapIndexed { idx, n -> n.copy(index = idx + 1) }

            val winCls = lastWindowClass
            val sig = ScreenSignatureGenerator.generate(activePkg, winCls, ranked)
            val hash = ScreenSignatureGenerator.computeStructuralHash64(activePkg, ranked)
            val nowMs = SystemClock.elapsedRealtime()
            val isLoading = (hasProgressBar || loadingTextSeen) && ranked.count { it.clickable || it.editable } <= 3

            val snap = ScreenSnapshot(
                packageName = activePkg.ifBlank { "unknown" },
                windowClass = winCls,
                screenSignature = sig,
                screenWidth = screenW,
                screenHeight = screenH,
                capturedAtMs = nowMs,
                nodes = ranked,
                structuralHash = hash,
                isLoadingState = isLoading
            )

            lastCaptureAtMs.set(nowMs)
            DynamicHotCache.putLive(snap)
            _snapshotsFlow.tryEmit(snap)
            return snap
        } catch (err: Throwable) {
            Log.w(TAG, "INDEXER scrape error: ${err.message}")
            return DynamicHotCache.getActiveSnapshot()
        } finally {
            for (node in obtained.keys) {
                safeRecycle(node)
            }
            obtained.clear()
            scraping.set(false)
        }
    }

    private fun buildDeterministicKey(
        viewId: String,
        simpleCls: String,
        path: String,
        text: String,
        desc: String,
        hint: String
    ): String {
        if (viewId.isNotEmpty()) {
            val shortId = viewId.substringAfter(":id/", viewId)
            return "id:$shortId@$path"
        }
        val lbl = desc.ifBlank { text }.ifBlank { hint }
        val slug = lbl.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(20)
        return if (slug.isNotEmpty()) "${simpleCls.lowercase(Locale.US)}:$slug@$path" else "${simpleCls.lowercase(Locale.US)}@$path"
    }

    private fun nodeScore(n: IndexedNode): Int {
        var s = 0
        if (n.viewId.isNotEmpty()) s += 5
        if (n.editable) s += 5
        if (n.focused) s += 4
        if (n.clickable) s += 3
        if (n.text.isNotEmpty()) s += 2
        if (n.contentDescription.isNotEmpty()) s += 2
        if (n.scrollable) s += 1
        return s
    }

    @Suppress("DEPRECATION")
    fun safeRecycle(node: AccessibilityNodeInfo?) {
        if (node == null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }
}
