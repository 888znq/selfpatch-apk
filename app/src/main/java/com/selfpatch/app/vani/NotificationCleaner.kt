package com.selfpatch.app.vani

import android.service.notification.NotificationListenerService

class NotificationCleaner : NotificationListenerService() {
    companion object {
        @Volatile var instance: NotificationCleaner? = null
    }

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }
}
