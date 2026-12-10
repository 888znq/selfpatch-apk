package com.selfpatch.app.vani

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.app.KeyguardManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** ScreenDriver backed by a live AccessibilityService: reads the tree, dispatches gestures, global actions and screenshots. */
class A11yDriver(private val svc: AccessibilityService) : ScreenDriver {

    // Never drive EXT OS's own window: text and taps meant for another app must not land in our own UI.
    override suspend fun root(): UiNode? =
        svc.rootInActiveWindow?.takeIf { it.packageName?.toString() != svc.packageName }?.let { RealNode(it, svc) }

    override suspend fun currentPackage(): String? = svc.rootInActiveWindow?.packageName?.toString()

    override suspend fun screenSize(): Pair<Int, Int> = svc.resources.displayMetrics.let { it.widthPixels to it.heightPixels }

    override suspend fun tapAt(x: Int, y: Int): Boolean = gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 60)

    override suspend fun longPressAt(x: Int, y: Int): Boolean = gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 700)

    override suspend fun holdAt(x: Int, y: Int, durationMs: Long): Boolean =
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, durationMs.coerceIn(200, 10_000))

    override suspend fun swipe(direction: String, gentle: Boolean): Boolean {
        val (w, h) = screenSize()
        val p = Path()
        // gentle (used by scroll): stay in the middle band, away from the top edge (pull-to-refresh) and the bottom gesture bar
        val a = if (gentle) .35f else .25f
        val b = if (gentle) .65f else .75f
        when (direction) {
            "up" -> { p.moveTo(w / 2f, h * b); p.lineTo(w / 2f, h * a) }
            "down" -> { p.moveTo(w / 2f, h * a); p.lineTo(w / 2f, h * b) }
            "left" -> { p.moveTo(w * .8f, h / 2f); p.lineTo(w * .2f, h / 2f) }
            else -> { p.moveTo(w * .2f, h / 2f); p.lineTo(w * .8f, h / 2f) }
        }
        return gesture(p, 300)
    }

    override suspend fun back(): Boolean = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    override suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        gesture(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, durationMs.coerceIn(60, 3000))

    override suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean {
        // Stroke 1 keeps the finger down in place (a long press); stroke 2 continues from there and moves to the target.
        val holdEndX = x1 + 1f
        val hold = GestureDescription.StrokeDescription(
            Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(holdEndX, y1.toFloat()) }, 0, holdMs.coerceIn(150, 5000), true,
        )
        // Android contract: a willContinue stroke ends its gesture with the finger still down; the continuation is a SEPARATE gesture.
        if (!gestureStrokes(listOf(hold))) return false
        val move = hold.continueStroke(
            Path().apply { moveTo(holdEndX, y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, 0, moveMs.coerceIn(150, 3000), false,
        )
        return gestureStrokes(listOf(move))
    }

    override suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long): Boolean {
        val (w, h) = screenSize()
        val far = span / 2f
        val near = (span * 0.08f).coerceAtLeast(24f)
        val r0 = if (zoomIn) near else far
        val r1 = if (zoomIn) far else near
        val k = 0.7071f // diagonal fingers
        fun px(v: Float) = v.coerceIn(8f, w - 8f)
        fun py(v: Float) = v.coerceIn(8f, h - 8f)
        val a = Path().apply { moveTo(px(cx - r0 * k), py(cy + r0 * k)); lineTo(px(cx - r1 * k), py(cy + r1 * k)) }
        val b = Path().apply { moveTo(px(cx + r0 * k), py(cy - r0 * k)); lineTo(px(cx + r1 * k), py(cy - r1 * k)) }
        return gestureMulti(listOf(a, b), durationMs.coerceIn(150, 2000))
    }

    override suspend fun global(action: String): Boolean {
        val a = when (action.trim().lowercase().replace(' ', '_')) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "split_screen" -> AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "lock_screen", "screen_off" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else return false
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            "dismiss_shade" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else return false
            "all_apps" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) AccessibilityService.GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS else return false
            else -> return false
        }
        return svc.performGlobalAction(a)
    }

    override suspend fun system(key: String, value: String): String =
        SystemControl.run(svc, this, key, value)

    override suspend fun deviceInfo(): String {
        val pm = svc.getSystemService(PowerManager::class.java)
        val km = svc.getSystemService(KeyguardManager::class.java)
        val kb = svc.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val bat = svc.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        // No per-window root fetch here: this line is built for every screen read and each fetch is a slow cross-process call.
        val on = if (pm?.isInteractive == true) "on" else "off"
        val locked = if (km?.isKeyguardLocked == true) "yes" else "no"
        return "screen=$on locked=$locked keyboard=${if (kb) "open" else "closed"} battery=${bat ?: "?"}%"
    }

    override suspend fun launch(packageName: String): Boolean {
        val i = svc.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { svc.startActivity(i); true }.getOrDefault(false)
    }

    override suspend fun pause(ms: Long) = delay(ms)

    override suspend fun submit(): Boolean {
        val root = svc.rootInActiveWindow ?: return tapKeyboardAction()
        // 1) the keyboard's own Enter/Search action on the focused field
        val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && RealNode(field, svc).imeEnter()) return true
        // 2) an on-screen Search / Go button
        for (l in listOf("Search", "Go", "Done")) {
            val hit = root.findAccessibilityNodeInfosByText(l)?.firstOrNull {
                (it.isClickable || it.parent?.isClickable == true) &&
                    (it.text?.toString().equals(l, true) || it.contentDescription?.toString().equals(l, true))
            }
            if (hit != null && RealNode(hit, svc).click()) return true
        }
        // 3) last resort: tap where the keyboard's action key normally sits
        return tapKeyboardAction()
    }

    override suspend fun openUrl(url: String, packageName: String?): Boolean = IntentBypass.openUrl(svc, url, packageName)

    override suspend fun webSearch(query: String, packageName: String?): Boolean = IntentBypass.searchWeb(svc, query, packageName)

    override suspend fun screenshotJpeg(): String? = ScreenShot.capture(svc)?.let { ScreenShot.jpegBase64(it) }

    private suspend fun tapKeyboardAction(): Boolean {
        // Only when a keyboard is really on screen; otherwise this blind tap lands on the app's bottom-right (tabs, reload, nav buttons).
        if (svc.windows.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return false
        val (w, h) = screenSize()
        return tapAt((w * 0.91f).toInt(), (h * 0.95f).toInt())
    }

    private suspend fun gesture(path: Path, durMs: Long): Boolean =
        gestureStrokes(listOf(GestureDescription.StrokeDescription(path, 0, durMs)))

    private suspend fun gestureMulti(paths: List<Path>, durMs: Long): Boolean =
        gestureStrokes(paths.map { GestureDescription.StrokeDescription(it, 0, durMs) })

    /** Dispatches ready-made strokes as one gesture and waits for the result. */
    private suspend fun gestureStrokes(strokes: List<GestureDescription.StrokeDescription>): Boolean = suspendCancellableCoroutine { c ->
        val b = GestureDescription.Builder()
        strokes.forEach { b.addStroke(it) }
        val ok = svc.dispatchGesture(b.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
        }, null)
        if (!ok && c.isActive) c.resume(false)
    }
}
