package com.selfpatch.app.fastvoice

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import android.location.LocationManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.selfpatch.app.MyAccessibilityService
import rikka.shizuku.Shizuku
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.HashMap
import java.util.Locale

enum class TwoStepKind { ON_OFF, OPEN_CLOSE }
enum class TwoStepCategory { SETTING, PANEL, APP }

data class TwoStepItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val kind: TwoStepKind,
    val category: TwoStepCategory,
    val pkgName: String = "",
    val aliases: List<String> = emptyList(),
    val readState: (Context) -> Boolean? = { null }
)

data class TwoStepResult(
    val ok: Boolean,
    val detail: String,
    val method: String,
    val latencyMs: Long
)

data class TwoStepVoiceMatch(
    val item: TwoStepItem,
    val turnOnOrOpen: Boolean,
    val matchedPhrase: String
)

data class TwoStepVoiceIndex(
    val items: List<TwoStepItem>,
    val exactMap: HashMap<String, TwoStepVoiceMatch>
)

object TwoStepCommands {

    private const val TAG = "CommandRouter"

    private val shizukuLock = Any()
    @Volatile private var shizukuProc: java.lang.Process? = null
    @Volatile private var shizukuWriter: BufferedWriter? = null

    private val APP_SPOKEN_ALIASES = mapOf(
        "camera" to listOf("camera", "cam", "photo"),
        "maps" to listOf("maps", "map", "google maps"),
        "youtube" to listOf("youtube", "you tube", "yt"),
        "whatsapp" to listOf("whatsapp", "whats app", "wa"),
        "chrome" to listOf("chrome", "browser"),
        "gmail" to listOf("gmail", "g mail", "mail", "email"),
        "settings" to listOf("settings", "setting"),
        "phone" to listOf("phone", "dialer", "call"),
        "messages" to listOf("messages", "message", "sms"),
        "photos" to listOf("photos", "gallery"),
        "calculator" to listOf("calculator", "calc"),
        "clock" to listOf("clock", "alarm", "timer"),
        "calendar" to listOf("calendar"),
        "instagram" to listOf("instagram", "insta"),
        "telegram" to listOf("telegram", "tg"),
        "spotify" to listOf("spotify", "music"),
        "files" to listOf("files", "file manager"),
        "play store" to listOf("play store", "playstore"),
        "shizuku" to listOf("shizuku")
    )

    fun fetchAll(ctx: Context): List<TwoStepItem> {
        val appCtx = ctx.applicationContext
        val pm = appCtx.packageManager
        val list = ArrayList<TwoStepItem>(80)

        if (pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH) || CommandRegistry.torchCameraId != null) {
            list.add(
                TwoStepItem(
                    "flash", "Flashlight", "Torch LED",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("flash", "flashlight", "flash light", "torch", "light", "plus", "flush")
                ) { CommandRegistry.torchState }
            )
        }

        if (pm.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
            list.add(
                TwoStepItem(
                    "wifi", "Wi-Fi", "Wireless network",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("wifi", "wi fi", "wireless")
                ) { c ->
                    runCatching { (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled }.getOrNull()
                }
            )
        }

        if (pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) {
            list.add(
                TwoStepItem(
                    "bluetooth", "Bluetooth", "BT radio",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("bluetooth", "blue tooth", "bt")
                ) { c ->
                    runCatching { (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled }.getOrNull()
                }
            )
        }

        if (pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            list.add(
                TwoStepItem(
                    "mobile_data", "Mobile Data", "Cellular data",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("mobile data", "data", "cellular data", "internet")
                ) { c ->
                    runCatching { Settings.Global.getInt(c.contentResolver, "mobile_data", 0) == 1 }.getOrNull()
                }
            )
        }

        list.add(
            TwoStepItem(
                "airplane", "Airplane Mode", "All radios off",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("airplane", "airplane mode", "aeroplane", "aeroplane mode", "flight mode", "flight")
            ) { c ->
                runCatching { Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "dark_mode", "Dark Mode", "System night theme",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("dark mode", "dark theme", "night mode", "dark")
            ) { c ->
                (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
        )

        list.add(
            TwoStepItem(
                "auto_rotate", "Auto-Rotate", "Screen orientation",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("auto rotate", "autorotate", "rotation", "screen rotation", "rotate")
            ) { c ->
                runCatching { Settings.System.getInt(c.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1 }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "auto_brightness", "Auto-Brightness", "Adaptive display",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("auto brightness", "adaptive brightness", "automatic brightness")
            ) { c ->
                runCatching {
                    Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                }.getOrNull()
            }
        )

        if (pm.hasSystemFeature(PackageManager.FEATURE_LOCATION)) {
            list.add(
                TwoStepItem(
                    "location", "Location (GPS)", "Location services",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("location", "gps")
                ) { c ->
                    runCatching {
                        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm?.isLocationEnabled
                        else {
                            @Suppress("DEPRECATION")
                            Settings.Secure.getInt(c.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
                        }
                    }.getOrNull()
                }
            )
        }

        list.add(
            TwoStepItem(
                "battery_saver", "Battery Saver", "Low power mode",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("battery saver", "power saver", "low power", "power saving")
            ) { c ->
                runCatching { (c.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "dnd", "Do Not Disturb", "Priority silence",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("dnd", "do not disturb", "dont disturb")
            ) { c ->
                runCatching {
                    val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "mute_media", "Mute Media", "Media audio stream",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("mute", "mute media", "media mute", "sound mute")
            ) { c ->
                runCatching { (c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "silent_mode", "Silent Ringer", "Ringer silent/normal",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("silent", "silent mode", "silent ringer")
            ) { c ->
                runCatching { (c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode == AudioManager.RINGER_MODE_SILENT }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "vibrate_mode", "Vibrate Ringer", "Ringer vibrate/normal",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("vibrate", "vibration", "vibrate mode")
            ) { c ->
                runCatching { (c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode == AudioManager.RINGER_MODE_VIBRATE }.getOrNull()
            }
        )

        if (pm.hasSystemFeature(PackageManager.FEATURE_NFC)) {
            list.add(
                TwoStepItem(
                    "nfc", "NFC", "Contactless radio",
                    TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                    aliases = listOf("nfc")
                ) { c ->
                    runCatching { NfcAdapter.getDefaultAdapter(c)?.isEnabled }.getOrNull()
                }
            )
        }

        list.add(
            TwoStepItem(
                "hotspot", "Wi-Fi Hotspot", "Portable tethering",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("hotspot", "hot spot", "wifi hotspot", "tethering")
            )
        )

        list.add(
            TwoStepItem(
                "stay_awake", "Stay Awake (USB)", "Keep screen on charging",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("stay awake", "keep awake")
            ) { c ->
                runCatching { Settings.Global.getInt(c.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0) != 0 }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "touch_sounds", "Touch Sounds", "UI tap audio",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("touch sounds", "touch sound", "tap sounds")
            ) { c ->
                runCatching { Settings.System.getInt(c.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 0) == 1 }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "haptics", "Haptic Feedback", "Touch vibration",
                TwoStepKind.ON_OFF, TwoStepCategory.SETTING,
                aliases = listOf("haptics", "haptic", "haptic feedback")
            ) { c ->
                runCatching { Settings.System.getInt(c.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 0) == 1 }.getOrNull()
            }
        )

        list.add(
            TwoStepItem(
                "panel_notifications", "Notification Shade", "System panel",
                TwoStepKind.OPEN_CLOSE, TwoStepCategory.PANEL,
                aliases = listOf("notifications", "notification", "notification shade", "notification panel")
            )
        )
        list.add(
            TwoStepItem(
                "panel_quick_settings", "Quick Settings", "System tiles panel",
                TwoStepKind.OPEN_CLOSE, TwoStepCategory.PANEL,
                aliases = listOf("quick settings", "control center")
            )
        )
        list.add(
            TwoStepItem(
                "panel_recents", "Recent Apps", "Overview switcher",
                TwoStepKind.OPEN_CLOSE, TwoStepCategory.PANEL,
                aliases = listOf("recents", "recent apps", "recent")
            )
        )

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrDefault(emptyList())
        val seenPkgs = HashSet<String>()
        val apps = ArrayList<TwoStepItem>(resolved.size)

        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == appCtx.packageName || !seenPkgs.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
            val normLabel = normalizeSpoken(label)
            val extraAliases = ArrayList<String>().apply {
                add(normLabel)
                APP_SPOKEN_ALIASES[normLabel]?.let { addAll(it) }
                if (normLabel.startsWith("google ")) add(normLabel.removePrefix("google ").trim())
            }.distinct()
            apps.add(
                TwoStepItem(
                    id = "app:$pkg",
                    name = label,
                    subtitle = pkg,
                    kind = TwoStepKind.OPEN_CLOSE,
                    category = TwoStepCategory.APP,
                    pkgName = pkg,
                    aliases = extraAliases
                )
            )
        }
        apps.sortBy { it.name.lowercase(Locale.US) }
        list.addAll(apps)

        Log.i(TAG, "Auto-fetched ${list.size} two-step commands (${list.count { it.kind == TwoStepKind.ON_OFF }} ON/OFF, ${apps.size} apps)")
        return list
    }

    /**
     * Pre-compiles an O(1) HashMap of all exact spoken phrases (prefix + suffix + fallback)
     * so partial-result matching runs in <0.1ms with zero regex or list scanning.
     */
    fun buildVoiceIndex(ctx: Context): TwoStepVoiceIndex {
        val items = fetchAll(ctx)
        val map = HashMap<String, TwoStepVoiceMatch>(items.size * 12)

        fun putIfAbsent(phrase: String, item: TwoStepItem, onOrOpen: Boolean) {
            val key = phrase.trim()
            if (key.isNotEmpty() && !map.containsKey(key)) {
                map[key] = TwoStepVoiceMatch(item, onOrOpen, key)
            }
        }

        // First pass: primary intent phrases (OPEN/CLOSE for apps/panels, ON/OFF for settings)
        for (item in items) {
            val names = (listOf(normalizeSpoken(item.name)) + item.aliases).distinct().filter { it.length >= 2 }
            if (item.kind == TwoStepKind.ON_OFF) {
                for (n in names) {
                    putIfAbsent("$n on", item, true)
                    putIfAbsent("$n chalu", item, true)
                    putIfAbsent("turn on $n", item, true)
                    putIfAbsent("switch on $n", item, true)
                    putIfAbsent("enable $n", item, true)
                    putIfAbsent("$n off", item, false)
                    putIfAbsent("$n of", item, false)
                    putIfAbsent("$n band", item, false)
                    putIfAbsent("turn off $n", item, false)
                    putIfAbsent("switch off $n", item, false)
                    putIfAbsent("disable $n", item, false)
                }
            } else {
                for (n in names) {
                    putIfAbsent("open $n", item, true)
                    putIfAbsent("launch $n", item, true)
                    putIfAbsent("start $n", item, true)
                    putIfAbsent("$n open", item, true)
                    putIfAbsent("$n kholo", item, true)
                    putIfAbsent("close $n", item, false)
                    putIfAbsent("exit $n", item, false)
                    putIfAbsent("kill $n", item, false)
                    putIfAbsent("stop $n", item, false)
                    putIfAbsent("$n close", item, false)
                    putIfAbsent("$n exit", item, false)
                }
            }
        }

        // Second pass: natural fallback so "open flash" / "close wifi" maps to ON/OFF when no app claims it
        for (item in items) {
            if (item.kind != TwoStepKind.ON_OFF) continue
            val names = (listOf(normalizeSpoken(item.name)) + item.aliases).distinct().filter { it.length >= 2 }
            for (n in names) {
                putIfAbsent("open $n", item, true)
                putIfAbsent("start $n", item, true)
                putIfAbsent("close $n", item, false)
                putIfAbsent("stop $n", item, false)
            }
        }

        // 1-word direct mute/unmute shortcuts
        items.firstOrNull { it.id == "mute_media" }?.let { muteItem ->
            putIfAbsent("mute", muteItem, true)
            putIfAbsent("unmute", muteItem, false)
        }

        Log.i(TAG, "Compiled O(1) voice table: ${map.size} exact phrases for ${items.size} commands")
        return TwoStepVoiceIndex(items, map)
    }

    /**
     * Sub-millisecond O(1) lookup against the trailing 1..4 unconsumed words of a live partial/final transcript.
     */
    fun matchTailO1(index: TwoStepVoiceIndex, words: List<String>, startIdx: Int, isPartial: Boolean): TwoStepVoiceMatch? {
        val end = words.size
        val avail = end - startIdx
        if (avail <= 0) return null

        val maxLen = minOf(4, avail)
        val minLen = if (isPartial) 2 else 1
        for (len in maxLen downTo minLen) {
            val phrase = joinRange(words, end - len, end)
            index.exactMap[phrase]?.let { return it }
        }
        return null
    }

    private fun joinRange(words: List<String>, from: Int, to: Int): String {
        if (to - from == 1) return words[from]
        val sb = StringBuilder(32)
        for (i in from until to) {
            if (i > from) sb.append(' ')
            sb.append(words[i])
        }
        return sb.toString()
    }

    fun tokenizeSpoken(raw: String): List<String> {
        val norm = normalizeSpoken(raw)
        if (norm.isEmpty()) return emptyList()
        return norm.split(' ').filter { it.isNotEmpty() }
    }

    fun normalizeSpoken(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastSpace = true
        for (ch in raw) {
            val c = ch.lowercaseChar()
            if ((c in 'a'..'z') || (c in '0'..'9')) {
                sb.append(c)
                lastSpace = false
            } else if (!lastSpace) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }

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
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Wi-Fi ON" else "Wi-Fi OFF", "SHIZUKU-FAST")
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
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Bluetooth ON" else "Bluetooth OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened BT settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "mobile_data" -> {
                val cmd = if (on) "svc data enable" else "svc data disable"
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Mobile Data ON" else "Mobile Data OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_DATA_USAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Data settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "airplane" -> {
                val cmd = if (on) "cmd connectivity airplane-mode enable" else "cmd connectivity airplane-mode disable"
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Airplane ON" else "Airplane OFF", "SHIZUKU-FAST")
                if (putGlobalSecure(ctx, Settings.Global.AIRPLANE_MODE_ON, if (on) 1 else 0)) {
                    return Triple(true, if (on) "Airplane flag ON" else "Airplane flag OFF", "SECURE")
                }
                ctx.startActivity(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened Airplane settings", "SETTINGS")
            }
            "dark_mode" -> {
                val cmd = if (on) "cmd uimode night yes" else "cmd uimode night no"
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Dark Mode ON" else "Dark Mode OFF", "SHIZUKU-FAST")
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
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Location ON" else "Location OFF", "SHIZUKU-FAST")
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
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Battery Saver ON" else "Battery Saver OFF", "SHIZUKU-FAST")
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
                if (runShizukuFast(if (on) "cmd notification set_dnd priority" else "cmd notification set_dnd off")) {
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
                if (runShizukuFast(cmd)) return Triple(true, if (on) "NFC ON" else "NFC OFF", "SHIZUKU-FAST")
                ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Triple(true, "opened NFC settings (start Shizuku for silent toggle)", "SETTINGS")
            }
            "hotspot" -> {
                val cmd = if (on) "cmd wifi start-softap SelfPatch wpa2 12345678" else "cmd wifi stop-softap"
                if (runShizukuFast(cmd)) return Triple(true, if (on) "Hotspot ON" else "Hotspot OFF", "SHIZUKU-FAST")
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
            if (runShizukuFast("am force-stop $pkg")) {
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

    fun warmShizuku(): Boolean {
        if (!isShizukuReady()) return false
        synchronized(shizukuLock) {
            return ensurePersistentShizukuLocked() != null
        }
    }

    fun isShizukuReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Persistent Shizuku shell: avoids fork/exec on every command (~2-5ms dispatch).
     */
    private fun runShizukuFast(cmd: String): Boolean {
        if (!isShizukuReady()) return false
        synchronized(shizukuLock) {
            for (attempt in 0..1) {
                val writer = ensurePersistentShizukuLocked() ?: return false
                val ok = runCatching {
                    writer.write(cmd)
                    writer.newLine()
                    writer.flush()
                    true
                }.getOrDefault(false)
                if (ok) return true
                closePersistentShizukuLocked()
            }
            return false
        }
    }

    private fun ensurePersistentShizukuLocked(): BufferedWriter? {
        val curProc = shizukuProc
        val curWriter = shizukuWriter
        if (curProc != null && curWriter != null && isProcAlive(curProc)) {
            return curWriter
        }
        closePersistentShizukuLocked()
        return runCatching {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val proc = m.invoke(null, arrayOf("sh"), null, null) as? java.lang.Process ?: return null
            // Drain stdout/stderr asynchronously so pipe buffers never stall
            Thread({ runCatching { proc.inputStream.bufferedReader().forEachLine { } } }, "ShizukuOut").apply { isDaemon = true; start() }
            Thread({ runCatching { proc.errorStream.bufferedReader().forEachLine { } } }, "ShizukuErr").apply { isDaemon = true; start() }
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            shizukuProc = proc
            shizukuWriter = w
            w
        }.getOrNull()
    }

    private fun isProcAlive(p: java.lang.Process): Boolean = runCatching {
        p.exitValue()
        false
    }.getOrDefault(true)

    private fun closePersistentShizukuLocked() {
        runCatching { shizukuWriter?.close() }
        runCatching { shizukuProc?.destroy() }
        shizukuWriter = null
        shizukuProc = null
    }
}