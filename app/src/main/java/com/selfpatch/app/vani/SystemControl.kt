package com.selfpatch.app.vani

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SystemControl {
    @Volatile private var cachedTorchId: String? = null

    fun warmUpFlash(ctx: Context): Boolean = runCatching {
        if (cachedTorchId != null) return true
        val cm = ctx.getSystemService(CameraManager::class.java)
        cachedTorchId = cm.cameraIdList.firstOrNull { cid ->
            val ch = cm.getCameraCharacteristics(cid)
            ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                ch.get(CameraCharacteristics.LENS_FACING) == android.hardware.camera2.CameraMetadata.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull { cid ->
            cm.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        cachedTorchId != null
    }.getOrDefault(false)

    fun flashFast(ctx: Context, on: Boolean): String {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cachedTorchId ?: cm.cameraIdList.firstOrNull { cid ->
            val ch = cm.getCameraCharacteristics(cid)
            ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                ch.get(CameraCharacteristics.LENS_FACING) == android.hardware.camera2.CameraMetadata.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull { cid ->
            cm.getCameraCharacteristics(cid).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw StepFailure("This phone has no flash")
        cachedTorchId = id
        cm.setTorchMode(id, on)
        return if (on) "Flash on" else "Flash off"
    }
    private val blockedKeys = setOf(
        "enabled_accessibility_services", "accessibility_enabled", "device_provisioned", "user_setup_complete",
    )

    private fun start(ctx: Context, i: Intent): Boolean =
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Exception) { false }

    private fun needWriteSettings(ctx: Context) {
        if (Settings.System.canWrite(ctx)) return
        start(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")))
        throw StepFailure("EXT OS needs 'Modify system settings'. I opened that page; switch it on, then retry.")
    }

    private fun internetPanel(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        else Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)

    private fun volumePanel(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_VOLUME)
        else Intent(Settings.ACTION_SOUND_SETTINGS)

    private fun settingsIntent(page: String, ctx: Context): Intent? {
        if (page.startsWith("app:")) {
            return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + page.removePrefix("app:")))
        }
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        return when (page.lowercase().replace(' ', '_')) {
            "settings", "main" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "internet" -> internetPanel()
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "volume" -> volumePanel()
            "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            "battery_optimization" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "apps" -> Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS)
            "default_apps" -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "security" -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "date" -> Intent(Settings.ACTION_DATE_SETTINGS)
            "language" -> Intent(Settings.ACTION_LOCALE_SETTINGS)
            "about" -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            "developer" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            "vpn" -> Intent(Settings.ACTION_VPN_SETTINGS)
            "data", "mobile_data" -> Intent(Settings.ACTION_DATA_USAGE_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "dnd_access" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "usage_access" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "notification_access" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "all_files" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) else Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            else -> null
        }
    }

    suspend fun run(svc: AccessibilityService, driver: ScreenDriver, key: String, value: String): String {
        val ctx: Context = svc
        val v = value.trim()
        return when (key.trim().lowercase()) {
            "brightness" -> {
                needWriteSettings(ctx)
                val cr = ctx.contentResolver
                if (v.equals("auto", true)) {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                    "Auto brightness on"
                } else {
                    val curPct = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
                    val pct = when (v.lowercase()) {
                        "up" -> curPct + 15
                        "down" -> curPct - 15
                        "max", "full" -> 100
                        "min", "low" -> 5
                        else -> v.trimEnd('%').toIntOrNull() ?: throw StepFailure("brightness needs 0-100, up, down, max, min or auto")
                    }
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (pct.coerceIn(0, 100) * 255 / 100).coerceAtLeast(1))
                    "Brightness set to ${pct.coerceIn(0, 100)}%"
                }
            }
            "volume" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val parts = if (v.contains(':')) v.split(":", limit = 2) else listOf("music", v)
                val p0 = parts[0].trim().lowercase()
                val p1 = parts[1].trim().lowercase()
                if (p0 == "mute" || p0 == "unmute" || p1 == "mute" || p1 == "unmute") {
                    val off = p0 == "unmute" || p1 == "unmute" || (p0 == "mute" && p1 in setOf("off", "false", "no"))
                    return run(svc, driver, "mute", if (off) "off" else "on")
                }
                val stream = when (p0) {
                    "music", "media" -> AudioManager.STREAM_MUSIC
                    "ring", "ringer" -> AudioManager.STREAM_RING
                    "alarm" -> AudioManager.STREAM_ALARM
                    "notification" -> AudioManager.STREAM_NOTIFICATION
                    "call" -> AudioManager.STREAM_VOICE_CALL
                    "system" -> AudioManager.STREAM_SYSTEM
                    else -> throw StepFailure("Unknown volume stream ${parts[0]}")
                }
                val max = am.getStreamMaxVolume(stream)
                val cur = am.getStreamVolume(stream)
                val level = when {
                    p1 == "up" -> cur + 1
                    p1 == "down" -> cur - 1
                    p1 == "max" -> max
                    p1 == "min" || p1 == "0" -> 0
                    p1.endsWith("%") -> (p1.trimEnd('%').toIntOrNull() ?: throw StepFailure("bad volume")) * max / 100
                    else -> p1.toIntOrNull() ?: throw StepFailure("volume needs a number, %, up, down, max or min")
                }.coerceIn(0, max)
                try {
                    am.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI)
                } catch (_: SecurityException) {
                    throw StepFailure("Do Not Disturb blocks changing this volume.")
                }
                "${parts[0]} volume is now ${am.getStreamVolume(stream)}/$max"
            }
            "mute" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val off = v.equals("off", true) || v.equals("false", true) || v.equals("unmute", true)
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (off) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                    AudioManager.FLAG_SHOW_UI,
                )
                val nowMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
                "Media is now ${if (nowMuted) "muted" else "unmuted"} (volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)})"
            }
            "media" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                fun keyEv(code: Int) {
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                }
                when (v.lowercase()) {
                    "pause", "stop" -> {
                        if (!am.isMusicActive) {
                            "Nothing is playing right now."
                        } else {
                            keyEv(KeyEvent.KEYCODE_MEDIA_PAUSE); delay(300)
                            if (am.isMusicActive) { keyEv(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(300) }
                            if (am.isMusicActive) { keyEv(KeyEvent.KEYCODE_MEDIA_STOP); delay(300) }
                            if (am.isMusicActive) { takeAudioFocus(am); delay(350) }
                            if (am.isMusicActive) "Audio is still playing; open the player and tap pause."
                            else "Paused: nothing is playing now."
                        }
                    }
                    "play", "resume" -> {
                        keyEv(KeyEvent.KEYCODE_MEDIA_PLAY); delay(350)
                        if (!am.isMusicActive) { keyEv(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(350) }
                        if (am.isMusicActive) "Playing now." else "Sent play but no player responded."
                    }
                    "play_pause", "toggle" -> {
                        keyEv(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); delay(350)
                        "Toggled; audio is now ${if (am.isMusicActive) "playing" else "not playing"}."
                    }
                    "next" -> { keyEv(KeyEvent.KEYCODE_MEDIA_NEXT); "Skipped to next track." }
                    "previous", "prev" -> { keyEv(KeyEvent.KEYCODE_MEDIA_PREVIOUS); "Previous track." }
                    else -> throw StepFailure("media needs pause, play, play_pause, next, previous or stop")
                }
            }
            "flash" -> {
                val want = when (v.lowercase()) {
                    "on", "true" -> true
                    "off", "false" -> false
                    else -> throw StepFailure("Use 'flash on' or 'flash off'")
                }
                flashFast(ctx, want)
            }
            "dnd" -> {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (!nm.isNotificationPolicyAccessGranted) {
                    start(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    throw StepFailure("EXT OS needs Do Not Disturb access. I opened that page; allow it, then retry.")
                }
                val on = v.equals("on", true) || v.equals("true", true)
                nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
                "Do Not Disturb ${if (on) "on" else "off"}"
            }
            "rotation" -> {
                needWriteSettings(ctx)
                val cr = ctx.contentResolver
                when (v.lowercase()) {
                    "auto", "on" -> Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1)
                    "portrait" -> {
                        Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                        Settings.System.putInt(cr, Settings.System.USER_ROTATION, 0)
                    }
                    "landscape" -> {
                        Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                        Settings.System.putInt(cr, Settings.System.USER_ROTATION, 1)
                    }
                    "off", "lock" -> Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
                    else -> throw StepFailure("rotation needs auto, portrait, landscape or lock")
                }
                "Rotation: $v"
            }
            "screen_timeout" -> {
                needWriteSettings(ctx)
                val s = v.removeSuffix("s").toIntOrNull() ?: throw StepFailure("screen_timeout needs seconds")
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, s.coerceIn(5, 1800) * 1000)
                "Screen timeout ${s}s"
            }
            "wake_screen" -> {
                val pm = ctx.getSystemService(PowerManager::class.java)
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                    "selfpatch:wake",
                )
                wl.acquire(15_000)
                "Screen woken"
            }
            "timer" -> {
                val s = v.toIntOrNull() ?: throw StepFailure("timer needs seconds")
                if (!start(ctx, Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s).putExtra(AlarmClock.EXTRA_SKIP_UI, true))) {
                    throw StepFailure("No clock app could set the timer")
                }
                "Timer set for ${s}s"
            }
            "alarm" -> {
                val hm = v.split(":")
                val hh = hm.getOrNull(0)?.trim()?.toIntOrNull() ?: throw StepFailure("alarm needs HH:MM (24h)")
                val mm = hm.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                if (!start(ctx, Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hh).putExtra(AlarmClock.EXTRA_MINUTES, mm).putExtra(AlarmClock.EXTRA_SKIP_UI, true))) {
                    throw StepFailure("No clock app could set the alarm")
                }
                String.format(Locale.US, "Alarm set for %02d:%02d", hh, mm)
            }
            "battery" -> {
                val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                if (lvl < 0) "Battery level is not available"
                else "Battery is at ${lvl * 100 / sc} percent${if (chg) " and charging" else ""}"
            }
            "time", "date" -> SimpleDateFormat(
                if (key.trim().equals("time", true)) "h:mm a" else "EEEE, d MMMM yyyy",
                Locale.getDefault(),
            ).format(Date())
            "ringer" -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val mode = when (v.lowercase()) {
                    "silent", "mute" -> AudioManager.RINGER_MODE_SILENT
                    "vibrate", "vibration" -> AudioManager.RINGER_MODE_VIBRATE
                    "normal", "ring", "sound", "on" -> AudioManager.RINGER_MODE_NORMAL
                    else -> throw StepFailure("ringer needs normal, vibrate or silent")
                }
                try {
                    am.ringerMode = mode
                } catch (_: SecurityException) {
                    start(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    throw StepFailure("EXT OS needs Do Not Disturb access to change ringer. I opened that page; allow it, then retry.")
                }
                "Ringer: ${v.lowercase()}"
            }
            "camera" -> {
                val i = when (v.lowercase()) {
                    "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                    "selfie", "front" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                        .putExtra("android.intent.extras.CAMERA_FACING", 1)
                        .putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                    else -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                }
                if (!start(ctx, i)) throw StepFailure("No camera app found")
                driver.pause(400)
                "Camera opened (${v.ifBlank { "photo" }})"
            }
            "clear_notifications" -> {
                val n = NotificationCleaner.instance
                if (n == null) {
                    start(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    throw StepFailure("EXT OS needs Notification access to clear notifications. I opened that page; switch EXT OS on, then retry.")
                }
                val before = n.activeNotifications.size
                n.cancelAllNotifications()
                delay(300)
                val left = n.activeNotifications.size
                if (left == 0) "Cleared $before notifications."
                else "Cleared ${before - left} of $before; $left ongoing ones remain."
            }
            "show_alarms" -> {
                if (!start(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS))) throw StepFailure("No clock app found")
                "Showing alarms"
            }
            "show_timers" -> {
                if (!start(ctx, Intent(AlarmClock.ACTION_SHOW_TIMERS))) throw StepFailure("No clock app found")
                "Showing timers"
            }
            "font_scale" -> {
                needWriteSettings(ctx)
                val f = v.toFloatOrNull() ?: throw StepFailure("font_scale needs a number like 1.0")
                Settings.System.putFloat(ctx.contentResolver, Settings.System.FONT_SCALE, f.coerceIn(0.85f, 1.5f))
                "Font scale ${f.coerceIn(0.85f, 1.5f)}"
            }
            "mobile_data", "data" -> Tier0Shell.mobileData(parseWant(v, "Mobile data"))
                ?: toggleViaQuickSettingsOrSettings(
                    ctx, driver, internetPanel(), v, "Mobile data", listOf("Mobile data", "Cellular data", "Data", "Internet"),
                )
            "battery_saver" -> Tier0Shell.batterySaver(ctx, parseWant(v, "Battery saver"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS), v, "Battery saver", listOf("Battery Saver", "Power saving", "Power saver"),
                )
            "hotspot" -> Tier0Shell.hotspot(parseWant(v, "Hotspot"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent("android.settings.TETHER_SETTINGS"), v, "Hotspot", listOf("Hotspot", "Mobile Hotspot", "Wi-Fi hotspot"),
                )
            "dark_mode" -> Tier0Shell.darkMode(ctx, parseWant(v, "Dark mode"))
                ?: toggleViaQuickSettings(driver, v, "Dark mode", listOf("Dark theme", "Dark mode", "Night mode"))
                ?: run {
                    start(ctx, Intent(Settings.ACTION_DISPLAY_SETTINGS))
                    driver.pause(500)
                    "Opened Display settings for Dark mode"
                }
            "wifi" -> Tier0Shell.wifi(parseWant(v, "Wi-Fi"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_WIFI_SETTINGS), v, "Wi-Fi", listOf("Wi-Fi", "Internet"),
                )
            "bluetooth" -> Tier0Shell.bluetooth(parseWant(v, "Bluetooth"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_BLUETOOTH_SETTINGS), v, "Bluetooth", listOf("Bluetooth"),
                )
            "airplane" -> Tier0Shell.airplane(parseWant(v, "Airplane mode"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS), v, "Airplane mode", listOf("Airplane mode", "Flight mode", "Aeroplane"),
                )
            "nfc" -> Tier0Shell.nfc(parseWant(v, "NFC"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_NFC_SETTINGS), v, "NFC", listOf("NFC"),
                )
            "location" -> Tier0Shell.location(ctx, parseWant(v, "Location"))
                ?: toggleViaSettingsOrQuickSettings(
                    ctx, driver, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), v, "Location", listOf("Location"),
                )
            "close_app" -> Tier0Shell.closeApp(v)
                ?: throw StepFailure("Closing apps directly needs Shizuku permission enabled in PERM -> SHIZUKU.")
            "open_settings" -> {
                val i = settingsIntent(v, ctx) ?: throw StepFailure("Unknown settings page \"$v\"")
                if (!start(ctx, i)) throw StepFailure("This phone has no screen for \"$v\"")
                driver.pause(500)
                "Opened settings: $v"
            }
            "setting_put" -> {
                val (ns, k, value2) = parseSetting(v, true)
                if (k in blockedKeys) throw StepFailure("Changing $k is blocked for safety")
                val cr = ctx.contentResolver
                when (ns) {
                    "system" -> { needWriteSettings(ctx); Settings.System.putString(cr, k, value2) }
                    "secure", "global" -> {
                        if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
                            throw StepFailure("Needs WRITE_SECURE_SETTINGS via adb: adb shell pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS")
                        }
                        if (ns == "secure") Settings.Secure.putString(cr, k, value2) else Settings.Global.putString(cr, k, value2)
                    }
                    else -> throw StepFailure("namespace must be system, secure or global")
                }
                "Set $ns.$k"
            }
            "setting_get" -> {
                val (ns, k, _) = parseSetting(v, false)
                val cr = ctx.contentResolver
                val r = when (ns) {
                    "system" -> Settings.System.getString(cr, k)
                    "secure" -> Settings.Secure.getString(cr, k)
                    "global" -> Settings.Global.getString(cr, k)
                    else -> throw StepFailure("namespace must be system, secure or global")
                }
                "$ns.$k = ${r ?: "(not set)"}"
            }
            else -> throw StepFailure("Unknown system setting \"$key\"")
        }
    }

    private suspend fun takeAudioFocus(am: AudioManager) {
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener { }.build()
            am.requestAudioFocus(req)
            delay(250)
            am.abandonAudioFocusRequest(req)
        }
    }

    private fun parseSetting(v: String, needValue: Boolean): Triple<String, String, String> {
        val ns = v.substringBefore(':', "").trim().lowercase()
        val rest = v.substringAfter(':', "")
        val k = rest.substringBefore('=').trim()
        if (ns.isEmpty() || k.isEmpty()) throw StepFailure("Format: namespace:key=value (system, secure or global)")
        val value = rest.substringAfter('=', "")
        if (needValue && !rest.contains('=')) throw StepFailure("Format: namespace:key=value")
        return Triple(ns, k, value)
    }

    private fun parseWant(want: String, label: String): Boolean? = when (want.lowercase()) {
        "on", "true", "enable" -> true
        "off", "false", "disable" -> false
        "toggle", "" -> null
        else -> throw StepFailure("$label needs on, off or toggle")
    }

    private suspend fun toggleViaSettingsOrQuickSettings(
        ctx: Context,
        driver: ScreenDriver,
        i: Intent,
        want: String,
        label: String,
        tileLabels: List<String>,
    ): String {
        val w = parseWant(want, label)
        if (start(ctx, i)) {
            var sw: UiNode? = null
            for (n in 0 until 20) {
                driver.pause(180)
                sw = driver.root()?.walk()?.firstOrNull { it.checked != null && it.visible }
                if (sw != null) break
            }
            if (sw != null) {
                val now = sw.checked == true
                if (w == null || w != now) {
                    if (!sw.click() && !driver.tapAt(sw.bounds.cx, sw.bounds.cy)) {
                        throw StepFailure("Could not press the $label switch")
                    }
                    driver.pause(550)
                }
                val after = driver.root()?.walk()?.firstOrNull { it.checked != null && it.visible }?.checked
                driver.back()
                return "$label is now ${if (after == true) "on" else "off"}"
            }
            driver.back()
        }
        return toggleViaQuickSettings(driver, want, label, tileLabels)
            ?: "Opened $label settings but found no switch."
    }

    private suspend fun toggleViaQuickSettingsOrSettings(
        ctx: Context,
        driver: ScreenDriver,
        i: Intent,
        want: String,
        label: String,
        tileLabels: List<String>,
    ): String {
        toggleViaQuickSettings(driver, want, label, tileLabels)?.let { return it }
        return toggleViaSettingsOrQuickSettings(ctx, driver, i, want, label, tileLabels)
    }

    private suspend fun toggleViaQuickSettings(
        driver: ScreenDriver,
        want: String,
        label: String,
        tileLabels: List<String>,
    ): String? {
        val w = parseWant(want, label)
        if (!driver.global("quick_settings")) return null
        var tile: UiNode? = null
        for (n in 0 until 12) {
            driver.pause(150)
            tile = driver.root()?.walk()?.firstOrNull { node ->
                node.visible && tileLabels.any { t ->
                    node.text?.contains(t, true) == true || node.contentDesc?.contains(t, true) == true
                }
            }
            if (tile != null) break
        }
        if (tile == null) {
            if (!driver.global("dismiss_shade")) driver.back()
            return null
        }
        val stateText = ((tile.text ?: "") + " " + (tile.contentDesc ?: "")).lowercase()
        val now = tile.checked ?: when {
            stateText.contains(" on") || stateText.endsWith("on") -> true
            stateText.contains(" off") || stateText.endsWith("off") -> false
            else -> null
        }
        if (w == null || now == null || w != now) {
            if (!tile.click()) driver.tapAt(tile.bounds.cx, tile.bounds.cy)
            driver.pause(400)
        }
        if (!driver.global("dismiss_shade")) driver.back()
        val finalState = when {
            w != null -> if (w) "on" else "off"
            now != null -> if (!now) "on" else "off"
            else -> "toggled"
        }
        return "$label $finalState"
    }

    fun call(ctx: Context, number: String): String {
        val granted = ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val ok = start(ctx, Intent(if (granted) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number))))
        if (!ok) throw StepFailure("No phone app could place the call")
        return if (granted) "Calling $number" else "Opened dialer with $number"
    }
}
