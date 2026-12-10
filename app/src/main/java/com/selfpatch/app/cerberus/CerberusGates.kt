package com.selfpatch.app.cerberus

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.vani.NotificationCleaner
import com.selfpatch.app.vani.Tier0Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Task 1 (CERBERUS / t1-registry, t1-restricted): data-driven gate registry and ledger.
 */
object CerberusGates {
    const val PKG = "com.selfpatch.app"
    const val ADB_SECURE_HINT = "On PC run: adb shell pm grant com.selfpatch.app android.permission.WRITE_SECURE_SETTINGS"
    private const val OP_RESTRICTED = "android:access_restricted_settings"
    private const val SECURE_LISTENERS = "enabled_notification_listeners"

    enum class State { GRANTED, DENIED, BLOCKED, NEEDS_ADB, NOT_APPLICABLE, UNKNOWN }
    enum class Level { MANDATORY, RECOMMENDED }

    class Gate(
        val id: String,
        val title: String,
        val level: Level,
        val minSdk: Int,
        val verify: (Context) -> Boolean?,
        val adbCommand: String? = null,
        val guardedByRestricted: Boolean = false,
        val adbOnly: Boolean = false,
    )

    data class Entry(val gate: Gate, val state: State)

    val gates: List<Gate> = listOf(
        Gate("restricted", "Restricted Settings Unlock", Level.MANDATORY, 33, { c -> restrictedSettingsAllowed(c) },
            adbCommand = "appops set $PKG ACCESS_RESTRICTED_SETTINGS allow"),
        Gate("accessibility", "Accessibility Service", Level.MANDATORY, 26, { c -> PermissionWatchdog.isAccessibilityEnabled(c) },
            guardedByRestricted = true),
        Gate("mic", "Microphone", Level.MANDATORY, 26, { c -> PermissionWatchdog.isMicGranted(c) },
            adbCommand = "pm grant $PKG android.permission.RECORD_AUDIO"),
        Gate("overlay", "System Overlay", Level.MANDATORY, 26, { c -> OverlayGuard.canDrawOverlays(c) },
            adbCommand = "appops set $PKG SYSTEM_ALERT_WINDOW allow"),
        Gate("battery", "Battery Unrestricted", Level.MANDATORY, 26, { c -> OverlayGuard.isBatteryExempt(c) },
            adbCommand = "dumpsys deviceidle whitelist +$PKG"),
        Gate("post_notif", "Post Notifications", Level.RECOMMENDED, 33, { c -> PermissionWatchdog.isPostNotifyGranted(c) },
            adbCommand = "pm grant $PKG android.permission.POST_NOTIFICATIONS"),
        Gate("notif_listener", "Notification Listener", Level.RECOMMENDED, 26, { c -> PermissionWatchdog.isNotificationListenerEnabled(c) },
            guardedByRestricted = true),
        Gate("usage", "Usage Stats Access", Level.RECOMMENDED, 26, { c -> PermissionWatchdog.isUsageAccessGranted(c) },
            adbCommand = "appops set $PKG GET_USAGE_STATS allow"),
        Gate("all_files", "All Files Access (Odonata)", Level.RECOMMENDED, 30, { _ -> com.selfpatch.app.odonata.OdonataStorageScanner.hasAllFilesAccess() },
            adbCommand = "appops set $PKG MANAGE_EXTERNAL_STORAGE allow"),
        Gate("install_apk", "Install Self-Patch APK", Level.RECOMMENDED, 26, { c -> c.packageManager.canRequestPackageInstalls() },
            adbCommand = "appops set $PKG REQUEST_INSTALL_PACKAGES allow"),
        Gate("write_settings", "Modify System Settings", Level.RECOMMENDED, 26, { c -> Settings.System.canWrite(c) },
            adbCommand = "appops set $PKG WRITE_SETTINGS allow"),
        Gate("secure_settings", "Secure Settings Write", Level.RECOMMENDED, 26, { c -> Tier0Shell.hasSecureSettings(c) },
            adbCommand = "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS", adbOnly = true),
        Gate("shizuku", "Shizuku Access", Level.RECOMMENDED, 26, { _ -> Tier0Shell.isGranted() }),
    )

    fun restrictedSettingsAllowed(ctx: Context): Boolean? {
        if (Build.VERSION.SDK_INT < 33) return true
        return runCatching {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = ops.unsafeCheckOpNoThrow(OP_RESTRICTED, Process.myUid(), ctx.packageName)
            mode != AppOpsManager.MODE_ERRORED && mode != AppOpsManager.MODE_IGNORED
        }.getOrNull()
    }

    private fun stateOf(ctx: Context, g: Gate, restrictedBlocked: Boolean): State {
        if (Build.VERSION.SDK_INT < g.minSdk) return State.NOT_APPLICABLE
        val ok = runCatching { g.verify(ctx) }.getOrNull() ?: return State.UNKNOWN
        if (ok) return State.GRANTED
        if (g.guardedByRestricted && restrictedBlocked) return State.BLOCKED
        if (g.adbOnly) return State.NEEDS_ADB
        return State.DENIED
    }

    fun ledger(ctx: Context): List<Entry> {
        val restrictedBlocked = restrictedSettingsAllowed(ctx) == false
        return gates.map { g -> Entry(g, stateOf(ctx, g, restrictedBlocked)) }
    }

    fun score(ctx: Context): Pair<Int, Int> {
        val live = ledger(ctx).filter { it.state != State.NOT_APPLICABLE && it.state != State.UNKNOWN }
        return live.count { it.state == State.GRANTED } to live.size
    }

    fun ledgerJson(ctx: Context): JSONObject {
        val entries = ledger(ctx)
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("id", e.gate.id)
                    put("title", e.gate.title)
                    put("level", e.gate.level.name)
                    put("state", e.state.name)
                    put("adb", e.gate.adbCommand ?: JSONObject.NULL)
                },
            )
        }
        val sc = score(ctx)
        val mandatoryOk = entries
            .filter { it.gate.level == Level.MANDATORY && it.state != State.NOT_APPLICABLE }
            .all { it.state == State.GRANTED || it.state == State.UNKNOWN }
        return JSONObject().apply {
            put("granted", sc.first)
            put("total", sc.second)
            put("mandatoryOk", mandatoryOk)
            put("gates", arr)
        }
    }

    fun selfGrantSecureBlocking(ctx: Context): Boolean =
        runBlocking(Dispatchers.IO) { Tier0Shell.selfGrantSecureSettings(ctx) }

    private fun addToSecureList(ctx: Context, key: String, component: String): Boolean {
        val cr = ctx.contentResolver
        val parts = Settings.Secure.getString(cr, key).orEmpty().split(':').filter { it.isNotBlank() }
        val short = component.replaceFirst(ctx.packageName + "/" + ctx.packageName, ctx.packageName + "/")
        if (parts.any { it.equals(component, true) || it.equals(short, true) }) return true
        return Settings.Secure.putString(cr, key, (parts + component).joinToString(":"))
    }

    fun autoEnable(ctx: Context): String {
        if (!Tier0Shell.hasSecureSettings(ctx)) {
            if (!selfGrantSecureBlocking(ctx)) return ADB_SECURE_HINT
        }
        val a11y = ComponentName(ctx, MyAccessibilityService::class.java).flattenToString()
        val listener = ComponentName(ctx, NotificationCleaner::class.java).flattenToString()
        val okA11y = runCatching {
            val okList = addToSecureList(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, a11y)
            val okFlag = Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            okList && okFlag
        }.getOrDefault(false)
        val okListener = runCatching { addToSecureList(ctx, SECURE_LISTENERS, listener) }.getOrDefault(false)
        return "AUTO: accessibility=${if (okA11y) "ON" else "FAIL"} listener=${if (okListener) "ON" else "FAIL"}"
    }
}