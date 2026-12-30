package com.focusstandby

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.TextUtils
import android.view.inputmethod.InputMethodManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.Locale

enum class TimerMode(val prefValue: String) {
    POMODORO("pomodoro"),
    CUSTOM("custom"),
    STOPWATCH("stopwatch");

    companion object {
        fun fromPref(value: String?): TimerMode =
            entries.firstOrNull { it.prefValue == value } ?: POMODORO

        fun next(current: TimerMode): TimerMode = when (current) {
            POMODORO -> CUSTOM
            CUSTOM -> STOPWATCH
            STOPWATCH -> POMODORO
        }
    }
}

enum class PomodoroPhase(val prefValue: String) {
    FOCUS("focus"),
    BREAK("break");

    companion object {
        fun fromPref(value: String?): PomodoroPhase =
            entries.firstOrNull { it.prefValue == value } ?: FOCUS
    }
}

object FocusConfig {

    private const val PREFS_NAME = "focus_standby_prefs"

    const val KEY_DOCK_0 = "dock_0"
    const val KEY_DOCK_1 = "dock_1"
    const val KEY_DOCK_2 = "dock_2"
    private val DOCK_KEYS = arrayOf(KEY_DOCK_0, KEY_DOCK_1, KEY_DOCK_2)

    private const val KEY_FOCUS_BLOCKING_ACTIVE = "focus_blocking_active"
    private const val KEY_SESSION_ACTIVE = "session_active"
    private const val KEY_SESSION_RUNNING = "session_running"
    private const val KEY_IS_BREAK_ACTIVE = "is_break_active"
    private const val KEY_SESSION_DURATION_MS = "session_duration_ms"

    // Emergency Exit persistence keys
    private const val KEY_EMERGENCY_PASS_ACTIVE = "emergency_pass_active"
    private const val KEY_EMERGENCY_PASS_END_TIME = "emergency_pass_end_time"
    private const val KEY_EMERGENCY_PASS_USED = "emergency_pass_used_this_session"
    private const val KEY_EMERGENCY_ABORT_END_TIME = "emergency_abort_end_time"

    private const val KEY_APP_LOCK_ENABLED = "app_lock_enabled"
    private const val KEY_ADULT_BLOCK_ENABLED = "adult_block_enabled"
    private const val KEY_UNINSTALL_PROTECT_ENABLED = "uninstall_protect_enabled"
    private const val KEY_BOOT_VERIFIED_AT = "boot_verified_at"

    private const val KEY_POMODORO_FOCUS_MIN = "pomodoro_focus_min"
    private const val KEY_POMODORO_BREAK_MIN = "pomodoro_break_min"
    private const val KEY_CUSTOM_DURATION_MS = "custom_duration_ms"
    private const val KEY_LAST_MODE = "last_mode"

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    const val DEFAULT_POMODORO_FOCUS_MIN = 25
    const val DEFAULT_POMODORO_BREAK_MIN = 5
    const val DEFAULT_SESSION_DURATION_MS = 2L * 3600L * 1000L
    const val DEFAULT_CUSTOM_DURATION_MS = 45L * 60L * 1000L
    const val EMERGENCY_PASS_DURATION_MS = 5L * 60L * 1000L
    const val ABORT_COOLDOWN_DURATION_MS = 15L * 60L * 1000L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // --- 3-App Study Dock (dock_0, dock_1, dock_2) ---

    fun getDockSlot(context: Context, slotIndex: Int): String? {
        if (slotIndex !in 0..2) return null
        return prefs(context).getString(DOCK_KEYS[slotIndex], null)?.takeIf { it.isNotBlank() }
    }

    fun setDockSlot(context: Context, slotIndex: Int, packageName: String) {
        if (slotIndex !in 0..2) return
        prefs(context).edit().putString(DOCK_KEYS[slotIndex], packageName).apply()
    }

    fun clearDockSlot(context: Context, slotIndex: Int) {
        if (slotIndex !in 0..2) return
        prefs(context).edit().remove(DOCK_KEYS[slotIndex]).apply()
    }

    fun getDockPackages(context: Context): Set<String> {
        val sp = prefs(context)
        val result = mutableSetOf<String>()
        for (key in DOCK_KEYS) {
            sp.getString(key, null)?.takeIf { it.isNotBlank() }?.let { result.add(it) }
        }
        return result
    }

    // --- Session & Break Flags ---

    fun isSessionActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SESSION_ACTIVE, false)

    fun setSessionActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_SESSION_ACTIVE, active).apply()
    }

    fun isBreakActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IS_BREAK_ACTIVE, false)

    fun setBreakActive(context: Context, isBreak: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_BREAK_ACTIVE, isBreak).apply()
    }

    fun isFocusBlockingActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FOCUS_BLOCKING_ACTIVE, false)

    fun setFocusBlockingActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_FOCUS_BLOCKING_ACTIVE, active).apply()
    }

    fun isSessionRunning(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SESSION_RUNNING, false)

    fun setSessionRunning(context: Context, running: Boolean) {
        prefs(context).edit().putBoolean(KEY_SESSION_RUNNING, running).apply()
    }

    // --- Emergency Pass & Persistent Abort Cooldown ---

    fun isEmergencyPassActive(context: Context): Boolean {
        val sp = prefs(context)
        val active = sp.getBoolean(KEY_EMERGENCY_PASS_ACTIVE, false)
        if (!active) return false
        val endTime = sp.getLong(KEY_EMERGENCY_PASS_END_TIME, 0L)
        if (endTime <= 0L || System.currentTimeMillis() >= endTime) {
            sp.edit()
                .putBoolean(KEY_EMERGENCY_PASS_ACTIVE, false)
                .putLong(KEY_EMERGENCY_PASS_END_TIME, 0L)
                .apply()
            return false
        }
        return true
    }

    fun setEmergencyPassActive(context: Context, active: Boolean, endTimeWallMs: Long = 0L) {
        prefs(context).edit()
            .putBoolean(KEY_EMERGENCY_PASS_ACTIVE, active)
            .putLong(KEY_EMERGENCY_PASS_END_TIME, if (active) endTimeWallMs else 0L)
            .apply()
    }

    fun getEmergencyPassEndTime(context: Context): Long =
        prefs(context).getLong(KEY_EMERGENCY_PASS_END_TIME, 0L)

    fun isEmergencyPassUsedThisSession(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EMERGENCY_PASS_USED, false)

    fun setEmergencyPassUsedThisSession(context: Context, used: Boolean) {
        prefs(context).edit().putBoolean(KEY_EMERGENCY_PASS_USED, used).apply()
    }

    /** Wall-clock timestamp (ms) when the 15-minute full-abort cooldown finishes; survives reboots. */
    fun getEmergencyAbortEndTime(context: Context): Long =
        prefs(context).getLong(KEY_EMERGENCY_ABORT_END_TIME, 0L)

    fun setEmergencyAbortEndTime(context: Context, endTimeWallMs: Long) {
        prefs(context).edit().putLong(KEY_EMERGENCY_ABORT_END_TIME, endTimeWallMs).apply()
    }

    fun clearEmergencyState(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_EMERGENCY_PASS_ACTIVE, false)
            .putLong(KEY_EMERGENCY_PASS_END_TIME, 0L)
            .putBoolean(KEY_EMERGENCY_PASS_USED, false)
            .putLong(KEY_EMERGENCY_ABORT_END_TIME, 0L)
            .apply()
    }

    // --- 3 Protection Toggles ---

    fun isAppLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_APP_LOCK_ENABLED, false)

    fun setAppLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_APP_LOCK_ENABLED, enabled).apply()
    }

    fun isAdultBlockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ADULT_BLOCK_ENABLED, false)

    fun setAdultBlockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ADULT_BLOCK_ENABLED, enabled).apply()
    }

    fun isUninstallProtectionEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_UNINSTALL_PROTECT_ENABLED, false)

    fun setUninstallProtectionEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_UNINSTALL_PROTECT_ENABLED, enabled).apply()
    }

    fun recordBootVerification(context: Context) {
        prefs(context).edit().putLong(KEY_BOOT_VERIFIED_AT, System.currentTimeMillis()).apply()
    }

    /**
     * App & notification blocking active state.
     * Temporarily lifted while the 5-minute Emergency Pass is active (isEmergencyPassActive == true),
     * while Adult Website Block and Uninstall Protection remain strictly enforced in AccessibilityService.
     */
    fun isEffectiveBlockingActive(context: Context): Boolean {
        if (isEmergencyPassActive(context)) return false
        return isAppLockEnabled(context) || isSessionActive(context) || isFocusBlockingActive(context)
    }

    /**
     * True when YouTube Shorts MUST be blocked right now.
     * Pauses during 5-minute Pomodoro BREAK (isBreakActive == true) or 5-minute Emergency Pass.
     */
    fun isYouTubeShortsBlockingActive(context: Context): Boolean =
        isEffectiveBlockingActive(context) && !isBreakActive(context)

    fun isDockLocked(context: Context): Boolean =
        isSessionActive(context) || isSessionRunning(context) || isAppLockEnabled(context)

    // --- Durations & Mode ---

    fun getSessionDurationMillis(context: Context): Long =
        prefs(context).getLong(KEY_SESSION_DURATION_MS, DEFAULT_SESSION_DURATION_MS)
            .coerceIn(60_000L, 23L * 3600L * 1000L + 59L * 60L * 1000L)

    fun setSessionDurationMillis(context: Context, millis: Long) {
        val clamped = millis.coerceIn(60_000L, 23L * 3600L * 1000L + 59L * 60L * 1000L)
        prefs(context).edit().putLong(KEY_SESSION_DURATION_MS, clamped).apply()
    }

    fun getPomodoroFocusMinutes(context: Context): Int =
        prefs(context).getInt(KEY_POMODORO_FOCUS_MIN, DEFAULT_POMODORO_FOCUS_MIN).coerceIn(1, 180)

    fun setPomodoroFocusMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_POMODORO_FOCUS_MIN, minutes.coerceIn(1, 180)).apply()
    }

    fun getPomodoroBreakMinutes(context: Context): Int =
        prefs(context).getInt(KEY_POMODORO_BREAK_MIN, DEFAULT_POMODORO_BREAK_MIN).coerceIn(1, 60)

    fun setPomodoroBreakMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_POMODORO_BREAK_MIN, minutes.coerceIn(1, 60)).apply()
    }

    fun getCustomDurationMillis(context: Context): Long =
        prefs(context).getLong(KEY_CUSTOM_DURATION_MS, DEFAULT_CUSTOM_DURATION_MS)
            .coerceIn(10_000L, 23L * 3600L * 1000L + 59L * 60L * 1000L + 59L * 1000L)

    fun setCustomDurationMillis(context: Context, millis: Long) {
        val clamped = millis.coerceIn(10_000L, 23L * 3600L * 1000L + 59L * 60L * 1000L + 59L * 1000L)
        prefs(context).edit().putLong(KEY_CUSTOM_DURATION_MS, clamped).apply()
    }

    fun getLastMode(context: Context): TimerMode =
        TimerMode.fromPref(prefs(context).getString(KEY_LAST_MODE, TimerMode.POMODORO.prefValue))

    fun setLastMode(context: Context, mode: TimerMode) {
        prefs(context).edit().putString(KEY_LAST_MODE, mode.prefValue).apply()
    }

    // --- Allowed Packages ---

    fun getAllowedNotificationPackages(context: Context): Set<String> {
        val allowed = mutableSetOf<String>()
        allowed.add(context.packageName)
        allowed.addAll(getDockPackages(context))
        return allowed
    }

    fun getAllowedAppPackages(context: Context): Set<String> {
        val allowed = mutableSetOf<String>()
        val pm = context.packageManager

        allowed.add(context.packageName)
        allowed.addAll(getDockPackages(context))
        allowed.add(YOUTUBE_PACKAGE)

        allowed.add("android")
        allowed.add("com.android.systemui")
        allowed.add("com.android.server.telecom")
        allowed.add("com.google.android.dialer")
        allowed.add("com.android.dialer")
        allowed.add("com.android.incallui")
        allowed.add("com.samsung.android.dialer")
        allowed.add("com.samsung.android.incallui")

        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY).forEach {
            it.activityInfo?.packageName?.let(allowed::add)
        }
        pm.queryIntentActivities(homeIntent, 0).forEach {
            it.activityInfo?.packageName?.let(allowed::add)
        }

        try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            telecom?.defaultDialerPackage?.takeIf { it.isNotBlank() }?.let(allowed::add)
        } catch (_: SecurityException) {
            // Restricted on some builds
        }

        val dialIntent = Intent(Intent.ACTION_DIAL)
        pm.queryIntentActivities(dialIntent, PackageManager.MATCH_DEFAULT_ONLY).forEach {
            it.activityInfo?.packageName?.let(allowed::add)
        }

        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.forEach { ime ->
                ime.packageName?.takeIf { it.isNotBlank() }?.let(allowed::add)
            }
        } catch (_: Exception) {
            // Safe ignore
        }

        return allowed
    }

    // --- Formatting ---

    fun formatDuration(millis: Long): String {
        val safeMillis = millis.coerceAtLeast(0L)
        val totalSeconds = safeMillis / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSessionHrMin(millis: Long): String {
        val totalMinutes = (millis.coerceAtLeast(0L) / 60_000L).toInt()
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return String.format(Locale.US, "%02d hr %02d min", hours, minutes)
    }

    // --- Permission Checks ---

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expectedComponent = ComponentName(context, FocusAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val enabledComponent = ComponentName.unflattenFromString(splitter.next())
            if (enabledComponent != null && enabledComponent == expectedComponent) {
                return true
            }
        }
        return false
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        if (NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)) {
            return true
        }
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(context, FocusNotificationListener::class.java).flattenToString()
        val expectedShort = ComponentName(context, FocusNotificationListener::class.java).flattenToShortString()
        return flat.split(":").any { it == expected || it == expectedShort }
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false
        return dpm.isAdminActive(ComponentName(context, MyDeviceAdminReceiver::class.java))
    }

    fun hasPostNotificationsPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}
