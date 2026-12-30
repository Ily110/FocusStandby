package com.focusstandby

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TimerUiState(
    // Master Session Countdown
    val isSessionActive: Boolean = false,
    val sessionDurationMillis: Long = FocusConfig.DEFAULT_SESSION_DURATION_MS,
    val sessionRemainingMillis: Long = FocusConfig.DEFAULT_SESSION_DURATION_MS,

    // Repeating Pomodoro cycle (25m FOCUS <-> 5m BREAK)
    val pomodoroPhase: PomodoroPhase = PomodoroPhase.FOCUS,
    val pomodoroFocusMinutes: Int = FocusConfig.DEFAULT_POMODORO_FOCUS_MIN,
    val pomodoroBreakMinutes: Int = FocusConfig.DEFAULT_POMODORO_BREAK_MIN,
    val pomodoroRemainingMillis: Long = FocusConfig.DEFAULT_POMODORO_FOCUS_MIN * 60_000L,
    val pomodoroTotalMillis: Long = FocusConfig.DEFAULT_POMODORO_FOCUS_MIN * 60_000L,
    val isBreakActive: Boolean = false,
    val completedFocusCycles: Int = 0,

    // Independent Stopwatch Block
    val isStopwatchRunning: Boolean = false,
    val hasStopwatchStarted: Boolean = false,
    val stopwatchElapsedMillis: Long = 0L,

    // Emergency Exit state
    val isEmergencyPassActive: Boolean = false,
    val emergencyPassRemainingMillis: Long = 0L,
    val emergencyPassUsedThisSession: Boolean = false,
    val emergencyAbortEndTime: Long = 0L,
    val emergencyAbortRemainingMillis: Long = 0L,
    val isAbortUnlocked: Boolean = false,

    // Compatibility fields
    val mode: TimerMode = TimerMode.POMODORO,
    val customDurationMillis: Long = FocusConfig.DEFAULT_CUSTOM_DURATION_MS
) {
    val isRunning: Boolean
        get() = isSessionActive || isStopwatchRunning

    val isBlockingActive: Boolean
        get() = isSessionActive && !isEmergencyPassActive

    val pomodoroProgressPermille: Int
        get() = if (pomodoroTotalMillis <= 0L) 0
        else ((pomodoroRemainingMillis.toFloat() / pomodoroTotalMillis.toFloat()) * 1000f)
            .toInt()
            .coerceIn(0, 1000)
}

class TimerService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var tickAnchorRealtime = 0L
    private var lastNotificationSecond = -1L
    private var isForegroundActive = false

    // Session + Pomodoro state
    private var isSessionActive = false
    private var sessionDurationMillis = FocusConfig.DEFAULT_SESSION_DURATION_MS
    private var sessionRemainingMillis = FocusConfig.DEFAULT_SESSION_DURATION_MS

    private var pomodoroPhase = PomodoroPhase.FOCUS
    private var pomodoroFocusMin = FocusConfig.DEFAULT_POMODORO_FOCUS_MIN
    private var pomodoroBreakMin = FocusConfig.DEFAULT_POMODORO_BREAK_MIN
    private var pomodoroRemainingMillis = FocusConfig.DEFAULT_POMODORO_FOCUS_MIN * 60_000L
    private var completedFocusCycles = 0

    // Independent Stopwatch state
    private var isStopwatchRunning = false
    private var hasStopwatchStarted = false
    private var stopwatchElapsedMillis = 0L

    // Emergency Exit state
    private var isEmergencyPassActive = false
    private var emergencyPassEndTime = 0L
    private var emergencyPassUsedThisSession = false
    private var emergencyAbortEndTime = 0L

    // Preserved config
    private var mode = TimerMode.POMODORO
    private var customDurationMillis = FocusConfig.DEFAULT_CUSTOM_DURATION_MS

    private val tickRunnable = object : Runnable {
        override fun run() {
            val nowWall = System.currentTimeMillis()
            val needsLoop = isSessionActive || isStopwatchRunning || isEmergencyPassActive || emergencyAbortEndTime > nowWall
            if (!needsLoop) return

            val now = SystemClock.elapsedRealtime()
            val delta = (now - tickAnchorRealtime).coerceAtLeast(0L)
            tickAnchorRealtime = now

            if (isStopwatchRunning) {
                stopwatchElapsedMillis += delta
            }

            // Check 5-minute Emergency Pass expiration -> auto re-lock & kick from non-dock app
            if (isEmergencyPassActive && nowWall >= emergencyPassEndTime) {
                expireEmergencyPassAndRelock()
            }

            if (isSessionActive) {
                sessionRemainingMillis = (sessionRemainingMillis - delta).coerceAtLeast(0L)
                if (sessionRemainingMillis == 0L) {
                    handleMasterSessionComplete()
                    return
                }

                var remainingDelta = delta
                while (remainingDelta > 0L && isSessionActive) {
                    if (pomodoroRemainingMillis > remainingDelta) {
                        pomodoroRemainingMillis -= remainingDelta
                        remainingDelta = 0L
                    } else {
                        remainingDelta -= pomodoroRemainingMillis
                        advancePomodoroPhase()
                    }
                }
            }

            publishState()
            maybeUpdateForegroundNotification()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        loadInitialConfig()
        publishState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SESSION -> startMasterSession()
            ACTION_UPDATE_SESSION_DURATION -> {
                val ms = intent.getLongExtra(EXTRA_SESSION_DURATION_MS, sessionDurationMillis)
                updateSessionDuration(ms)
            }
            ACTION_STOPWATCH_TOGGLE -> toggleStopwatch()
            ACTION_STOPWATCH_RESET -> resetStopwatch()

            // Emergency Exit actions
            ACTION_GRANT_EMERGENCY_PASS -> grantEmergencyPass()
            ACTION_START_ABORT_COOLDOWN -> startAbortCooldown()
            ACTION_CONFIRM_ABORT_SESSION -> confirmAbortSession()

            // Legacy/settings action compatibility
            ACTION_START_OR_RESUME -> if (!isSessionActive) startMasterSession()
            ACTION_PAUSE -> {
                if (isStopwatchRunning) {
                    pauseStopwatchInternal()
                    publishState()
                    updateForegroundIfNeeded()
                }
            }
            ACTION_RESET -> {
                resetStopwatch()
                if (!isSessionActive) {
                    pomodoroPhase = PomodoroPhase.FOCUS
                    pomodoroRemainingMillis = pomodoroFocusMin * 60_000L
                    publishState()
                }
            }
            ACTION_SKIP_PHASE -> {
                if (isSessionActive) {
                    advancePomodoroPhase()
                    publishState()
                    updateForegroundNotificationNow()
                }
            }
            ACTION_SWITCH_MODE -> {
                mode = TimerMode.fromPref(intent.getStringExtra(EXTRA_MODE))
                FocusConfig.setLastMode(this, mode)
                publishState()
            }
            ACTION_UPDATE_POMODORO -> {
                pomodoroFocusMin = intent.getIntExtra(EXTRA_FOCUS_MINUTES, pomodoroFocusMin).coerceIn(1, 180)
                pomodoroBreakMin = intent.getIntExtra(EXTRA_BREAK_MINUTES, pomodoroBreakMin).coerceIn(1, 60)
                FocusConfig.setPomodoroFocusMinutes(this, pomodoroFocusMin)
                FocusConfig.setPomodoroBreakMinutes(this, pomodoroBreakMin)
                if (!isSessionActive) {
                    pomodoroPhase = PomodoroPhase.FOCUS
                    pomodoroRemainingMillis = pomodoroFocusMin * 60_000L
                }
                publishState()
            }
            ACTION_UPDATE_CUSTOM -> {
                customDurationMillis = intent.getLongExtra(EXTRA_CUSTOM_DURATION_MS, customDurationMillis)
                FocusConfig.setCustomDurationMillis(this, customDurationMillis)
                publishState()
            }
            ACTION_SYNC_INIT -> {
                if (!isSessionActive && !isStopwatchRunning && !hasStopwatchStarted) {
                    loadInitialConfig()
                } else {
                    syncPersistedEmergencyState()
                }
                publishState()
            }
            else -> {
                if (!isSessionActive && !isStopwatchRunning && !hasStopwatchStarted) {
                    loadInitialConfig()
                } else {
                    syncPersistedEmergencyState()
                }
                publishState()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        FocusConfig.setSessionActive(this, false)
        FocusConfig.setSessionRunning(this, false)
        FocusConfig.setBreakActive(this, false)
        FocusConfig.setFocusBlockingActive(this, false)
        FocusConfig.setEmergencyPassActive(this, false, 0L)
        super.onDestroy()
    }

    private fun loadInitialConfig() {
        sessionDurationMillis = FocusConfig.getSessionDurationMillis(this)
        sessionRemainingMillis = sessionDurationMillis
        pomodoroFocusMin = FocusConfig.getPomodoroFocusMinutes(this)
        pomodoroBreakMin = FocusConfig.getPomodoroBreakMinutes(this)
        customDurationMillis = FocusConfig.getCustomDurationMillis(this)
        mode = FocusConfig.getLastMode(this)
        pomodoroPhase = PomodoroPhase.FOCUS
        pomodoroRemainingMillis = pomodoroFocusMin * 60_000L
        isSessionActive = false
        syncPersistedEmergencyState()
        syncFocusFlags()
    }

    private fun syncPersistedEmergencyState() {
        emergencyPassUsedThisSession = FocusConfig.isEmergencyPassUsedThisSession(this)
        emergencyAbortEndTime = FocusConfig.getEmergencyAbortEndTime(this)
        if (FocusConfig.isEmergencyPassActive(this)) {
            isEmergencyPassActive = true
            emergencyPassEndTime = FocusConfig.getEmergencyPassEndTime(this)
        } else {
            isEmergencyPassActive = false
            emergencyPassEndTime = 0L
        }
    }

    private fun startMasterSession() {
        sessionDurationMillis = FocusConfig.getSessionDurationMillis(this)
        sessionRemainingMillis = sessionDurationMillis
        pomodoroFocusMin = FocusConfig.getPomodoroFocusMinutes(this)
        pomodoroBreakMin = FocusConfig.getPomodoroBreakMinutes(this)

        isSessionActive = true
        pomodoroPhase = PomodoroPhase.FOCUS
        pomodoroRemainingMillis = pomodoroFocusMin * 60_000L

        // Fresh Emergency Exit state for this new study session
        isEmergencyPassActive = false
        emergencyPassEndTime = 0L
        emergencyPassUsedThisSession = false
        emergencyAbortEndTime = 0L
        FocusConfig.clearEmergencyState(this)

        tickAnchorRealtime = SystemClock.elapsedRealtime()
        lastNotificationSecond = -1L
        syncFocusFlags()
        ensureForegroundStarted()
        publishState()

        FocusNotificationListener.sweepDisallowedNotifications()
        FocusAccessibilityService.enforceShortsBlockNow()

        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    // --- Emergency Exit Actions ---

    private fun grantEmergencyPass() {
        if (!isSessionActive) return
        if (emergencyPassUsedThisSession || isEmergencyPassActive) return

        val endWall = System.currentTimeMillis() + FocusConfig.EMERGENCY_PASS_DURATION_MS
        isEmergencyPassActive = true
        emergencyPassEndTime = endWall
        emergencyPassUsedThisSession = true

        FocusConfig.setEmergencyPassUsedThisSession(this, true)
        FocusConfig.setEmergencyPassActive(this, true, endWall)
        syncFocusFlags()
        publishState()
        updateForegroundIfNeeded()

        handler.post {
            Toast.makeText(applicationContext, R.string.emergency_pass_granted_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun expireEmergencyPassAndRelock() {
        isEmergencyPassActive = false
        emergencyPassEndTime = 0L
        FocusConfig.setEmergencyPassActive(this, false, 0L)
        syncFocusFlags()
        FocusNotificationListener.sweepDisallowedNotifications()
        FocusAccessibilityService.enforceAppLockNow()
        vibrateDoublePulse()
        postAlertNotification(
            title = getString(R.string.app_name),
            body = getString(R.string.emergency_pass_expired_toast)
        )
        handler.post {
            Toast.makeText(applicationContext, R.string.emergency_pass_expired_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startAbortCooldown() {
        if (!isSessionActive) return
        val existingEnd = FocusConfig.getEmergencyAbortEndTime(this)
        if (existingEnd > System.currentTimeMillis()) {
            emergencyAbortEndTime = existingEnd
            publishState()
            return
        }
        val endWall = System.currentTimeMillis() + FocusConfig.ABORT_COOLDOWN_DURATION_MS
        emergencyAbortEndTime = endWall
        FocusConfig.setEmergencyAbortEndTime(this, endWall)
        publishState()
    }

    private fun confirmAbortSession() {
        if (!isSessionActive) return
        val endWall = FocusConfig.getEmergencyAbortEndTime(this)
        if (endWall <= 0L || System.currentTimeMillis() < endWall) {
            return
        }

        vibrateDoublePulse()
        endSessionCleanly(showCompleteNotification = false)
        handler.post {
            Toast.makeText(applicationContext, R.string.emergency_session_ended_toast, Toast.LENGTH_SHORT).show()
        }
    }

    // --- Pomodoro Cycle ---

    private fun advancePomodoroPhase() {
        vibrateDoublePulse()
        if (pomodoroPhase == PomodoroPhase.FOCUS) {
            completedFocusCycles += 1
            pomodoroPhase = PomodoroPhase.BREAK
            pomodoroRemainingMillis = pomodoroBreakMin * 60_000L
            syncFocusFlags()
            postAlertNotification(
                title = getString(R.string.notif_focus_complete_title),
                body = getString(R.string.notif_focus_complete_body, pomodoroBreakMin)
            )
            handler.post {
                Toast.makeText(applicationContext, R.string.break_shorts_unlocked_toast, Toast.LENGTH_SHORT).show()
            }
        } else {
            pomodoroPhase = PomodoroPhase.FOCUS
            pomodoroRemainingMillis = pomodoroFocusMin * 60_000L
            syncFocusFlags()
            FocusAccessibilityService.enforceShortsBlockNow()
            postAlertNotification(
                title = getString(R.string.notif_break_complete_title),
                body = getString(R.string.notif_break_complete_body, pomodoroFocusMin)
            )
            handler.post {
                Toast.makeText(applicationContext, R.string.focus_shorts_locked_toast, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleMasterSessionComplete() {
        vibrateDoublePulse()
        endSessionCleanly(showCompleteNotification = true)
    }

    private fun endSessionCleanly(showCompleteNotification: Boolean) {
        isSessionActive = false
        sessionRemainingMillis = sessionDurationMillis
        pomodoroPhase = PomodoroPhase.FOCUS
        pomodoroRemainingMillis = pomodoroFocusMin * 60_000L

        isEmergencyPassActive = false
        emergencyPassEndTime = 0L
        emergencyPassUsedThisSession = false
        emergencyAbortEndTime = 0L
        FocusConfig.clearEmergencyState(this)

        syncFocusFlags()

        if (showCompleteNotification) {
            postAlertNotification(
                title = getString(R.string.session_complete_title),
                body = getString(R.string.session_complete_body)
            )
        }

        publishState()
        if (isStopwatchRunning) {
            updateForegroundNotificationNow()
            handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        } else {
            handler.removeCallbacks(tickRunnable)
            stopForegroundSafely()
        }
    }

    private fun updateSessionDuration(durationMs: Long) {
        val clamped = durationMs.coerceIn(60_000L, 23L * 3600L * 1000L + 59L * 60L * 1000L)
        sessionDurationMillis = clamped
        FocusConfig.setSessionDurationMillis(this, clamped)
        if (!isSessionActive) {
            sessionRemainingMillis = clamped
        }
        publishState()
    }

    // --- Independent Stopwatch Controls ---

    private fun toggleStopwatch() {
        if (isStopwatchRunning) {
            pauseStopwatchInternal()
        } else {
            isStopwatchRunning = true
            hasStopwatchStarted = true
            tickAnchorRealtime = SystemClock.elapsedRealtime()
            syncFocusFlags()
            ensureForegroundStarted()
            handler.removeCallbacks(tickRunnable)
            handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        }
        publishState()
        updateForegroundIfNeeded()
    }

    private fun pauseStopwatchInternal() {
        val now = SystemClock.elapsedRealtime()
        val delta = (now - tickAnchorRealtime).coerceAtLeast(0L)
        stopwatchElapsedMillis += delta
        isStopwatchRunning = false
        syncFocusFlags()
        if (!isSessionActive) {
            handler.removeCallbacks(tickRunnable)
            stopForegroundSafely()
        }
    }

    private fun resetStopwatch() {
        isStopwatchRunning = false
        hasStopwatchStarted = false
        stopwatchElapsedMillis = 0L
        syncFocusFlags()
        if (!isSessionActive) {
            handler.removeCallbacks(tickRunnable)
            stopForegroundSafely()
        }
        publishState()
    }

    // --- Flags & State Publishing ---

    private fun syncFocusFlags() {
        val breakNow = isSessionActive && pomodoroPhase == PomodoroPhase.BREAK
        FocusConfig.setSessionActive(this, isSessionActive)
        FocusConfig.setBreakActive(this, breakNow)
        FocusConfig.setFocusBlockingActive(this, isSessionActive && !breakNow && !isEmergencyPassActive)
        FocusConfig.setSessionRunning(this, isSessionActive)
    }

    private fun currentPomodoroTotalMillis(): Long =
        if (pomodoroPhase == PomodoroPhase.FOCUS) pomodoroFocusMin * 60_000L
        else pomodoroBreakMin * 60_000L

    private fun publishState() {
        val nowWall = System.currentTimeMillis()
        val passRem = if (isEmergencyPassActive) {
            (emergencyPassEndTime - nowWall).coerceAtLeast(0L)
        } else {
            0L
        }
        val abortRem = if (emergencyAbortEndTime > 0L) {
            (emergencyAbortEndTime - nowWall).coerceAtLeast(0L)
        } else {
            0L
        }
        val abortUnlocked = emergencyAbortEndTime > 0L && nowWall >= emergencyAbortEndTime

        _timerState.value = TimerUiState(
            isSessionActive = isSessionActive,
            sessionDurationMillis = sessionDurationMillis,
            sessionRemainingMillis = sessionRemainingMillis,
            pomodoroPhase = pomodoroPhase,
            pomodoroFocusMinutes = pomodoroFocusMin,
            pomodoroBreakMinutes = pomodoroBreakMin,
            pomodoroRemainingMillis = pomodoroRemainingMillis,
            pomodoroTotalMillis = currentPomodoroTotalMillis(),
            isBreakActive = isSessionActive && pomodoroPhase == PomodoroPhase.BREAK,
            completedFocusCycles = completedFocusCycles,
            isStopwatchRunning = isStopwatchRunning,
            hasStopwatchStarted = hasStopwatchStarted,
            stopwatchElapsedMillis = stopwatchElapsedMillis,
            isEmergencyPassActive = isEmergencyPassActive,
            emergencyPassRemainingMillis = passRem,
            emergencyPassUsedThisSession = emergencyPassUsedThisSession,
            emergencyAbortEndTime = emergencyAbortEndTime,
            emergencyAbortRemainingMillis = abortRem,
            isAbortUnlocked = abortUnlocked,
            mode = mode,
            customDurationMillis = customDurationMillis
        )
    }

    // --- Foreground Service & Notifications ---

    private fun ensureForegroundStarted() {
        val notification = buildTimerNotification()
        if (!isForegroundActive) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID_TIMER,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID_TIMER, notification)
            }
            isForegroundActive = true
        } else {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID_TIMER, notification)
        }
    }

    private fun stopForegroundSafely() {
        if (isForegroundActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundActive = false
        } else {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_TIMER)
        }
    }

    private fun updateForegroundIfNeeded() {
        if (isForegroundActive) {
            updateForegroundNotificationNow()
        }
    }

    private fun maybeUpdateForegroundNotification() {
        if (!isForegroundActive) return
        val keySec = if (isSessionActive) sessionRemainingMillis / 1000L else stopwatchElapsedMillis / 1000L
        if (keySec != lastNotificationSecond) {
            lastNotificationSecond = keySec
            updateForegroundNotificationNow()
        }
    }

    private fun updateForegroundNotificationNow() {
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID_TIMER, buildTimerNotification())
    }

    private fun buildTimerNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val body: String
        if (isSessionActive) {
            val phase = if (pomodoroPhase == PomodoroPhase.FOCUS) "FOCUS" else "BREAK"
            val pomoText = FocusConfig.formatDuration(pomodoroRemainingMillis)
            val sessionText = FocusConfig.formatDuration(sessionRemainingMillis)
            title = if (isEmergencyPassActive) {
                val passText = FocusConfig.formatDuration((emergencyPassEndTime - System.currentTimeMillis()).coerceAtLeast(0L))
                "EMERGENCY PASS · $passText"
            } else {
                "$phase · $pomoText"
            }
            body = when {
                isEmergencyPassActive -> "App lock paused · Adult & Uninstall Guard active"
                pomodoroPhase == PomodoroPhase.BREAK -> "Session $sessionText left · Shorts unlocked"
                else -> "Session $sessionText left · Distractions blocked"
            }
        } else {
            title = "Stopwatch · ${FocusConfig.formatDuration(stopwatchElapsedMillis)}"
            body = if (isStopwatchRunning) "Running in background" else "Paused"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_TIMER_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPending)
            .setOngoing(isSessionActive || isStopwatchRunning)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)

        if (!isSessionActive && hasStopwatchStarted) {
            val swToggle = Intent(this, TimerService::class.java).apply { action = ACTION_STOPWATCH_TOGGLE }
            val swPending = PendingIntent.getService(
                this,
                3,
                swToggle,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val label = if (isStopwatchRunning) getString(R.string.action_pause) else getString(R.string.action_resume)
            builder.addAction(0, label, swPending)
        }

        return builder.build()
    }

    private fun postAlertNotification(title: String, body: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID_ALERT, notification)
    }

    private fun vibrateDoublePulse() {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 140, 90, 220), -1))
        } catch (_: Exception) {
            // Device may lack vibrator hardware
        }
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val timerChannel = NotificationChannel(
            CHANNEL_TIMER_ID,
            getString(R.string.notification_channel_timer_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_timer_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            getString(R.string.notification_channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notification_channel_alerts_desc)
            enableVibration(true)
        }
        nm.createNotificationChannel(timerChannel)
        nm.createNotificationChannel(alertChannel)
    }

    companion object {
        private const val TICK_INTERVAL_MS = 250L
        private const val CHANNEL_TIMER_ID = "focus_standby_timer"
        private const val CHANNEL_ALERTS_ID = "focus_standby_alerts"
        private const val NOTIFICATION_ID_TIMER = 1001
        private const val NOTIFICATION_ID_ALERT = 1002

        const val ACTION_START_SESSION = "com.focusstandby.action.START_SESSION"
        const val ACTION_UPDATE_SESSION_DURATION = "com.focusstandby.action.UPDATE_SESSION_DURATION"
        const val ACTION_STOPWATCH_TOGGLE = "com.focusstandby.action.STOPWATCH_TOGGLE"
        const val ACTION_STOPWATCH_RESET = "com.focusstandby.action.STOPWATCH_RESET"

        const val ACTION_GRANT_EMERGENCY_PASS = "com.focusstandby.action.GRANT_EMERGENCY_PASS"
        const val ACTION_START_ABORT_COOLDOWN = "com.focusstandby.action.START_ABORT_COOLDOWN"
        const val ACTION_CONFIRM_ABORT_SESSION = "com.focusstandby.action.CONFIRM_ABORT_SESSION"

        const val ACTION_START_OR_RESUME = "com.focusstandby.action.START_OR_RESUME"
        const val ACTION_PAUSE = "com.focusstandby.action.PAUSE"
        const val ACTION_RESET = "com.focusstandby.action.RESET"
        const val ACTION_SKIP_PHASE = "com.focusstandby.action.SKIP_PHASE"
        const val ACTION_SWITCH_MODE = "com.focusstandby.action.SWITCH_MODE"
        const val ACTION_UPDATE_POMODORO = "com.focusstandby.action.UPDATE_POMODORO"
        const val ACTION_UPDATE_CUSTOM = "com.focusstandby.action.UPDATE_CUSTOM"
        const val ACTION_SYNC_INIT = "com.focusstandby.action.SYNC_INIT"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SESSION_DURATION_MS = "extra_session_duration_ms"
        const val EXTRA_FOCUS_MINUTES = "extra_focus_minutes"
        const val EXTRA_BREAK_MINUTES = "extra_break_minutes"
        const val EXTRA_CUSTOM_DURATION_MS = "extra_custom_duration_ms"

        private val _timerState = MutableStateFlow(TimerUiState())
        val timerState: StateFlow<TimerUiState> = _timerState.asStateFlow()

        fun sendAction(context: Context, action: String, configure: (Intent.() -> Unit)? = null) {
            val intent = Intent(context, TimerService::class.java).apply {
                this.action = action
                configure?.invoke(this)
            }
            val needsForeground = action == ACTION_START_SESSION ||
                action == ACTION_START_OR_RESUME ||
                action == ACTION_STOPWATCH_TOGGLE
            if (needsForeground) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
