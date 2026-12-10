package com.selfpatch.app.cerberus

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Task 1 (CERBERUS / t1-3): Android 14/15/16 Foreground Service declaration guard,
 * background-start exception shield, and 6-hour quota telemetry.
 */
object CerberusFgsGuard {
    private const val TAG = "CerberusFGS"
    private const val ANDROID15_QUOTA_MS = 6L * 60L * 60L * 1000L

    private val sessionStartMs = ConcurrentHashMap<String, Long>()
    @Volatile var lastBlockedReason: String = ""
        private set

    fun hasMicPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun safeStartForegroundService(ctx: Context, intent: Intent, label: String): Boolean {
        if (!OverlayGuard.canStartFgsFromBackground(ctx)) {
            Log.w(TAG, "FGS start ($label) proceeding without confirmed exemption; guarding exceptions")
        }
        return try {
            ContextCompat.startForegroundService(ctx, intent)
            lastBlockedReason = ""
            true
        } catch (e: SecurityException) {
            lastBlockedReason = "$label SecurityException: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        } catch (e: IllegalStateException) {
            lastBlockedReason = "$label FGS blocked by OS: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        } catch (e: Throwable) {
            lastBlockedReason = "$label start error: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        }
    }

    fun safePromoteToForeground(
        service: Service,
        notifId: Int,
        notif: Notification,
        fgsType: Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
    ): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                service.startForeground(notifId, notif, fgsType)
            } else {
                service.startForeground(notifId, notif)
            }
            sessionStartMs[service.javaClass.simpleName] = SystemClock.elapsedRealtime()
            lastBlockedReason = ""
            true
        } catch (e: SecurityException) {
            lastBlockedReason = "${service.javaClass.simpleName} promote SecurityException: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        } catch (e: IllegalStateException) {
            lastBlockedReason = "${service.javaClass.simpleName} promote blocked: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        } catch (e: Throwable) {
            lastBlockedReason = "${service.javaClass.simpleName} promote error: ${e.message}"
            Log.e(TAG, lastBlockedReason, e)
            false
        }
    }

    fun markStopped(service: Service) {
        sessionStartMs.remove(service.javaClass.simpleName)
    }

    fun remainingQuotaMs(serviceName: String): Long {
        val started = sessionStartMs[serviceName] ?: return ANDROID15_QUOTA_MS
        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
        return (ANDROID15_QUOTA_MS - elapsed).coerceAtLeast(0L)
    }

    fun statusJson(ctx: Context): JSONObject = JSONObject().apply {
        put("sdkInt", Build.VERSION.SDK_INT)
        put("micGranted", hasMicPermission(ctx))
        put("activeFgsCount", sessionStartMs.size)
        put("lastBlockedReason", lastBlockedReason)
        put("canStartFromBackground", OverlayGuard.canStartFgsFromBackground(ctx))
    }
}