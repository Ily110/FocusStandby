package com.focusstandby

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.lang.ref.WeakReference

class FocusNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = WeakReference(this)
        if (FocusConfig.isEffectiveBlockingActive(this)) {
            sweepInternal()
        }
    }

    override fun onListenerDisconnected() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Automatically lifts while isEmergencyPassActive == true (checked inside isEffectiveBlockingActive)
        if (!FocusConfig.isEffectiveBlockingActive(this)) return

        val allowed = FocusConfig.getAllowedNotificationPackages(this)
        if (sbn.packageName !in allowed) {
            cancelSafely(sbn.key)
        }
    }

    private fun sweepInternal() {
        if (!FocusConfig.isEffectiveBlockingActive(this)) return
        val allowed = FocusConfig.getAllowedNotificationPackages(this)
        val active = try {
            activeNotifications
        } catch (_: SecurityException) {
            null
        } ?: return

        for (sbn in active) {
            if (sbn.packageName !in allowed) {
                cancelSafely(sbn.key)
            }
        }
    }

    private fun cancelSafely(key: String) {
        try {
            cancelNotification(key)
        } catch (_: SecurityException) {
            // Permission revoked mid-flight
        } catch (_: Exception) {
            // Notification already dismissed
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<FocusNotificationListener>? = null

        fun sweepDisallowedNotifications() {
            instanceRef?.get()?.sweepInternal()
        }
    }
}
