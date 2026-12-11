package com.selfpatch.app.fastvoice

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.LocationManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import java.util.Locale

internal object TwoStepCatalog {

    private const val TAG = "CommandRouter"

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
            val normLabel = TwoStepVoiceMatcher.normalizeSpoken(label)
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
}