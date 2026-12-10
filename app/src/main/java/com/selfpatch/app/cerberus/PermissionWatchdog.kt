package com.selfpatch.app.cerberus

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.selfpatch.app.MyAccessibilityService
import com.selfpatch.app.vani.NotificationCleaner
import com.selfpatch.app.vani.Tier0Shell
import org.json.JSONArray
import org.json.JSONObject

/**
 * Task 1 (CERBERUS / t1-8): Permission Health & OEM Auto-Recovery Watchdog.
 * Detects OEM revocation of Accessibility, NotificationListener, or Battery exemption
 * and issues an instant 1-tap recovery alert.
 */
object PermissionWatchdog {
    private const val PREFS = "cerberus_watchdog_state"
    private const val CHANNEL_ID = "cerberus_watchdog_alerts"
    private const val NOTIF_BASE = 8400
    private const val POLL_INTERVAL_MS = 60_000L

    data class PermState(
        val id: String,
        val label: String,
        val critical: Boolean,
        val granted: Boolean,
        val revoked: Boolean,
    )

    data class AuditReport(
        val items: List<PermState>,
        val grantedCount: Int,
        val totalCount: Int,
        val criticalOk: Boolean,
        val revokedIds: List<String>,
    )

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var monitorCtx: Context? = null
    @Volatile var lastReport: AuditReport? = null
        private set

    private val pollRunnable = object : Runnable {
        override fun run() {
            val ctx = monitorCtx ?: return
            audit(ctx, notifyOnRevoke = true)
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun startMonitoring(ctx: Context) {
        monitorCtx = ctx.applicationContext
        audit(ctx.applicationContext, notifyOnRevoke = false)
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    fun stopMonitoring() {
        handler.removeCallbacks(pollRunnable)
        monitorCtx = null
    }

    fun isAccessibilityEnabled(ctx: Context): Boolean {
        if (MyAccessibilityService.isRunning) return true
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.contains("${ctx.packageName}/${MyAccessibilityService::class.java.name}") ||
            enabled.contains("${ctx.packageName}/.MyAccessibilityService")
    }

    fun isNotificationListenerEnabled(ctx: Context): Boolean {
        if (NotificationCleaner.instance != null) return true
        val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(ctx.packageName)
    }

    @Suppress("DEPRECATION")
    fun isUsageAccessGranted(ctx: Context): Boolean = runCatching {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun isBatteryExempt(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)

    fun isPostNotifyGranted(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

    fun isMicGranted(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun intentFor(ctx: Context, id: String): Intent? {
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        return when (id) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
            "usage" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "notif_listener" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "all_files" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            }
            "install_apk" -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "post_notif" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            "mic" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            "restricted" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            else -> null
        }
    }

    fun audit(ctx: Context, notifyOnRevoke: Boolean = true): AuditReport {
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = listOf(
            Triple("accessibility", "Accessibility Service", true) to isAccessibilityEnabled(ctx),
            Triple("mic", "Microphone (Voice)", true) to isMicGranted(ctx),
            Triple("overlay", "System Overlay", true) to OverlayGuard.canDrawOverlays(ctx),
            Triple("battery", "Battery Unrestrict", true) to isBatteryExempt(ctx),
            Triple("notif_listener", "Notification Listener", false) to isNotificationListenerEnabled(ctx),
            Triple("usage", "Usage Stats Access", false) to isUsageAccessGranted(ctx),
            Triple("post_notif", "Post Notifications", false) to isPostNotifyGranted(ctx),
            Triple("all_files", "All Files Access (Odonata)", false) to com.selfpatch.app.odonata.OdonataStorageScanner.hasAllFilesAccess(),
            Triple("install_apk", "Install Self-Patch APK", false) to ctx.packageManager.canRequestPackageInstalls(),
            Triple("write_settings", "Modify System Settings", false) to Settings.System.canWrite(ctx),
            Triple("priv_tier", "Shizuku / Root Gateway", false) to (PrivilegeGateway.currentTier() != PrivilegeGateway.Tier.STANDARD),
            Triple("secure_settings", "Secure Settings (ADB/Shizuku)", false) to Tier0Shell.hasSecureSettings(ctx),
            Triple("restricted", "Restricted Settings Unlock", false) to (CerberusGates.restrictedSettingsAllowed(ctx) != false),
        )

        val editor = prefs.edit()
        val items = mutableListOf<PermState>()
        val revoked = mutableListOf<String>()

        raw.forEach { (meta, granted) ->
            val (id, label, critical) = meta
            val key = "was_granted_$id"
            val wasGranted = prefs.getBoolean(key, false)
            val isRevoked = wasGranted && !granted
            if (granted) editor.putBoolean(key, true)
            if (isRevoked) {
                revoked.add(id)
                if (notifyOnRevoke && (critical || id == "notif_listener")) {
                    postRecoveryAlert(ctx, id, label)
                }
            }
            items.add(PermState(id, label, critical, granted, isRevoked))
        }
        editor.apply()

        val report = AuditReport(
            items = items,
            grantedCount = items.count { it.granted },
            totalCount = items.size,
            criticalOk = items.filter { it.critical }.all { it.granted },
            revokedIds = revoked,
        )
        lastReport = report
        return report
    }

    private fun postRecoveryAlert(ctx: Context, id: String, label: String) {
        if (!isPostNotifyGranted(ctx)) return
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Cerberus Permission Watchdog", NotificationManager.IMPORTANCE_HIGH),
                )
            }
            val targetIntent = intentFor(ctx, id)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
            val pi = PendingIntent.getActivity(
                ctx,
                id.hashCode(),
                targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("CERBERUS: $label Revoked")
                .setContentText("OEM disabled $label. Tap to restore in 1 step.")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_BASE + (id.hashCode() and 0xFF), notif)
        }
    }

    fun statusJson(ctx: Context): JSONObject {
        val r = audit(ctx, notifyOnRevoke = false)
        return JSONObject().apply {
            put("grantedCount", r.grantedCount)
            put("totalCount", r.totalCount)
            put("criticalOk", r.criticalOk)
            put("revoked", JSONArray(r.revokedIds))
            put(
                "items",
                JSONArray().apply {
                    r.items.forEach { it ->
                        put(
                            JSONObject().apply {
                                put("id", it.id)
                                put("label", it.label)
                                put("critical", it.critical)
                                put("granted", it.granted)
                                put("revoked", it.revoked)
                            },
                        )
                    }
                },
            )
            put("privilege", PrivilegeGateway.statusJson(ctx))
            put("vault", CerberusVault.get(ctx).statusJson())
            put("fgs", CerberusFgsGuard.statusJson(ctx))
            put("overlay", OverlayGuard.statusJson(ctx))
            put("safeZone", PrivacySafeZone.statusJson())
            put("device", CerberusDeviceProfile.json(ctx))
            put("gates", CerberusGates.ledgerJson(ctx))
        }
    }
}