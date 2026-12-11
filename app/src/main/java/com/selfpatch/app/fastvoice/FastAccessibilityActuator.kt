package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Deterministic local offline Accessibility macro executor + screen context provider for GeminiLearnerService.
 */
object FastAccessibilityActuator {

    private const val TAG = "CommandRouter"
    private val screenshotExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FastA11yShot").apply { isDaemon = true }
    }

    suspend fun executeStep(step: MacroStep): Boolean {
        val svc = MyAccessibilityService.instance
        return when (step) {
            is MacroStep.OpenApp -> {
                val ctx = svc ?: return false
                val intent = CommandRegistry.resolvePreWarmedIntent(step.packageName.ifBlank { step.appLabel })
                    ?: ctx.packageManager.getLaunchIntentForPackage(step.packageName)
                    ?: return false
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                runCatching { ctx.startActivity(intent); true }.getOrDefault(false)
            }
            is MacroStep.ClickByTextOrId -> {
                if (svc == null) return false
                clickNodeByQuery(svc, step.text, step.viewId)
            }
            is MacroStep.ClickCoordinates -> {
                if (svc == null) return false
                dispatchTap(svc, step.x.toFloat(), step.y.toFloat())
            }
            is MacroStep.InputText -> {
                if (svc == null) return false
                inputTextToFocusedOrEditable(svc, step.text, step.submit)
            }
            is MacroStep.Scroll -> {
                if (svc == null) return false
                dispatchSwipe(svc, step.direction)
            }
            is MacroStep.WaitForNode -> {
                if (svc == null) return false
                waitForNode(svc, step.query, step.timeoutMs)
            }
            MacroStep.Back -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
            MacroStep.Home -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
            is MacroStep.Delay -> {
                delay(step.ms.coerceIn(50L, 10_000L))
                true
            }
        }
    }

    private suspend fun clickNodeByQuery(svc: AccessibilityService, text: String, viewId: String): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val target = findMatchingNode(root, text.trim(), viewId.trim()) ?: return false

        var clickable: AccessibilityNodeInfo? = target
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val rect = Rect()
        target.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            return dispatchTap(svc, rect.exactCenterX(), rect.exactCenterY())
        }
        return false
    }

    private fun inputTextToFocusedOrEditable(svc: AccessibilityService, text: String, submit: Boolean): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    private suspend fun waitForNode(svc: AccessibilityService, query: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(250L, 12_000L)
        while (System.currentTimeMillis() < deadline) {
            val root = svc.rootInActiveWindow
            if (root != null && findMatchingNode(root, query, query) != null) return true
            delay(120L)
        }
        return false
    }

    private fun findMatchingNode(root: AccessibilityNodeInfo, text: String, viewId: String): AccessibilityNodeInfo? {
        if (viewId.isNotEmpty() && viewId.contains(":id/")) {
            val byId = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            if (!byId.isNullOrEmpty()) return byId.first()
        }
        if (text.isNotEmpty()) {
            val byText = runCatching { root.findAccessibilityNodeInfosByText(text) }.getOrNull()
            if (!byText.isNullOrEmpty()) return byText.first()
        }
        // BFS fallback checking contentDescription & partial viewId
        val qLow = text.lowercase()
        val idLow = viewId.lowercase()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited++
            val t = n.text?.toString()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.lowercase().orEmpty()
            val vid = n.viewIdResourceName?.lowercase().orEmpty()
            if (qLow.isNotEmpty() && (t.contains(qLow) || d.contains(qLow))) return n
            if (idLow.isNotEmpty() && vid.contains(idLow)) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return null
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

    suspend fun dispatchTap(svc: AccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchStroke(svc, path, 55L)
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
        return dispatchStroke(svc, path, 240L)
    }

    private suspend fun dispatchStroke(svc: AccessibilityService, path: Path, durationMs: Long): Boolean =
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

    fun dumpCompactUiTree(maxNodes: Int = 90): String {
        val svc = MyAccessibilityService.instance ?: return "ACCESSIBILITY_NOT_CONNECTED"
        val root = svc.rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val sb = StringBuilder(2048)
        sb.append("PKG=").append(root.packageName ?: "unknown").append('\n')
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        val rect = Rect()
        while (queue.isNotEmpty() && count < maxNodes) {
            val n = queue.removeFirst()
            val txt = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val vid = n.viewIdResourceName?.substringAfter(":id/", "").orEmpty()
            if (n.isVisibleToUser && (txt.isNotEmpty() || desc.isNotEmpty() || n.isClickable || n.isEditable)) {
                n.getBoundsInScreen(rect)
                sb.append("[")
                    .append(if (n.isEditable) "EDIT" else if (n.isClickable) "BTN" else "TXT")
                    .append("] ")
                if (txt.isNotEmpty()) sb.append("t='").append(txt.take(40)).append("' ")
                if (desc.isNotEmpty()) sb.append("d='").append(desc.take(30)).append("' ")
                if (vid.isNotEmpty()) sb.append("id=").append(vid).append(' ')
                sb.append("@(").append(rect.centerX()).append(',').append(rect.centerY()).append(")\n")
                count++
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
        }
        return sb.toString()
    }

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