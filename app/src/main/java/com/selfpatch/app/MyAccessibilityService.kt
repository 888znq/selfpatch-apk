package com.selfpatch.app

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: MyAccessibilityService? = null
        @Volatile var isRunning: Boolean = false
        @Volatile var lastPackage: String = "(none)"
        @Volatile var lastEventText: String = "(waiting for events)"
        @Volatile var eventCount: Long = 0L
        var onEventCallback: (() -> Unit)? = null

        private val recentEvents = ArrayDeque<JSONObject>()

        fun getRecentEventsJson(): String = synchronized(recentEvents) {
            val arr = JSONArray()
            recentEvents.forEach { arr.put(it) }
            arr.toString()
        }

        fun triggerGlobalAction(action: Int): Boolean {
            return instance?.performGlobalAction(action) ?: false
        }

        private fun pushEvent(pkg: String, text: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val obj = JSONObject().apply {
                put("ts", ts)
                put("pkg", pkg)
                put("text", text)
            }
            synchronized(recentEvents) {
                recentEvents.addLast(obj)
                while (recentEvents.size > 30) recentEvents.removeFirst()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        com.selfpatch.app.cerberus.PrivacySafeZone.init(this)
        com.selfpatch.app.cerberus.PermissionWatchdog.audit(this, notifyOnRevoke = false)
        com.selfpatch.app.vani.OverlayManager.get(this).attach(this)
        lastEventText = "Accessibility service connected"
        pushEvent("system", lastEventText)
        onEventCallback?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        eventCount++
        val pkg = event.packageName?.toString()?.ifBlank { "(unknown)" } ?: "(unknown)"
        lastPackage = pkg
        if (com.selfpatch.app.cerberus.PrivacySafeZone.isBlockedPackage(pkg)) {
            lastEventText = "[CERBERUS SAFE-ZONE REDACTED]"
            pushEvent(pkg, lastEventText)
            com.selfpatch.app.eaglehawk.EaglehawkCore.ingestUiEvent(pkg, lastEventText)
            onEventCallback?.invoke()
            return
        }
        val txt = event.text?.joinToString(" ")?.trim()?.let {
            com.selfpatch.app.cerberus.PrivacySafeZone.redactSensitiveText(it)
        }
        lastEventText = if (!txt.isNullOrBlank()) {
            txt.take(120)
        } else {
            AccessibilityEvent.eventTypeToString(event.eventType)
        }
        pushEvent(pkg, lastEventText)
        com.selfpatch.app.eaglehawk.EaglehawkCore.ingestUiEvent(pkg, lastEventText)
        onEventCallback?.invoke()
    }

    /** Screen-aware driver (Vani port): indexed screen reads, gestures, global actions, screenshots. */
    fun driver(): com.selfpatch.app.vani.ScreenDriver = com.selfpatch.app.vani.A11yDriver(this)

    override fun onInterrupt() {
        lastEventText = "Service interrupted"
        pushEvent("system", lastEventText)
        onEventCallback?.invoke()
    }

    override fun onDestroy() {
        super.onDestroy()
        com.selfpatch.app.vani.OverlayManager.get(this).detach()
        instance = null
        isRunning = false
        onEventCallback?.invoke()
    }
}
