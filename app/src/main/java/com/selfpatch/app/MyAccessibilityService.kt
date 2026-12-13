package com.selfpatch.app

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.selfpatch.app.fastvoice.CommandRegistry
import com.selfpatch.app.fastvoice.FastAccessibilityActuator
import com.selfpatch.app.fastvoice.FastVoiceService
import com.selfpatch.app.fastvoice.TeachOverlayController

class MyAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "SelfPatch"
        @Volatile var instance: MyAccessibilityService? = null
        @Volatile var isRunning: Boolean = false
        @Volatile var lastPackage: String = "(none)"
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        val warmCtx = applicationContext
        Thread({ CommandRegistry.init(warmCtx) }, "SelfPatchWarm").start()
        TeachOverlayController.attach(this)
        Log.i(TAG, "AccessibilityService connected -> starting unified voice + always-visible overlay")
        FastVoiceService.startSafely(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg
        // Suppress background DOM Binder scrapes during live batch replay to prevent IPC contention
        if (!FastAccessibilityActuator.isBatchRunning) {
            FastAccessibilityActuator.warmHotDomAsync(force = false)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        TeachOverlayController.onAccessibilityDisconnected()
        if (instance === this) instance = null
        isRunning = false
    }
}