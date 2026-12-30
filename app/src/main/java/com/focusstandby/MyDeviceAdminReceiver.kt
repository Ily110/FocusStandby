package com.focusstandby

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.example.R

class MyDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        FocusConfig.setUninstallProtectionEnabled(context, true)
        Toast.makeText(context, R.string.admin_enabled_toast, Toast.LENGTH_SHORT).show()
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        FocusConfig.setUninstallProtectionEnabled(context, false)
        Toast.makeText(context, R.string.admin_disabled_toast, Toast.LENGTH_SHORT).show()
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return if (FocusConfig.isUninstallProtectionEnabled(context)) {
            context.getString(R.string.uninstall_guard_toast)
        } else {
            context.getString(R.string.admin_disabled_toast)
        }
    }
}
