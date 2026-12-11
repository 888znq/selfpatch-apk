package com.selfpatch.app.fastvoice

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.selfpatch.app.MyAccessibilityService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

internal object TwoStepExecutors {

    private const val TAG = "CommandRouter"

    fun execute(ctx: Context, item: TwoStepItem, turnOnOrOpen: Boolean): TwoStepResult {
        val appCtx = ctx.applicationContext
        val t0 = SystemClock.elapsedRealtimeNanos()
        val (ok, detail, method) = runCatching {
            when (item.category) {
                TwoStepCategory.APP -> executeApp(appCtx, item, turnOnOrOpen)
                TwoStepCategory.PANEL -> executePanel(item.id, turnOnOrOpen)
                TwoStepCategory.SETTING -> executeSetting(appCtx, item.id, turnOnOrOpen)
            }
        }.getOrElse { err ->
            Triple(false, err.message ?: err.javaClass.simpleName, "ERROR")
        }

        val ms = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
        val verb = if (item.kind == TwoStepKind.ON_OFF) {
            if (turnOnOrOpen) "ON" else "OFF"
        } else {
            if (turnOnOrOpen) "OPEN" else "CLOSE"
        }
        Log.i(TAG, "2-STEP [${ms}ms] ${item.name} $verb -> ok=$ok [$method] $detail")
        return TwoStepResult(ok, detail, method, ms)
    }

    private fun executeSetting(ctx: Context, id: String, on: Boolean): Triple<Boolean, String, String> {
        val cr = ctx.contentResolver
        return when (id) {
            "flash" -> {
                val cm = CommandRegistry.cameraManager ?: (ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)
                val camId = CommandRegistry.torchCameraId ?: cm?.cameraIdList?.firstOrNull()
                if (cm == null || camId == null) Triple(false, "no torch hardware", "DIRECT")
                else setTorchWithHalRecovery(cm, camId, on)
            }
            "wifi" -> {
                val cmd = if (on) "svc wifi enable" else "svc wifi disable"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Wi-Fi ON" else "Wi-Fi OFF", "SHIZUKU-FAST")
                val panelIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                } else {
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                }
                ctx.startActivity(panelIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Wi-Fi panel (start Shizuku for silent toggle)", "PANEL")
            }
            "bluetooth" -> {
                val cmd = if (on) "cmd bluetooth_manager enable" else "cmd bluetooth_manager disable"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Bluetooth ON" else "Bluetooth OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened BT settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "mobile_data" -> {
                val cmd = if (on) "svc data enable" else "svc data disable"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Mobile Data ON" else "Mobile Data OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_DATA_USAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Data settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "airplane" -> {
                val cmd = if (on) "cmd connectivity airplane-mode enable" else "cmd connectivity airplane-mode disable"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Airplane ON" else "Airplane OFF", "SHIZUKU-FAST")
                if (putGlobalSecure(ctx, Settings.Global.AIRPLANE_MODE_ON, if (on) 1 else 0)) {
                    return Triple(true, if (on) "Airplane flag ON" else "Airplane flag OFF", "SECURE")
                }
                ctx.startActivity(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Airplane settings", "SETTINGS")
            }
            "dark_mode" -> {
                val cmd = if (on) "cmd uimode night yes" else "cmd uimode night no"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Dark Mode ON" else "Dark Mode OFF", "SHIZUKU-FAST")
                val modeVal = if (on) 2 else 1
                if (putSecureInt(ctx, "ui_night_mode", modeVal)) {
                    return Triple(true, if (on) "Dark Mode ON" else "Dark Mode OFF", "SECURE")
                }
                ctx.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(false, "need WRITE_SECURE_SETTINGS", "SETTINGS")
            }
            "auto_rotate" -> {
                if (!Settings.System.canWrite(ctx)) {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return Triple(false, "need WRITE_SETTINGS", "SETTINGS")
                }
                Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0)
                Triple(true, if (on) "Auto-Rotate ON" else "Auto-Rotate OFF", "DIRECT")
            }
            "auto_brightness" -> {
                if (!Settings.System.canWrite(ctx)) {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return Triple(false, "need WRITE_SETTINGS", "SETTINGS")
                }
                val mode = if (on) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
                Triple(true, if (on) "Auto-Brightness ON" else "Auto-Brightness OFF", "DIRECT")
            }
            "location" -> {
                val cmd = if (on) "cmd location set-location-enabled true" else "cmd location set-location-enabled false"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Location ON" else "Location OFF", "SHIZUKU-FAST")
                @Suppress("DEPRECATION")
                val modeVal = if (on) Settings.Secure.LOCATION_MODE_HIGH_ACCURACY else Settings.Secure.LOCATION_MODE_OFF
                @Suppress("DEPRECATION")
                if (putSecureInt(ctx, Settings.Secure.LOCATION_MODE, modeVal)) {
                    return Triple(true, if (on) "Location ON" else "Location OFF", "SECURE")
                }
                ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(false, "need WRITE_SECURE_SETTINGS", "SETTINGS")
            }
            "battery_saver" -> {
                val cmd = if (on) "cmd power set-mode 1" else "cmd power set-mode 0"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Battery Saver ON" else "Battery Saver OFF", "SHIZUKU-FAST")
                if (putGlobalSecure(ctx, "low_power", if (on) 1 else 0)) {
                    return Triple(true, if (on) "Battery Saver ON" else "Battery Saver OFF", "SECURE")
                }
                ctx.startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(false, "need WRITE_SECURE_SETTINGS", "SETTINGS")
            }
            "dnd" -> {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null && nm.isNotificationPolicyAccessGranted) {
                    nm.setInterruptionFilter(
                        if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL
                    )
                    return Triple(true, if (on) "DND ON" else "DND OFF", "DIRECT")
                }
                if (ShizukuShell.runFast(if (on) "cmd notification set_dnd priority" else "cmd notification set_dnd off")) {
                    return Triple(true, if (on) "DND ON" else "DND OFF", "SHIZUKU-FAST")
                }
                ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(false, "need DND policy access", "SETTINGS")
            }
            "mute_media" -> {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return Triple(false, "no AudioManager", "DIRECT")
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                    0
                )
                Triple(true, if (on) "Media Muted" else "Media Unmuted", "DIRECT")
            }
            "silent_mode" -> {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return Triple(false, "no AudioManager", "DIRECT")
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (on && nm != null && !nm.isNotificationPolicyAccessGranted) {
                    am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    return Triple(true, "Ringer Vibrate (grant DND access for full Silent)", "DIRECT")
                }
                am.ringerMode = if (on) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
                Triple(true, if (on) "Ringer Silent" else "Ringer Normal", "DIRECT")
            }
            "vibrate_mode" -> {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return Triple(false, "no AudioManager", "DIRECT")
                am.ringerMode = if (on) AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_NORMAL
                Triple(true, if (on) "Ringer Vibrate" else "Ringer Normal", "DIRECT")
            }
            "nfc" -> {
                val cmd = if (on) "svc nfc enable" else "svc nfc disable"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "NFC ON" else "NFC OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened NFC settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "hotspot" -> {
                val cmd = if (on) "cmd wifi start-softap SelfPatch wpa2 12345678" else "cmd wifi stop-softap"
                if (ShizukuShell.runFast(cmd)) return Triple(true, if (on) "Hotspot ON" else "Hotspot OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Wireless settings", "SETTINGS")
            }
            "stay_awake" -> {
                if (putGlobalSecure(ctx, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, if (on) 7 else 0)) {
                    return Triple(true, if (on) "Stay Awake ON" else "Stay Awake OFF", "SECURE")
                }
                Triple(false, "need WRITE_SECURE_SETTINGS", "SECURE")
            }
            "touch_sounds" -> {
                if (!Settings.System.canWrite(ctx)) return Triple(false, "need WRITE_SETTINGS", "DIRECT")
                Settings.System.putInt(cr, Settings.System.SOUND_EFFECTS_ENABLED, if (on) 1 else 0)
                Triple(true, if (on) "Touch Sounds ON" else "Touch Sounds OFF", "DIRECT")
            }
            "haptics" -> {
                if (!Settings.System.canWrite(ctx)) return Triple(false, "need WRITE_SETTINGS", "DIRECT")
                Settings.System.putInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, if (on) 1 else 0)
                Triple(true, if (on) "Haptics ON" else "Haptics OFF", "DIRECT")
            }
            else -> Triple(false, "unknown setting: $id", "NONE")
        }
    }

    private fun executePanel(id: String, open: Boolean): Triple<Boolean, String, String> {
        val svc = MyAccessibilityService.instance ?: return Triple(false, "AccessibilityService offline", "A11Y")
        val actionId = when (id) {
            "panel_notifications" -> if (open) {
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            } else {
                AccessibilityService.GLOBAL_ACTION_BACK
            }
            "panel_quick_settings" -> if (open) {
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            } else {
                AccessibilityService.GLOBAL_ACTION_BACK
            }
            "panel_recents" -> if (open) {
                AccessibilityService.GLOBAL_ACTION_RECENTS
            } else {
                AccessibilityService.GLOBAL_ACTION_HOME
            }
            else -> return Triple(false, "unknown panel", "A11Y")
        }
        val ok = svc.performGlobalAction(actionId)
        return Triple(ok, if (ok) (if (open) "opened" else "closed") else "action failed", "A11Y")
    }

    private fun executeApp(ctx: Context, item: TwoStepItem, open: Boolean): Triple<Boolean, String, String> {
        val pkg = item.pkgName
        if (pkg.isBlank()) return Triple(false, "missing package", "DIRECT")
        if (open) {
            val intent = CommandRegistry.resolvePreWarmedIntent(pkg)
                ?: ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                ?: return Triple(false, "no launcher intent for $pkg", "DIRECT")
            ctx.startActivity(intent)
            return Triple(true, "opened ${item.name}", "DIRECT")
        } else {
            if (ShizukuShell.runFast("am force-stop $pkg")) {
                return Triple(true, "force-stopped ${item.name}", "SHIZUKU-FAST")
            }
            val svc = MyAccessibilityService.instance
            val activePkg = runCatching { svc?.rootInActiveWindow?.packageName?.toString() }.getOrNull().orEmpty()
            val lastPkg = MyAccessibilityService.lastPackage
            val pkgMatchesActive = activePkg.equals(pkg, ignoreCase = true) ||
                lastPkg.equals(pkg, ignoreCase = true) ||
                (activePkg.isNotBlank() && activePkg != ctx.packageName &&
                    item.aliases.any { it.length >= 4 && activePkg.contains(it, ignoreCase = true) })

            var sentHome = false
            if (svc != null && pkgMatchesActive) {
                sentHome = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            }
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            runCatching { am?.killBackgroundProcesses(pkg) }
            if (activePkg.isNotBlank() && !activePkg.equals(pkg, ignoreCase = true) && pkgMatchesActive) {
                runCatching { am?.killBackgroundProcesses(activePkg) }
            }
            val detail = if (sentHome) "closed ${item.name} (home + bg kill)" else "killed bg process (${item.name}; active=$activePkg)"
            return Triple(true, detail, if (sentHome) "A11Y+BG" else "BG_KILL")
        }
    }

    private fun setTorchWithHalRecovery(cm: CameraManager, camId: String, on: Boolean): Triple<Boolean, String, String> {
        try {
            cm.setTorchMode(camId, on)
            CommandRegistry.torchState = on
            return Triple(true, if (on) "torch ON" else "torch OFF", "DIRECT")
        } catch (e: CameraAccessException) {
            if (e.reason != CameraAccessException.CAMERA_IN_USE) throw e
            val ready = CountDownLatch(1)
            val cb = object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == camId) ready.countDown()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.registerTorchCallback(Executor { it.run() }, cb)
            } else {
                cm.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
            }
            try {
                ready.await(3000L, TimeUnit.MILLISECONDS)
            } finally {
                runCatching { cm.unregisterTorchCallback(cb) }
            }
            cm.setTorchMode(camId, on)
            CommandRegistry.torchState = on
            return Triple(true, if (on) "torch ON (after HAL release)" else "torch OFF (after HAL release)", "DIRECT-WAIT")
        }
    }

    private fun hasSecureSettings(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun putSecureInt(ctx: Context, key: String, value: Int): Boolean {
        if (!hasSecureSettings(ctx)) return false
        return runCatching { Settings.Secure.putInt(ctx.contentResolver, key, value) }.getOrDefault(false)
    }

    private fun putGlobalSecure(ctx: Context, key: String, value: Int): Boolean {
        if (!hasSecureSettings(ctx)) return false
        return runCatching { Settings.Global.putInt(ctx.contentResolver, key, value) }.getOrDefault(false)
    }
}