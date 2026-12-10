package com.selfpatch.app.hephaestus

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.condylostylus.CondylostylusOpCodes
import com.selfpatch.app.vani.AppResolver
import com.selfpatch.app.vani.SystemControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

// Maps EVERY installed launcher app and EVERY Android setting/toggle on the phone
// with misspelling dictionaries, phonetic normalization, and Levenshtein fuzzy matching.
object PhoneCommandMapper {

    private const val TAG = "PhoneMapper"

    data class MappedHit(
        val route: String,
        val reply: String,
        val frames: List<CondylostylusOpCodes.Frame> = emptyList(),
    )

    private data class IndexedApp(
        val pkg: String,
        val label: String,
        val normLabel: String,
        val compactLabel: String,
        val tokens: List<String>,
        val skeleton: String,
    )

    @Volatile private var appIndex: List<IndexedApp> = emptyList()
    @Volatile private var indexedAtMs: Long = 0L

    private val APP_ALIASES: Map<String, String> = mapOf(
        "camera" to "camera", "camra" to "camera", "kamra" to "camera", "khamera" to "camera",
        "cam" to "camera", "photo" to "camera", "selfie" to "camera",
        "gallery" to "photos", "galery" to "photos", "gallary" to "photos", "fotos" to "photos", "pictures" to "photos",
        "youtube" to "youtube", "you tube" to "youtube", "utube" to "youtube", "u tube" to "youtube",
        "yt" to "youtube", "yutube" to "youtube", "yotube" to "youtube",
        "spotify" to "spotify", "spotyfy" to "spotify", "spot ify" to "spotify", "music" to "yt music",
        "whatsapp" to "whatsapp", "whats app" to "whatsapp", "watsapp" to "whatsapp", "watsap" to "whatsapp",
        "what's up" to "whatsapp", "whatsup" to "whatsapp", "wa" to "whatsapp", "watts app" to "whatsapp",
        "instagram" to "instagram", "insta" to "instagram", "instgram" to "instagram", "insta gram" to "instagram",
        "telegram" to "telegram", "tele gram" to "telegram", "tg" to "telegram", "teligram" to "telegram",
        "facebook" to "facebook", "fb" to "facebook", "face book" to "facebook",
        "messages" to "messages", "message" to "messages", "sms" to "messages", "text" to "messages", "msg" to "messages",
        "phone" to "phone", "dialer" to "phone", "call" to "phone", "dialler" to "phone", "caller" to "phone",
        "contacts" to "contacts", "contact" to "contacts", "phonebook" to "contacts",
        "chrome" to "chrome", "crome" to "chrome", "krome" to "chrome", "chrom" to "chrome", "browser" to "chrome",
        "gmail" to "gmail", "g mail" to "gmail", "email" to "gmail", "mail" to "gmail", "jee mail" to "gmail",
        "maps" to "maps", "map" to "maps", "google maps" to "maps", "navigation" to "maps",
        "drive" to "drive", "google drive" to "drive",
        "play store" to "play store", "playstore" to "play store", "play" to "play store", "app store" to "play store",
        "calendar" to "calendar", "calender" to "calendar", "calander" to "calendar",
        "calculator" to "calculator", "calc" to "calculator", "kalkulator" to "calculator", "calculater" to "calculator",
        "clock" to "clock", "alarm" to "clock", "timer" to "clock", "stopwatch" to "clock",
        "files" to "files", "file manager" to "files", "my files" to "files", "folder" to "files",
        "notes" to "keep notes", "keep" to "keep notes", "notepad" to "keep notes",
        "gpay" to "gpay", "g pay" to "gpay", "google pay" to "gpay", "gp" to "gpay",
        "phonepe" to "phonepe", "phone pe" to "phonepe", "phone pay" to "phonepe", "fonpe" to "phonepe",
        "paytm" to "paytm", "pay tm" to "paytm", "pay team" to "paytm", "petm" to "paytm",
        "swiggy" to "swiggy", "swigy" to "swiggy", "svigi" to "swiggy",
        "zomato" to "zomato", "jomato" to "zomato", "zamato" to "zomato",
        "amazon" to "amazon", "amzon" to "amazon", "amezon" to "amazon",
        "flipkart" to "flipkart", "flip cart" to "flipkart", "flipcard" to "flipkart",
        "jio" to "myjio", "my jio" to "myjio", "jio fiber" to "myjio",
        "airtel" to "airtel", "air tell" to "airtel", "artel" to "airtel",
        "irctc" to "irctc", "train" to "irctc", "redbus" to "redbus", "red bus" to "redbus",
        "quotex" to "quotex", "kotex" to "quotex", "qtex" to "quotex", "quote x" to "quotex",
        "olymp" to "olymp trade", "olymp trade" to "olymp trade", "olymptrade" to "olymp trade", "olimp" to "olymp trade",
        "pocket option" to "pocket option", "pocket" to "pocket option", "poket" to "pocket option",
        "delta" to "delta exchange", "delta exchange" to "delta exchange",
        "iq option" to "iq option", "iq" to "iq option",
        "shizuku" to "shizuku", "shizoku" to "shizuku", "she zuku" to "shizuku", "suzuku" to "shizuku", "sizuku" to "shizuku",
        "github" to "github", "git hub" to "github", "get hub" to "github",
        "termux" to "termux", "turmux" to "termux", "terminal" to "termux",
        "claude" to "claude", "cloud" to "claude", "clod" to "claude",
        "chatgpt" to "chatgpt", "chat gpt" to "chatgpt", "gpt" to "chatgpt",
        "gemini" to "gemini", "jemini" to "gemini", "geminy" to "gemini",
        "ext os" to "ext os", "extos" to "ext os", "selfpatch" to "ext os",
    )

    private val SETTINGS_PAGE_MAP: List<Pair<String, List<String>>> = listOf(
        "wifi" to listOf("wifi settings", "wi fi settings", "waifai settings", "network settings", "wireless settings"),
        "internet" to listOf("internet panel", "internet settings", "connectivity", "network panel"),
        "bluetooth" to listOf("bluetooth settings", "blue tooth settings", "blutooth settings", "bt settings", "paired devices"),
        "airplane" to listOf("airplane settings", "aeroplane settings", "flight mode settings"),
        "nfc" to listOf("nfc settings", "near field settings", "tap and pay"),
        "location" to listOf("location settings", "gps settings", "maps location settings"),
        "display" to listOf("display settings", "display", "screen settings", "brightness settings", "wallpaper settings"),
        "sound" to listOf("sound settings", "audio settings", "ringtone settings", "ringtone", "sound and vibration"),
        "volume" to listOf("volume settings", "volume panel", "sound panel"),
        "battery" to listOf("battery settings", "battery usage", "power settings", "batry settings"),
        "battery_optimization" to listOf("battery optimization", "battery optimisation", "unrestricted battery", "background battery"),
        "apps" to listOf("app settings", "apps settings", "manage apps", "all apps settings", "installed apps", "applications"),
        "default_apps" to listOf("default apps", "default browser", "default assistant"),
        "accessibility" to listOf("accessibility", "accessibility settings", "accessability", "a11y settings", "access ability"),
        "security" to listOf("security settings", "security", "lock settings", "fingerprint", "biometrics", "privacy settings"),
        "storage" to listOf("storage", "storage settings", "storaj", "internal storage", "disk space", "memory space"),
        "date" to listOf("date settings", "time settings", "date and time", "clock settings"),
        "language" to listOf("language settings", "languages", "keyboard settings", "input settings"),
        "about" to listOf("about phone", "about device", "device info", "system info", "phone info"),
        "developer" to listOf("developer options", "developer settings", "dev options", "usb debugging", "wireless debugging", "adb settings"),
        "vpn" to listOf("vpn settings", "vpn"),
        "data" to listOf("data usage", "mobile data settings", "sim settings", "sim card", "cellular settings"),
        "notifications" to listOf("notification settings", "notifications settings", "app notifications"),
        "write_settings" to listOf("modify system settings", "write settings"),
        "overlay" to listOf("overlay settings", "display over apps", "draw over apps", "appear on top"),
        "dnd_access" to listOf("dnd access", "do not disturb access", "do not disturb settings"),
        "usage_access" to listOf("usage access", "usage stats"),
        "notification_access" to listOf("notification access", "notification listener"),
        "all_files" to listOf("all files access", "file access settings", "manage all files"),
        "settings" to listOf("settings", "setting", "seting", "setings", "phone settings", "system settings", "open settings"),
    )

    fun refreshIndex(ctx: Context, force: Boolean = false): Int {
        val now = System.currentTimeMillis()
        if (!force && appIndex.isNotEmpty() && now - indexedAtMs < 120_000L) {
            return appIndex.size
        }
        val installed = AppResolver.installed(ctx, fresh = true)
        appIndex = installed.map { a ->
            val nl = normalize(a.label)
            val comp = nl.replace(" ", "")
            IndexedApp(
                pkg = a.pkg,
                label = a.label,
                normLabel = nl,
                compactLabel = comp,
                tokens = nl.split(" ").filter { it.isNotEmpty() },
                skeleton = consonantSkeleton(comp),
            )
        }
        indexedAtMs = now
        Log.i(TAG, "Indexed ${appIndex.size} installed launcher apps on device")
        return appIndex.size
    }

    fun mappedAppCount(ctx: Context): Int = refreshIndex(ctx, force = false)

    fun resolveAndBuild(ctx: Context, rawUtterance: String): MappedHit? {
        refreshIndex(ctx, force = false)
        val norm = normalize(rawUtterance)
        if (norm.isEmpty()) return null

        matchSystemControls(ctx, norm)?.let { return it }
        matchSettingsPage(ctx, norm)?.let { return it }
        matchInstalledApp(ctx, norm)?.let { return it }
        return null
    }

    private fun tier0Flags(boolTrue: Boolean): Byte {
        var f = CondylostylusOpCodes.FLAG_TIER0.toInt()
        if (boolTrue) f = f or CondylostylusOpCodes.FLAG_BOOL_TRUE.toInt()
        return f.toByte()
    }

    private fun matchSystemControls(ctx: Context, q: String): MappedHit? {
        val appCtx = ctx.applicationContext

        if (q in setOf("camera", "camra", "kamra", "khamera", "open camera", "launch camera", "take photo", "click photo")) {
            val ok = startIntent(appCtx, Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            return if (ok) MappedHit("phone-camera", "Camera opened.") else null
        }
        if (q.contains("selfie") || q.contains("front camera")) {
            val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                .putExtra("android.intent.extras.CAMERA_FACING", 1)
                .putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            if (startIntent(appCtx, i)) return MappedHit("phone-camera-front", "Front camera opened.")
        }
        if (q.contains("video camera") || q.contains("record video")) {
            if (startIntent(appCtx, Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA))) {
                return MappedHit("phone-camera-video", "Video camera opened.")
            }
        }

        if (q.contains("volume") || q.contains("volum") || q.contains("sound") ||
            q in setOf("mute", "unmute", "louder", "quieter", "max volume", "full volume", "silent")
        ) {
            val am = appCtx.getSystemService(AudioManager::class.java)
            if (am != null) {
                val stream = when {
                    q.contains("ring") -> AudioManager.STREAM_RING
                    q.contains("alarm") -> AudioManager.STREAM_ALARM
                    q.contains("call") -> AudioManager.STREAM_VOICE_CALL
                    else -> AudioManager.STREAM_MUSIC
                }
                val max = am.getStreamMaxVolume(stream)
                val cur = am.getStreamVolume(stream)
                val numMatch = Regex("""\b(\d{1,3})\b""").find(q)?.groupValues?.get(1)?.toIntOrNull()
                return when {
                    q.contains("unmute") -> {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Unmuted.")
                    }
                    q.contains("mute") -> {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Muted.")
                    }
                    q.contains("up") || q.contains("increase") || q.contains("louder") || q.contains("raise") -> {
                        val next = (cur + maxOf(1, max / 7)).coerceAtMost(max)
                        am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Volume up.")
                    }
                    q.contains("down") || q.contains("decrease") || q.contains("quieter") || q.contains("lower") -> {
                        val next = (cur - maxOf(1, max / 7)).coerceAtLeast(0)
                        am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Volume down.")
                    }
                    q.contains("max") || q.contains("full") -> {
                        am.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Maximum volume.")
                    }
                    q.contains("min") || q.contains("zero") -> {
                        am.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Volume zero.")
                    }
                    numMatch != null -> {
                        val target = (numMatch.coerceIn(0, 100) * max / 100).coerceIn(0, max)
                        am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                        MappedHit("phone-volume", "Volume $numMatch percent.")
                    }
                    else -> null
                }
            }
        }

        if (q.contains("brightness") || q.contains("britness") || q.contains("brightnes") ||
            q in setOf("brighter", "dim screen", "dimmer", "max brightness", "full brightness", "low brightness", "auto brightness")
        ) {
            if (!Settings.System.canWrite(appCtx)) {
                startIntent(appCtx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${appCtx.packageName}")))
                return MappedHit("phone-brightness", "Enable modify system settings to control brightness.")
            }
            val cr = appCtx.contentResolver
            val curPct = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255
            val numMatch = Regex("""\b(\d{1,3})\b""").find(q)?.groupValues?.get(1)?.toIntOrNull()
            return if (q.contains("auto")) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                MappedHit("phone-brightness", "Auto brightness on.")
            } else {
                val pct = when {
                    q.contains("max") || q.contains("full") -> 100
                    q.contains("min") || q.contains("low") -> 8
                    q.contains("up") || q.contains("increase") || q.contains("brighter") -> (curPct + 20).coerceAtMost(100)
                    q.contains("down") || q.contains("decrease") || q.contains("dim") -> (curPct - 20).coerceAtLeast(5)
                    numMatch != null -> numMatch.coerceIn(5, 100)
                    else -> return null
                }
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (pct * 255 / 100).coerceAtLeast(2))
                MappedHit("phone-brightness", "Brightness $pct percent.")
            }
        }

        val globalAction = when {
            q.contains("notification") && (q.contains("open") || q.contains("show") || q.contains("pull") || q == "notifications") ->
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS to "Notifications."
            q.contains("quick setting") || q.contains("control center") ->
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS to "Quick settings."
            q.contains("power menu") || q.contains("power dialog") ->
                AccessibilityService.GLOBAL_ACTION_POWER_DIALOG to "Power menu."
            q.contains("split screen") ->
                AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN to "Split screen."
            q in setOf("dismiss shade", "close notifications", "hide notifications") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE to "Shade closed."
            else -> null
        }
        if (globalAction != null) {
            val frame = CondylostylusOpCodes.Frame(
                CondylostylusOpCodes.OP_GLOBAL_ACTION,
                tier0Flags(false),
                arg1 = globalAction.first,
            )
            return MappedHit("phone-global", globalAction.second, listOf(frame))
        }

        val svc = MyAccessibilityService.instance
        if (svc != null) {
            val sysPair: Pair<String, String>? = when {
                q.contains("hotspot") || q.contains("hot spot") || q.contains("tether") ->
                    "hotspot" to inferToggleWord(q)
                q.contains("location") || q.contains("gps") ->
                    "location" to inferToggleWord(q)
                q.contains("nfc") ->
                    "nfc" to inferToggleWord(q)
                q.contains("battery saver") || q.contains("power saver") || q.contains("low power") ->
                    "battery_saver" to inferToggleWord(q)
                q.contains("do not disturb") || q.contains("dnd") ->
                    "dnd" to inferToggleWord(q)
                q.contains("rotate") || q.contains("rotation") -> when {
                    q.contains("portrait") -> "rotation" to "portrait"
                    q.contains("landscape") -> "rotation" to "landscape"
                    q.contains("off") || q.contains("lock") -> "rotation" to "lock"
                    else -> "rotation" to "auto"
                }
                q.contains("ringer") || q == "vibrate" || q == "vibration" || q == "silent mode" -> when {
                    q.contains("vibrat") -> "ringer" to "vibrate"
                    q.contains("silent") || q.contains("mute") -> "ringer" to "silent"
                    else -> "ringer" to "normal"
                }
                q.contains("clear notification") || q.contains("clean notification") ->
                    "clear_notifications" to ""
                q in setOf("pause music", "pause media", "stop music", "pause") -> "media" to "pause"
                q in setOf("play music", "resume music", "resume", "play") -> "media" to "play"
                q in setOf("next song", "next track", "skip song", "skip track") -> "media" to "next"
                q in setOf("previous song", "previous track", "last song") -> "media" to "previous"
                else -> null
            }
            if (sysPair != null) {
                val res = runCatching {
                    runBlocking(Dispatchers.IO) { SystemControl.run(svc, svc.driver(), sysPair.first, sysPair.second) }
                }.getOrNull()
                if (!res.isNullOrBlank()) {
                    return MappedHit("phone-sys:${sysPair.first}", res)
                }
            }
        }
        return null
    }

    private fun matchSettingsPage(ctx: Context, q: String): MappedHit? {
        val cleaned = q
            .replace(Regex("""^(?:open|show|go to|launch|start)\s+"""), "")
            .trim()
        if (cleaned.isEmpty()) return null

        for ((pageKey, aliases) in SETTINGS_PAGE_MAP) {
            if (aliases.any { cleaned == it }) {
                return openSettingDirect(ctx, pageKey)
            }
        }

        val looksLikeSetting = cleaned.contains("setting") || cleaned.contains("seting") ||
            cleaned.contains("option") || cleaned.contains("access") ||
            cleaned.contains("storage") || cleaned.contains("storaj") ||
            cleaned.contains("developer") || cleaned.contains("about phone") ||
            cleaned.contains("overlay") || cleaned.contains("usage")
        if (looksLikeSetting) {
            var bestKey: String? = null
            var bestScore = 0.0
            for ((pageKey, aliases) in SETTINGS_PAGE_MAP) {
                for (a in aliases) {
                    val sim = similarity(cleaned, a)
                    if (sim > bestScore) {
                        bestScore = sim
                        bestKey = pageKey
                    }
                }
            }
            if (bestKey != null && bestScore >= 0.72) {
                return openSettingDirect(ctx, bestKey)
            }
        }
        return null
    }

    private fun openSettingDirect(ctx: Context, page: String): MappedHit? {
        val appCtx = ctx.applicationContext
        val pkgUri = Uri.parse("package:${appCtx.packageName}")
        val intent = when (page) {
            "settings" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "internet" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "volume" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_VOLUME) else Intent(Settings.ACTION_SOUND_SETTINGS)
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
            "data" -> Intent(Settings.ACTION_DATA_USAGE_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, appCtx.packageName)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "dnd_access" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "usage_access" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "notification_access" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "all_files" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) else Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            else -> null
        } ?: return null

        val ok = startIntent(appCtx, intent)
        val pretty = page.replace('_', ' ')
        return if (ok) MappedHit("phone-setting:$page", "Opened $pretty.") else null
    }

    private fun matchInstalledApp(ctx: Context, q: String): MappedHit? {
        val explicitLaunch = q.startsWith("open ") || q.startsWith("launch ") ||
            q.startsWith("start ") || q.startsWith("run ")
        var target = q
            .replace(Regex("""^(?:open|launch|start|run)\s+"""), "")
            .replace(Regex("""^(?:the|my)\s+"""), "")
            .replace(Regex("""\s+app$"""), "")
            .trim()
        if (target.length < 2) return null

        APP_ALIASES[target]?.let { target = it } ?: run {
            var bestAliasTarget: String? = null
            var bestAliasSim = 0.0
            for ((k, v) in APP_ALIASES) {
                if (abs(k.length - target.length) > 3) continue
                val sim = similarity(target, k)
                if (sim > bestAliasSim) {
                    bestAliasSim = sim
                    bestAliasTarget = v
                }
            }
            if (bestAliasTarget != null && bestAliasSim >= 0.80) {
                target = bestAliasTarget
            }
        }

        val apps = appIndex
        if (apps.isEmpty()) return null

        val compactQ = target.replace(" ", "")
        val skelQ = consonantSkeleton(compactQ)

        val exact = apps.firstOrNull {
            it.normLabel == target || it.compactLabel == compactQ || it.pkg.equals(target, ignoreCase = true)
        }
        if (exact != null) return launchAppHit(exact)

        val prefix = apps.firstOrNull {
            it.normLabel.startsWith(target) || it.tokens.any { tok -> tok == target }
        }
        if (prefix != null) return launchAppHit(prefix)

        var bestApp: IndexedApp? = null
        var bestScore = 0.0
        for (app in apps) {
            val s1 = similarity(target, app.normLabel)
            val s2 = similarity(compactQ, app.compactLabel)
            val s3 = app.tokens.maxOfOrNull { similarity(target, it) } ?: 0.0
            val s4 = if (skelQ.length >= 3 && app.skeleton == skelQ) 0.88 else 0.0
            val score = maxOf(s1, s2, s3 * 0.96, s4)
            if (score > bestScore) {
                bestScore = score
                bestApp = app
            }
        }

        val minThresh = if (explicitLaunch) 0.64 else 0.78
        if (bestApp != null && bestScore >= minThresh) {
            Log.i(TAG, "Fuzzy app match: '$q' -> '${bestApp.label}' (${bestApp.pkg}) score=${String.format(Locale.US, "%.2f", bestScore)}")
            return launchAppHit(bestApp)
        }
        return null
    }

    private fun launchAppHit(app: IndexedApp): MappedHit {
        val frame = CondylostylusOpCodes.Frame(
            CondylostylusOpCodes.OP_INTENT_LAUNCH,
            0,
            payload = app.pkg,
        )
        return MappedHit("phone-app:${app.pkg}", "Opening ${app.label}.", listOf(frame))
    }

    private fun startIntent(ctx: Context, i: Intent): Boolean = runCatching {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    private fun inferToggleWord(q: String): String = when {
        q.contains("off") || q.contains("disable") || q.contains("stop") || q.contains("close") -> "off"
        q.contains("on") || q.contains("enable") || q.contains("start") || q.contains("active") -> "on"
        else -> "toggle"
    }

    private fun normalize(s: String): String =
        s.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9.\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun consonantSkeleton(s: String): String =
        s.lowercase(Locale.US)
            .replace("ph", "f")
            .replace("ck", "k")
            .replace("c", "k")
            .replace("z", "s")
            .replace("v", "w")
            .replace(Regex("""[aeiouh\s]"""), "")
            .replace(Regex("""(.)\1+"""), "$1")

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceAtLeast(0.0)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }
}