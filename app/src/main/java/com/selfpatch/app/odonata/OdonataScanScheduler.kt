package com.selfpatch.app.odonata

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Task 2 (ODONATA / t2-7): Battery-aware, single-flight background scan scheduler
 * and telemetry facade for NativeBridge / Cerberus / Eaglehawk.
 */
object OdonataScanScheduler {

    private val running = AtomicBoolean(false)
    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OdonataScheduler")
    }

    @Volatile private var lastScanJson: String = ""
    @Volatile private var lastManifestJson: String = ""
    @Volatile private var lastSyncJson: String = ""
    @Volatile private var lastSkipReason: String = ""

    fun isBatterySafeForFullScan(ctx: Context): Boolean {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
        val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        if (charging || lvl < 0) return true
        val pct = (lvl * 100) / scale
        return pct >= 20
    }

    fun runScanSync(ctx: Context, mode: String = "quick", syncRemote: Boolean = true): String {
        val cleanMode = if (mode.equals("full", ignoreCase = true)) "full" else "quick"
        if (cleanMode == "full" && !isBatterySafeForFullScan(ctx)) {
            lastSkipReason = "Battery below 20% and not charging; deferred full disk scan"
            return statusJson(ctx)
        }
        if (!running.compareAndSet(false, true)) {
            return statusJson(ctx)
        }
        return try {
            lastSkipReason = ""
            val summary = OdonataStorageScanner.scan(ctx, cleanMode)
            lastScanJson = summary.toJson().toString()
            val manifest = OdonataSecurityManifest.buildAndPersist(ctx, summary)
            lastManifestJson = manifest.summaryJson.toString()
            if (syncRemote) {
                lastSyncJson = OdonataSecurityManifest.syncCrossDevice(ctx, manifest).toString()
            }
            statusJson(ctx)
        } finally {
            running.set(false)
        }
    }

    fun triggerAsync(ctx: Context, mode: String = "quick", syncRemote: Boolean = true) {
        val appCtx = ctx.applicationContext
        exec.execute {
            runCatching { runScanSync(appCtx, mode, syncRemote) }
        }
    }

    fun statusJson(ctx: Context): String {
        val index = OdonataInodeIndex(ctx)
        return JSONObject().apply {
            put("running", running.get())
            put("hasAllFilesAccess", OdonataStorageScanner.hasAllFilesAccess())
            put("batterySafeForFullScan", isBatterySafeForFullScan(ctx))
            put("indexedFileCount", index.totalCount())
            put("lastSkipReason", lastSkipReason)
            if (lastScanJson.isNotEmpty()) put("lastScan", JSONObject(lastScanJson))
            if (lastManifestJson.isNotEmpty()) put("lastManifest", JSONObject(lastManifestJson))
            if (lastSyncJson.isNotEmpty()) put("lastSync", JSONObject(lastSyncJson))
        }.toString()
    }
}
