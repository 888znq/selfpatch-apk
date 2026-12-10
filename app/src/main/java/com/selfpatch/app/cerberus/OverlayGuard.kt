package com.selfpatch.app.cerberus

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import com.selfpatch.app.MyAccessibilityService
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Task 1 (CERBERUS / t1-6): Enforces Android 15+ SYSTEM_ALERT_WINDOW visible-overlay
 * and background FGS exemption checks to prevent SecurityException crashes.
 */
object OverlayGuard {
    private val visibleOverlayCount = AtomicInteger(0)
    @Volatile var lastViolation: String = ""
        private set

    fun canDrawOverlays(ctx: Context): Boolean = runCatching {
        Settings.canDrawOverlays(ctx)
    }.getOrDefault(false)

    fun isBatteryExempt(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true
    }.getOrDefault(false)

    fun isAppInForeground(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val pid = Process.myPid()
        am.runningAppProcesses?.any {
            it.pid == pid && it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } == true
    }.getOrDefault(false)

    fun hasVisibleOverlay(): Boolean = visibleOverlayCount.get() > 0

    /**
     * Android 15+ allows background FGS starts when app is foreground, battery-exempt,
     * has an active AccessibilityService, or holds SYSTEM_ALERT_WINDOW with a visible overlay.
     */
    fun canStartFgsFromBackground(ctx: Context): Boolean {
        if (isAppInForeground(ctx)) return true
        if (isBatteryExempt(ctx)) return true
        if (MyAccessibilityService.isRunning) return true
        if (canDrawOverlays(ctx) && hasVisibleOverlay()) return true
        return false
    }

    fun safeAddOverlay(ctx: Context, wm: WindowManager?, view: View, params: WindowManager.LayoutParams): Boolean {
        if (wm == null) return false
        val isA11yOverlay = params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        if (!isA11yOverlay && !canDrawOverlays(ctx)) {
            lastViolation = "SYSTEM_ALERT_WINDOW not granted"
            return false
        }
        return runCatching {
            wm.addView(view, params)
            visibleOverlayCount.incrementAndGet()
            lastViolation = ""
            true
        }.getOrElse {
            lastViolation = it.message ?: it.javaClass.simpleName
            false
        }
    }

    fun safeRemoveOverlay(wm: WindowManager?, view: View?) {
        if (wm == null || view == null) return
        runCatching { wm.removeView(view) }
        visibleOverlayCount.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
    }

    fun statusJson(ctx: Context): JSONObject = JSONObject().apply {
        put("canDrawOverlays", canDrawOverlays(ctx))
        put("hasVisibleOverlay", hasVisibleOverlay())
        put("isForeground", isAppInForeground(ctx))
        put("batteryExempt", isBatteryExempt(ctx))
        put("canStartFgs", canStartFgsFromBackground(ctx))
        put("lastViolation", lastViolation)
    }
}