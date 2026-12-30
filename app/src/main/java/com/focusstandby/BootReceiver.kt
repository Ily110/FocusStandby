package com.focusstandby

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Persists and verifies 24/7 protection toggles after device restarts or app updates.
 * Android automatically rebinds enabled AccessibilityService and NotificationListenerService;
 * this receiver marks the post-boot state and sweeps any disallowed notifications immediately
 * if App Lock is already enabled.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            FocusConfig.recordBootVerification(context)

            if (FocusConfig.isAppLockEnabled(context)) {
                FocusNotificationListener.sweepDisallowedNotifications()
            }

            // Keep timer flag clean after reboot while preserving App Lock,
            // Adult Website Block (24/7), and Disable App Uninstall toggles.
            FocusConfig.setSessionActive(context, false)
            FocusConfig.setSessionRunning(context, false)
            FocusConfig.setBreakActive(context, false)
            FocusConfig.setFocusBlockingActive(context, false)
        }
    }
}
