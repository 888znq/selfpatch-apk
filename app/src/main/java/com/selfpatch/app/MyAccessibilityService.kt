package com.selfpatch.app

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.selfpatch.app.automation.AutomationSessionManager
import com.selfpatch.app.automation.UiStateIndexer
import com.selfpatch.app.context.DeviceTelemetryStore
import com.selfpatch.app.context.LiveDomIndex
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
        DeviceTelemetryStore.init(warmCtx)
        AutomationSessionManager.initApp(warmCtx)
        com.selfpatch.app.automation.HeadlessAutomationReceiver.register(warmCtx)
        LiveDomIndex.onServiceConnected(this)
        Thread({ CommandRegistry.init(warmCtx) }, "SelfPatchWarm").start()
        Log.i(TAG, "AccessibilityService connected -> always-hot DOM + visual cache active")
        com.selfpatch.app.fastvoice.CloudApkAutoUpdater.start(applicationContext)
        FastVoiceService.startSafely(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg

        DeviceTelemetryStore.onAccessibilityEvent(event)
        if (!FastAccessibilityActuator.isBatchRunning) {
            LiveDomIndex.onAccessibilityEvent(this, event)
            if (AutomationSessionManager.isArmed()) {
                UiStateIndexer.onAccessibilityEvent(this, event)
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        com.selfpatch.app.automation.HeadlessAutomationReceiver.unregister(applicationContext)
        AutomationSessionManager.disarm(applicationContext, "service_destroyed", flushToFirebase = false)
        LiveDomIndex.onServiceDisconnected()
        TeachOverlayController.onAccessibilityDisconnected()
        if (instance === this) instance = null
        isRunning = false
    }
}