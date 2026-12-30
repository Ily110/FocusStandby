package com.focusstandby

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.ActionMode
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private val standbyHandler = Handler(Looper.getMainLooper())
    private val clockHandler = Handler(Looper.getMainLooper())
    private val holdHandler = Handler(Looper.getMainLooper())

    private var isStandbyActive = false
    private var latestState = TimerUiState()
    private var activeDialog: Dialog? = null
    private var settingsDialog: BottomSheetDialog? = null
    private var settingsRefs: SettingsPanelRefs? = null
    private var emergencyDialog: Dialog? = null
    private var emergencyRefs: EmergencyDialogRefs? = null

    private var isHoldingPass = false
    private var holdStartElapsedMs = 0L
    private var currentMathAnswer = 0

    // Safe bounds tracked from WindowInsets + Dock layout
    private var safeInsetLeft = 0
    private var safeInsetTop = 0
    private var safeInsetRight = 0
    private var safeInsetBottom = 0

    // Root & Chrome views
    private lateinit var rootContainer: FrameLayout
    private lateinit var physicsCanvas: FrameLayout
    private lateinit var chromeOverlay: View
    private lateinit var btnSettings: FrameLayout
    private lateinit var dockWrapper: FrameLayout
    private lateinit var dockGlassLayer: View
    private lateinit var dockSlots: List<DockSlotViews>
    private lateinit var emergencySlot: FrameLayout
    private lateinit var emergencyIcon: ImageView

    // The 4 floating physics blocks
    private lateinit var blockPomodoro: FrameLayout
    private lateinit var tvPomodoroPhase: TextView
    private lateinit var tvPomodoroTime: TextView
    private lateinit var pbPomodoroProgress: ProgressBar
    private lateinit var tvSessionRemainingMini: TextView

    private lateinit var blockSessionTime: FrameLayout
    private lateinit var tvSessionDuration: TextView
    private lateinit var btnSessionPlay: FrameLayout

    private lateinit var blockClock: FrameLayout
    private lateinit var tvClockTime: TextView
    private lateinit var tvClockMeta: TextView

    private lateinit var blockStopwatch: FrameLayout
    private lateinit var tvStopwatchTime: TextView
    private lateinit var tvStopwatchHint: TextView

    // 60fps physics engine state
    private val bodies = mutableListOf<BlockBody>()
    private var physicsInitialized = false
    private var lastFrameNanos = 0L
    private val rectA = RectF()
    private val rectB = RectF()
    private var isPhysicsRunning = false

    // Drag / fling gesture tracking
    private var touchSlop = 0
    private var dragCandidate: BlockBody? = null
    private var isDraggingBlock = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var velocityTracker: VelocityTracker? = null
    private val tempLocation = IntArray(2)

    private val physicsFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isPhysicsRunning) return
            if (lastFrameNanos != 0L) {
                val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.004f, 0.04f)
                stepPhysics(dt)
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val postNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshSettingsPanelIfOpen()
        val msg = if (granted) R.string.notif_permission_granted else R.string.notif_permission_denied
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private val deviceAdminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val active = FocusConfig.isDeviceAdminActive(this) || result.resultCode == Activity.RESULT_OK
        FocusConfig.setUninstallProtectionEnabled(this, active && FocusConfig.isDeviceAdminActive(this))
        refreshSettingsPanelIfOpen()
    }

    private val enterStandbyRunnable = Runnable {
        if (latestState.isRunning &&
            activeDialog?.isShowing != true &&
            settingsDialog?.isShowing != true &&
            emergencyDialog?.isShowing != true
        ) {
            enterStandbyMode()
        }
    }

    private val holdTickRunnable = object : Runnable {
        override fun run() {
            val refs = emergencyRefs ?: return
            if (!isHoldingPass || emergencyDialog?.isShowing != true) return

            val elapsed = (SystemClock.elapsedRealtime() - holdStartElapsedMs).coerceAtLeast(0L)
            val progress = elapsed.coerceAtMost(HOLD_PASS_DURATION_MS).toInt()
            refs.pbHoldProgress.progress = progress

            val remainingSec = (((HOLD_PASS_DURATION_MS - elapsed) + 999L) / 1000L)
                .coerceIn(0L, HOLD_PASS_DURATION_MS / 1000L)
            refs.tvHoldCountdown.text = "${remainingSec}s"

            if (elapsed >= HOLD_PASS_DURATION_MS) {
                isHoldingPass = false
                refs.pbHoldProgress.progress = HOLD_PASS_DURATION_MS.toInt()
                refs.tvHoldCountdown.text = "0s"
                TimerService.sendAction(this@MainActivity, TimerService.ACTION_GRANT_EMERGENCY_PASS)
                return
            }
            holdHandler.postDelayed(this, HOLD_TICK_MS)
        }
    }

    private val clockTickRunnable = object : Runnable {
        override fun run() {
            updateClockBlock()
            val msUntilNextMinute = 60_000L - (System.currentTimeMillis() % 60_000L)
            clockHandler.postDelayed(this, msUntilNextMinute.coerceAtLeast(1_000L))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        bindViews()
        applyWindowInsets()
        setupLiquidGlassDock()
        setupPhysicsBodies()
        setupListeners()
        refreshDockSlots()
        updateClockBlock()

        TimerService.sendAction(this, TimerService.ACTION_SYNC_INIT)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TimerService.timerState.collect { state ->
                    val runningChanged = state.isRunning != latestState.isRunning
                    val sessionChanged = state.isSessionActive != latestState.isSessionActive
                    latestState = state
                    renderState(state)
                    refreshSettingsPanelTimerButton()
                    refreshEmergencyDialogIfOpen(state)
                    if (sessionChanged) {
                        applySessionVisibility(state.isSessionActive)
                    }
                    if (runningChanged) {
                        if (state.isRunning) {
                            resetStandbyTimer()
                        } else {
                            exitStandbyMode()
                            standbyHandler.removeCallbacks(enterStandbyRunnable)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDockSlots()
        refreshSettingsPanelIfOpen()
        clockHandler.removeCallbacks(clockTickRunnable)
        clockHandler.post(clockTickRunnable)
        startPhysicsLoop()
        if (latestState.isRunning && !isStandbyActive) {
            resetStandbyTimer()
        }
    }

    override fun onPause() {
        super.onPause()
        stopPhysicsLoop()
        clockHandler.removeCallbacks(clockTickRunnable)
        standbyHandler.removeCallbacks(enterStandbyRunnable)
    }

    override fun onDestroy() {
        stopPhysicsLoop()
        cancelHoldChallenge()
        standbyHandler.removeCallbacksAndMessages(null)
        clockHandler.removeCallbacksAndMessages(null)
        holdHandler.removeCallbacksAndMessages(null)
        velocityTracker?.recycle()
        velocityTracker = null
        activeDialog?.dismiss()
        activeDialog = null
        settingsDialog?.dismiss()
        settingsDialog = null
        settingsRefs = null
        emergencyDialog?.dismiss()
        emergencyDialog = null
        emergencyRefs = null
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (isStandbyActive) {
            exitStandbyMode()
        }
        resetStandbyTimer()
    }

    /**
     * Enables smooth drag-and-fling anywhere on any of the 4 floating blocks while keeping
     * internal buttons (Session Play, Session Duration picker, Stopwatch tap/long-press) responsive.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (activeDialog?.isShowing == true ||
            settingsDialog?.isShowing == true ||
            emergencyDialog?.isShowing == true
        ) {
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragCandidate = findTopVisibleBodyAt(ev.rawX, ev.rawY)
                isDraggingBlock = false
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                velocityTracker?.recycle()
                velocityTracker = if (dragCandidate != null) {
                    VelocityTracker.obtain().also { it.addMovement(ev) }
                } else {
                    null
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val candidate = dragCandidate
                if (candidate != null) {
                    velocityTracker?.addMovement(ev)
                    val totalDx = ev.rawX - downRawX
                    val totalDy = ev.rawY - downRawY
                    if (!isDraggingBlock && hypot(totalDx, totalDy) > touchSlop) {
                        isDraggingBlock = true
                        candidate.isDragging = true
                        // Cancel any pending child press/click once user begins dragging
                        val cancelEvent = MotionEvent.obtain(ev).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                    }
                    if (isDraggingBlock) {
                        val dx = ev.rawX - lastRawX
                        val dy = ev.rawY - lastRawY
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        moveDraggedBody(candidate, dx, dy)
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val candidate = dragCandidate
                if (candidate != null && isDraggingBlock) {
                    velocityTracker?.addMovement(ev)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val density = resources.displayMetrics.density
                    val maxFling = MAX_FLING_SPEED_DP_S * density
                    val vx = (velocityTracker?.xVelocity ?: 0f).coerceIn(-maxFling, maxFling)
                    val vy = (velocityTracker?.yVelocity ?: 0f).coerceIn(-maxFling, maxFling)
                    val minSpeed = candidate.cruiseSpeed * 0.5f
                    if (hypot(vx, vy) >= minSpeed) {
                        candidate.vx = vx
                        candidate.vy = vy
                    }
                    candidate.isDragging = false
                    isDraggingBlock = false
                    dragCandidate = null
                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }
                dragCandidate = null
                isDraggingBlock = false
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        physicsCanvas = findViewById(R.id.physicsCanvas)
        chromeOverlay = findViewById(R.id.chromeOverlay)
        btnSettings = findViewById(R.id.btnSettings)
        dockWrapper = findViewById(R.id.dockWrapper)
        dockGlassLayer = findViewById(R.id.dockGlassLayer)

        blockPomodoro = findViewById(R.id.blockPomodoro)
        tvPomodoroPhase = findViewById(R.id.tvPomodoroPhase)
        tvPomodoroTime = findViewById(R.id.tvPomodoroTime)
        pbPomodoroProgress = findViewById(R.id.pbPomodoroProgress)
        tvSessionRemainingMini = findViewById(R.id.tvSessionRemainingMini)

        blockSessionTime = findViewById(R.id.blockSessionTime)
        tvSessionDuration = findViewById(R.id.tvSessionDuration)
        btnSessionPlay = findViewById(R.id.btnSessionPlay)

        blockClock = findViewById(R.id.blockClock)
        tvClockTime = findViewById(R.id.tvClockTime)
        tvClockMeta = findViewById(R.id.tvClockMeta)

        blockStopwatch = findViewById(R.id.blockStopwatch)
        tvStopwatchTime = findViewById(R.id.tvStopwatchTime)
        tvStopwatchHint = findViewById(R.id.tvStopwatchHint)

        dockSlots = listOf(
            DockSlotViews(findViewById(R.id.dockSlot0), findViewById(R.id.dockIcon0)),
            DockSlotViews(findViewById(R.id.dockSlot1), findViewById(R.id.dockIcon1)),
            DockSlotViews(findViewById(R.id.dockSlot2), findViewById(R.id.dockIcon2))
        )
        emergencySlot = findViewById(R.id.emergencySlot)
        emergencyIcon = findViewById(R.id.emergencyIcon)
    }

    private fun applyWindowInsets() {
        val baseLeft = chromeOverlay.paddingLeft
        val baseTop = chromeOverlay.paddingTop
        val baseRight = chromeOverlay.paddingRight
        val baseBottom = chromeOverlay.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(chromeOverlay) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            safeInsetLeft = bars.left
            safeInsetTop = bars.top
            safeInsetRight = bars.right
            safeInsetBottom = bars.bottom
            view.updatePadding(
                left = baseLeft + bars.left,
                top = baseTop + bars.top,
                right = baseRight + bars.right,
                bottom = baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupLiquidGlassDock() {
        val radiusPx = 32f * resources.displayMetrics.density
        dockWrapper.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        dockWrapper.clipToOutline = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dockGlassLayer.setRenderEffect(
                RenderEffect.createBlurEffect(14f, 14f, Shader.TileMode.CLAMP)
            )
        }
    }

    private fun setupPhysicsBodies() {
        val density = resources.displayMetrics.density
        bodies.clear()
        bodies.add(
            BlockBody(
                view = blockPomodoro,
                vx = 28f * density,
                vy = 22f * density,
                cruiseSpeed = 34f * density
            )
        )
        bodies.add(
            BlockBody(
                view = blockSessionTime,
                vx = -24f * density,
                vy = 26f * density,
                cruiseSpeed = 34f * density
            )
        )
        bodies.add(
            BlockBody(
                view = blockClock,
                vx = 22f * density,
                vy = -26f * density,
                cruiseSpeed = 32f * density
            )
        )
        bodies.add(
            BlockBody(
                view = blockStopwatch,
                vx = -28f * density,
                vy = -20f * density,
                cruiseSpeed = 33f * density
            )
        )

        physicsCanvas.post {
            placeInitialBlocks()
        }
    }

    private fun placeInitialBlocks() {
        val canvasW = physicsCanvas.width.toFloat()
        val canvasH = physicsCanvas.height.toFloat()
        if (canvasW <= 0f || canvasH <= 0f) return

        val density = resources.displayMetrics.density
        val minX = safeInsetLeft + 10f * density
        val maxX = canvasW - safeInsetRight - 10f * density
        val minY = safeInsetTop + 56f * density
        val maxY = computeDockTopBoundY(canvasH)

        val availW = max(200f, maxX - minX)
        val availH = max(200f, maxY - minY)

        // Responsive square size so all 4 blocks have plenty of open OLED drift space in portrait & landscape
        val isLandscape = canvasW > canvasH
        val targetDp = if (isLandscape) {
            min(140f, min((availW - 60f * density) / 4f / density, (availH - 28f * density) / density))
                .coerceIn(108f, 144f)
        } else {
            min(156f, min((availW - 32f * density) / 2f / density, (availH - 80f * density) / 2f / density))
                .coerceIn(124f, 160f)
        }
        val blockPx = (targetDp * density).toInt()

        bodies.forEach { body ->
            val lp = body.view.layoutParams
            lp.width = blockPx
            lp.height = blockPx
            body.view.layoutParams = lp
            body.width = blockPx.toFloat()
            body.height = blockPx.toFloat()
        }

        if (isLandscape) {
            // Balanced 2x2 or 4-across staggered layout in landscape
            if (availW >= blockPx * 4f + 48f * density) {
                val gap = (availW - blockPx * 4f) / 5f
                val midY = minY + (availH - blockPx) / 2f
                val offsets = floatArrayOf(-24f * density, 22f * density, -18f * density, 20f * density)
                bodies.forEachIndexed { idx, body ->
                    body.x = minX + gap + idx * (blockPx + gap)
                    body.y = (midY + offsets[idx]).coerceIn(minY, max(minY, maxY - blockPx))
                    body.syncView()
                }
            } else {
                placeGrid2x2(minX, maxX, minY, maxY, blockPx.toFloat())
            }
        } else {
            placeGrid2x2(minX, maxX, minY, maxY, blockPx.toFloat())
        }

        physicsInitialized = true
    }

    private fun placeGrid2x2(minX: Float, maxX: Float, minY: Float, maxY: Float, size: Float) {
        val gapX = max(8f, ((maxX - minX) - size * 2f) / 3f)
        val gapY = max(8f, ((maxY - minY) - size * 2f) / 3f)
        val coords = listOf(
            (minX + gapX) to (minY + gapY),
            (minX + gapX * 2f + size) to (minY + gapY * 1.15f),
            (minX + gapX * 0.9f) to (minY + gapY * 2f + size),
            (minX + gapX * 2f + size) to (minY + gapY * 1.85f + size)
        )
        bodies.forEachIndexed { idx, body ->
            val (px, py) = coords[idx]
            body.x = px.coerceIn(minX, max(minX, maxX - size))
            body.y = py.coerceIn(minY, max(minY, maxY - size))
            body.syncView()
        }
    }

    private fun computeDockTopBoundY(canvasH: Float): Float {
        val density = resources.displayMetrics.density
        val dockTop = if (dockWrapper.height > 0 && dockWrapper.top > 0) {
            dockWrapper.top.toFloat()
        } else {
            canvasH - safeInsetBottom - 96f * density
        }
        return dockTop - 14f * density
    }

    private fun startPhysicsLoop() {
        if (isPhysicsRunning) return
        isPhysicsRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(physicsFrameCallback)
    }

    private fun stopPhysicsLoop() {
        isPhysicsRunning = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(physicsFrameCallback)
    }

    private fun stepPhysics(dt: Float) {
        if (!physicsInitialized) return
        val canvasW = physicsCanvas.width.toFloat()
        val canvasH = physicsCanvas.height.toFloat()
        if (canvasW <= 0f || canvasH <= 0f) return

        val density = resources.displayMetrics.density
        val minX = safeInsetLeft + 6f * density
        val maxX = canvasW - safeInsetRight - 6f * density
        val minY = safeInsetTop + 6f * density
        val maxY = computeDockTopBoundY(canvasH)

        // 1. Move & gently damp flings back toward calm anti-burn-in cruise speed
        for (body in bodies) {
            if (body.view.visibility != View.VISIBLE || body.isDragging) continue

            val speed = hypot(body.vx, body.vy)
            if (speed > body.cruiseSpeed * 1.08f) {
                val factor = (1f - 1.6f * dt).coerceAtLeast(0.85f)
                body.vx *= factor
                body.vy *= factor
            } else if (speed < body.cruiseSpeed * 0.65f) {
                val scale = if (speed > 0.5f) (body.cruiseSpeed * 0.85f) / speed else 1f
                if (speed <= 0.5f) {
                    body.vx = body.cruiseSpeed * 0.72f
                    body.vy = body.cruiseSpeed * 0.68f
                } else {
                    body.vx *= scale
                    body.vy *= scale
                }
            }

            body.x += body.vx * dt
            body.y += body.vy * dt

            // Elastic wall & bottom-dock boundary bounces
            val limitRight = max(minX, maxX - body.width)
            val limitBottom = max(minY, maxY - body.height)

            if (body.x <= minX) {
                body.x = minX
                body.vx = abs(body.vx)
            } else if (body.x >= limitRight) {
                body.x = limitRight
                body.vx = -abs(body.vx)
            }

            if (body.y <= minY) {
                body.y = minY
                body.vy = abs(body.vy)
            } else if (body.y >= limitBottom) {
                body.y = limitBottom
                body.vy = -abs(body.vy)
            }
        }

        // 2. Block-to-block elastic RectF collision detection & resolution
        val count = bodies.size
        for (i in 0 until count) {
            val a = bodies[i]
            if (a.view.visibility != View.VISIBLE) continue
            for (j in i + 1 until count) {
                val b = bodies[j]
                if (b.view.visibility != View.VISIBLE) continue
                resolveElasticCollision(a, b)
            }
        }

        // 3. Re-clamp and apply coordinates to views
        for (body in bodies) {
            if (body.view.visibility != View.VISIBLE) continue
            val limitRight = max(minX, maxX - body.width)
            val limitBottom = max(minY, maxY - body.height)
            body.x = body.x.coerceIn(minX, limitRight)
            body.y = body.y.coerceIn(minY, limitBottom)
            body.syncView()
        }
    }

    private fun resolveElasticCollision(a: BlockBody, b: BlockBody) {
        rectA.set(a.x, a.y, a.x + a.width, a.y + a.height)
        rectB.set(b.x, b.y, b.x + b.width, b.y + b.height)

        if (!RectF.intersects(rectA, rectB)) return

        val overlapX = min(rectA.right, rectB.right) - max(rectA.left, rectB.left)
        val overlapY = min(rectA.bottom, rectB.bottom) - max(rectA.top, rectB.top)
        if (overlapX <= 0f || overlapY <= 0f) return

        val pad = 1.5f
        if (overlapX < overlapY) {
            val push = overlapX + pad
            when {
                a.isDragging && !b.isDragging -> {
                    b.x += if (b.centerX() >= a.centerX()) push else -push
                    b.vx = abs(b.vx) * (if (b.centerX() >= a.centerX()) 1f else -1f)
                }
                b.isDragging && !a.isDragging -> {
                    a.x += if (a.centerX() >= b.centerX()) push else -push
                    a.vx = abs(a.vx) * (if (a.centerX() >= b.centerX()) 1f else -1f)
                }
                else -> {
                    val half = push / 2f
                    if (a.centerX() <= b.centerX()) {
                        a.x -= half
                        b.x += half
                    } else {
                        a.x += half
                        b.x -= half
                    }
                    val temp = a.vx
                    a.vx = b.vx
                    b.vx = temp
                    // Ensure clean separation if both velocities had identical sign/speed
                    if (a.centerX() <= b.centerX() && a.vx > b.vx) {
                        val speedA = max(abs(a.vx), a.cruiseSpeed * 0.6f)
                        val speedB = max(abs(b.vx), b.cruiseSpeed * 0.6f)
                        a.vx = -speedA
                        b.vx = speedB
                    } else if (a.centerX() > b.centerX() && a.vx < b.vx) {
                        val speedA = max(abs(a.vx), a.cruiseSpeed * 0.6f)
                        val speedB = max(abs(b.vx), b.cruiseSpeed * 0.6f)
                        a.vx = speedA
                        b.vx = -speedB
                    }
                }
            }
        } else {
            val push = overlapY + pad
            when {
                a.isDragging && !b.isDragging -> {
                    b.y += if (b.centerY() >= a.centerY()) push else -push
                    b.vy = abs(b.vy) * (if (b.centerY() >= a.centerY()) 1f else -1f)
                }
                b.isDragging && !a.isDragging -> {
                    a.y += if (a.centerY() >= b.centerY()) push else -push
                    a.vy = abs(a.vy) * (if (a.centerY() >= b.centerY()) 1f else -1f)
                }
                else -> {
                    val half = push / 2f
                    if (a.centerY() <= b.centerY()) {
                        a.y -= half
                        b.y += half
                    } else {
                        a.y += half
                        b.y -= half
                    }
                    val temp = a.vy
                    a.vy = b.vy
                    b.vy = temp
                    if (a.centerY() <= b.centerY() && a.vy > b.vy) {
                        val speedA = max(abs(a.vy), a.cruiseSpeed * 0.6f)
                        val speedB = max(abs(b.vy), b.cruiseSpeed * 0.6f)
                        a.vy = -speedA
                        b.vy = speedB
                    } else if (a.centerY() > b.centerY() && a.vy < b.vy) {
                        val speedA = max(abs(a.vy), a.cruiseSpeed * 0.6f)
                        val speedB = max(abs(b.vy), b.cruiseSpeed * 0.6f)
                        a.vy = speedA
                        b.vy = -speedB
                    }
                }
            }
        }

        // Prevent pure axis-locked loops
        if (abs(a.vx) < 8f) a.vx = (if (a.vx == 0f) 1f else sign(a.vx)) * 12f
        if (abs(b.vx) < 8f) b.vx = (if (b.vx == 0f) -1f else sign(b.vx)) * 12f
    }

    private fun findTopVisibleBodyAt(rawX: Float, rawY: Float): BlockBody? {
        for (i in bodies.indices.reversed()) {
            val body = bodies[i]
            if (body.view.visibility != View.VISIBLE) continue
            body.view.getLocationOnScreen(tempLocation)
            val left = tempLocation[0].toFloat()
            val top = tempLocation[1].toFloat()
            if (rawX >= left && rawX <= left + body.view.width &&
                rawY >= top && rawY <= top + body.view.height
            ) {
                return body
            }
        }
        return null
    }

    private fun moveDraggedBody(body: BlockBody, dx: Float, dy: Float) {
        val density = resources.displayMetrics.density
        val minX = safeInsetLeft + 6f * density
        val maxX = physicsCanvas.width.toFloat() - safeInsetRight - 6f * density
        val minY = safeInsetTop + 6f * density
        val maxY = computeDockTopBoundY(physicsCanvas.height.toFloat())

        body.x = (body.x + dx).coerceIn(minX, max(minX, maxX - body.width))
        body.y = (body.y + dy).coerceIn(minY, max(minY, maxY - body.height))
        body.syncView()
    }

    // --- Listeners ---

    private fun setupListeners() {
        rootContainer.setOnClickListener {
            if (isStandbyActive) {
                exitStandbyMode()
            }
            resetStandbyTimer()
        }

        btnSettings.setOnClickListener {
            if (!latestState.isSessionActive) {
                showSettingsPanel()
            }
        }

        // Session Time Block: tap duration to edit hr/min, tap Play to launch Master Session + hide block & settings
        tvSessionDuration.setOnClickListener {
            if (!latestState.isSessionActive) {
                showSessionDurationPicker()
            }
        }
        btnSessionPlay.setOnClickListener {
            if (latestState.isSessionActive) return@setOnClickListener
            val formatted = FocusConfig.formatSessionHrMin(latestState.sessionDurationMillis)
            applySessionVisibility(sessionActive = true)
            TimerService.sendAction(this, TimerService.ACTION_START_SESSION)
            Toast.makeText(
                this,
                getString(R.string.session_started_toast, formatted),
                Toast.LENGTH_SHORT
            ).show()
        }

        // Stopwatch Block: independent tap start/pause & long-press reset
        blockStopwatch.setOnClickListener {
            TimerService.sendAction(this, TimerService.ACTION_STOPWATCH_TOGGLE)
        }
        blockStopwatch.setOnLongClickListener {
            TimerService.sendAction(this, TimerService.ACTION_STOPWATCH_RESET)
            Toast.makeText(this, R.string.stopwatch_reset_toast, Toast.LENGTH_SHORT).show()
            true
        }

        // Liquid-Glass 3-App Study Dock
        dockSlots.forEachIndexed { index, slot ->
            slot.container.setOnClickListener {
                val pkg = FocusConfig.getDockSlot(this, index)
                if (pkg == null) {
                    if (FocusConfig.isDockLocked(this)) {
                        Toast.makeText(this, R.string.dock_locked_toast, Toast.LENGTH_SHORT).show()
                    } else {
                        showAppPickerDialog(index)
                    }
                } else {
                    launchDockApp(index, pkg)
                }
            }
            slot.container.setOnLongClickListener {
                if (FocusConfig.isDockLocked(this)) {
                    Toast.makeText(this, R.string.dock_locked_toast, Toast.LENGTH_SHORT).show()
                } else {
                    showAppPickerDialog(index)
                }
                true
            }
        }

        // Slot 4: Dedicated Emergency Pass
        emergencySlot.setOnClickListener {
            if (!latestState.isSessionActive) {
                Toast.makeText(this, R.string.emergency_idle_toast, Toast.LENGTH_SHORT).show()
            } else {
                showEmergencyExitDialog()
            }
        }
    }

    // --- Session Visibility Rule ---

    private fun applySessionVisibility(sessionActive: Boolean) {
        if (sessionActive) {
            settingsDialog?.dismiss()
            activeDialog?.dismiss()
            blockSessionTime.animate().cancel()
            btnSettings.animate().cancel()
            blockSessionTime.visibility = View.GONE
            btnSettings.visibility = View.GONE
        } else {
            emergencyDialog?.dismiss()
            blockSessionTime.visibility = View.VISIBLE
            blockSessionTime.alpha = if (isStandbyActive) STANDBY_BLOCK_ALPHA else 1f
            if (!isStandbyActive) {
                btnSettings.visibility = View.VISIBLE
                btnSettings.alpha = 1f
            }
        }
    }

    // --- 5-Second OLED Standby Mode ---

    private fun resetStandbyTimer() {
        standbyHandler.removeCallbacks(enterStandbyRunnable)
        if (latestState.isRunning &&
            activeDialog?.isShowing != true &&
            settingsDialog?.isShowing != true &&
            emergencyDialog?.isShowing != true
        ) {
            standbyHandler.postDelayed(enterStandbyRunnable, STANDBY_DELAY_MS)
        }
    }

    private fun enterStandbyMode() {
        if (isStandbyActive) return
        isStandbyActive = true

        dockWrapper.animate()
            .alpha(0f)
            .setDuration(STANDBY_FADE_MS)
            .withEndAction { if (isStandbyActive) dockWrapper.visibility = View.INVISIBLE }
            .start()

        if (!latestState.isSessionActive) {
            btnSettings.animate()
                .alpha(0f)
                .setDuration(STANDBY_FADE_MS)
                .withEndAction { if (isStandbyActive) btnSettings.visibility = View.INVISIBLE }
                .start()
        }

        // Gently dim all visible floating blocks on the pitch-black OLED canvas
        bodies.forEach { body ->
            if (body.view.visibility == View.VISIBLE) {
                body.view.animate().alpha(STANDBY_BLOCK_ALPHA).setDuration(STANDBY_FADE_MS).start()
            }
        }
    }

    private fun exitStandbyMode() {
        isStandbyActive = false

        dockWrapper.visibility = View.VISIBLE
        dockWrapper.animate().alpha(1f).setDuration(WAKE_FADE_MS).start()

        if (!latestState.isSessionActive) {
            btnSettings.visibility = View.VISIBLE
            btnSettings.animate().alpha(1f).setDuration(WAKE_FADE_MS).start()
        } else {
            btnSettings.visibility = View.GONE
        }

        bodies.forEach { body ->
            if (body.view.visibility == View.VISIBLE) {
                body.view.animate().alpha(1f).setDuration(WAKE_FADE_MS).start()
            }
        }
    }

    // --- Render State to All 4 Blocks ---

    private fun renderState(state: TimerUiState) {
        // 1. Pomodoro Block
        val isBreak = state.isSessionActive && state.pomodoroPhase == PomodoroPhase.BREAK
        tvPomodoroPhase.text = getString(
            if (isBreak) R.string.label_mode_break else R.string.label_mode_focus
        )
        tvPomodoroPhase.setTextColor(
            ContextCompat.getColor(
                this,
                if (isBreak) R.color.white else R.color.text_secondary
            )
        )
        tvPomodoroTime.text = FocusConfig.formatDuration(state.pomodoroRemainingMillis)
        pbPomodoroProgress.progress = state.pomodoroProgressPermille

        if (state.isSessionActive) {
            tvSessionRemainingMini.visibility = View.VISIBLE
            tvSessionRemainingMini.text = getString(
                R.string.session_remaining_mini,
                FocusConfig.formatDuration(state.sessionRemainingMillis)
            )
        } else {
            tvSessionRemainingMini.visibility = View.GONE
        }

        // 2. Session Time Block
        val sessionFormatted = FocusConfig.formatSessionHrMin(state.sessionDurationMillis)
        tvSessionDuration.text = sessionFormatted
        tvSessionDuration.contentDescription = getString(R.string.session_duration_cd, sessionFormatted)
        if (state.isSessionActive) {
            blockSessionTime.visibility = View.GONE
            btnSettings.visibility = View.GONE
        } else if (blockSessionTime.visibility != View.VISIBLE) {
            blockSessionTime.visibility = View.VISIBLE
            blockSessionTime.alpha = if (isStandbyActive) STANDBY_BLOCK_ALPHA else 1f
            if (!isStandbyActive) {
                btnSettings.visibility = View.VISIBLE
                btnSettings.alpha = 1f
            }
        }

        // 3. Stopwatch Block
        tvStopwatchTime.text = FocusConfig.formatDuration(state.stopwatchElapsedMillis)
        tvStopwatchHint.setText(
            when {
                state.isStopwatchRunning -> R.string.stopwatch_hint_running
                state.hasStopwatchStarted -> R.string.stopwatch_hint_paused
                else -> R.string.stopwatch_hint_idle
            }
        )

        // 4. Dock Slot 4 visual emphasis when session is active
        emergencyIcon.alpha = when {
            state.isEmergencyPassActive -> 1.0f
            state.isSessionActive -> 0.96f
            else -> 0.62f
        }
    }

    private fun updateClockBlock() {
        val now = Date()
        tvClockTime.text = DateFormat.getTimeFormat(this).format(now)
            .replace(" AM", "")
            .replace(" PM", "")
            .replace(" am", "")
            .replace(" pm", "")
            .trim()
        val is24h = DateFormat.is24HourFormat(this)
        val pattern = if (is24h) "EEE d MMM" else "a · EEE d MMM"
        tvClockMeta.text = SimpleDateFormat(pattern, Locale.getDefault()).format(now)
            .uppercase(Locale.getDefault())
    }

    // --- Session Time (-- hr -- min) Picker ---

    private fun showSessionDurationPicker() {
        val currentTotalMinutes = (latestState.sessionDurationMillis / 60_000L).toInt()
        var hours = currentTotalMinutes / 60
        var minutes = currentTotalMinutes % 60

        val dialog = Dialog(this, R.style.Theme_FocusStandby_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_duration_picker, null)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        view.findViewById<TextView>(R.id.tvDurationTitle).setText(R.string.session_picker_title)
        view.findViewById<TextView>(R.id.labelField1).setText(R.string.label_hours)
        view.findViewById<TextView>(R.id.labelField2).setText(R.string.label_minutes)
        view.findViewById<View>(R.id.rowField3).visibility = View.GONE

        val tvHours = view.findViewById<TextView>(R.id.tvField1Value)
        val tvMinutes = view.findViewById<TextView>(R.id.tvField2Value)
        fun refresh() {
            tvHours.text = String.format(Locale.US, "%02d", hours)
            tvMinutes.text = String.format(Locale.US, "%02d", minutes)
        }
        refresh()

        view.findViewById<ImageButton>(R.id.btnField1Minus).setOnClickListener {
            hours = (hours - 1).coerceAtLeast(0); refresh()
        }
        view.findViewById<ImageButton>(R.id.btnField1Plus).setOnClickListener {
            hours = (hours + 1).coerceAtMost(23); refresh()
        }
        view.findViewById<ImageButton>(R.id.btnField2Minus).setOnClickListener {
            minutes = (minutes - 5).coerceAtLeast(0); refresh()
        }
        view.findViewById<ImageButton>(R.id.btnField2Plus).setOnClickListener {
            minutes = (minutes + 5).coerceAtMost(55); refresh()
        }

        val chip1 = view.findViewById<TextView>(R.id.chipPreset1)
        val chip2 = view.findViewById<TextView>(R.id.chipPreset2)
        val chip3 = view.findViewById<TextView>(R.id.chipPreset3)
        chip1.text = "1 hr"
        chip2.text = "2 hr"
        chip3.text = "3 hr"
        chip1.setOnClickListener { hours = 1; minutes = 0; refresh() }
        chip2.setOnClickListener { hours = 2; minutes = 0; refresh() }
        chip3.setOnClickListener { hours = 3; minutes = 0; refresh() }

        view.findViewById<TextView>(R.id.btnDurationCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<TextView>(R.id.btnDurationSave).setOnClickListener {
            val totalMillis = ((hours * 60L) + minutes) * 60_000L
            if (totalMillis < 60_000L) {
                Toast.makeText(this, R.string.session_zero_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TimerService.sendAction(this, TimerService.ACTION_UPDATE_SESSION_DURATION) {
                putExtra(TimerService.EXTRA_SESSION_DURATION_MS, totalMillis)
            }
            dialog.dismiss()
        }

        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            resetStandbyTimer()
        }
        dialog.show()
    }

    // --- Two-Stage Emergency Exit Dialog ---

    @SuppressLint("ClickableViewAccessibility")
    private fun showEmergencyExitDialog() {
        emergencyDialog?.dismiss()
        standbyHandler.removeCallbacks(enterStandbyRunnable)

        val dialog = Dialog(this, R.style.Theme_FocusStandby_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_emergency_exit, null)
        dialog.setContentView(view)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val refs = EmergencyDialogRefs(
            tvPassStatusBadge = view.findViewById(R.id.tvPassStatusBadge),
            passChallengeContainer = view.findViewById(R.id.passChallengeContainer),
            tabHoldChallenge = view.findViewById(R.id.tabHoldChallenge),
            tabMathChallenge = view.findViewById(R.id.tabMathChallenge),
            panelHoldChallenge = view.findViewById(R.id.panelHoldChallenge),
            btnHoldPass = view.findViewById(R.id.btnHoldPass),
            pbHoldProgress = view.findViewById(R.id.pbHoldProgress),
            tvHoldCountdown = view.findViewById(R.id.tvHoldCountdown),
            panelMathChallenge = view.findViewById(R.id.panelMathChallenge),
            tvMathEquation = view.findViewById(R.id.tvMathEquation),
            etMathAnswer = view.findViewById(R.id.etMathAnswer),
            btnMathSubmit = view.findViewById(R.id.btnMathSubmit),
            tvMathError = view.findViewById(R.id.tvMathError),
            abortTypingStep = view.findViewById(R.id.abortTypingStep),
            etTypingPhrase = view.findViewById(R.id.etTypingPhrase),
            tvTypingError = view.findViewById(R.id.tvTypingError),
            btnStartAbortCooldown = view.findViewById(R.id.btnStartAbortCooldown),
            abortCooldownStep = view.findViewById(R.id.abortCooldownStep),
            tvAbortCooldownTime = view.findViewById(R.id.tvAbortCooldownTime),
            btnConfirmAbortSession = view.findViewById(R.id.btnConfirmAbortSession)
        )
        emergencyRefs = refs

        view.findViewById<ImageButton>(R.id.btnCloseEmergency).setOnClickListener {
            dialog.dismiss()
        }

        // Option A: Hold 15s / Math tab switcher
        fun selectHoldTab() {
            cancelHoldChallenge()
            refs.panelHoldChallenge.visibility = View.VISIBLE
            refs.panelMathChallenge.visibility = View.GONE
            refs.tabHoldChallenge.setBackgroundResource(R.drawable.bg_tab_active)
            refs.tabHoldChallenge.setTextColor(ContextCompat.getColor(this, R.color.white))
            refs.tabHoldChallenge.setTypeface(null, android.graphics.Typeface.BOLD)
            refs.tabMathChallenge.setBackgroundColor(Color.TRANSPARENT)
            refs.tabMathChallenge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            refs.tabMathChallenge.setTypeface(null, android.graphics.Typeface.NORMAL)
        }

        fun selectMathTab() {
            cancelHoldChallenge()
            refs.panelHoldChallenge.visibility = View.GONE
            refs.panelMathChallenge.visibility = View.VISIBLE
            refs.tabMathChallenge.setBackgroundResource(R.drawable.bg_tab_active)
            refs.tabMathChallenge.setTextColor(ContextCompat.getColor(this, R.color.white))
            refs.tabMathChallenge.setTypeface(null, android.graphics.Typeface.BOLD)
            refs.tabHoldChallenge.setBackgroundColor(Color.TRANSPARENT)
            refs.tabHoldChallenge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            refs.tabHoldChallenge.setTypeface(null, android.graphics.Typeface.NORMAL)
            generateMathChallenge(refs)
        }

        refs.tabHoldChallenge.setOnClickListener { selectHoldTab() }
        refs.tabMathChallenge.setOnClickListener { selectMathTab() }

        // Option A - 15-Second Press-and-Hold Ring
        refs.pbHoldProgress.max = HOLD_PASS_DURATION_MS.toInt()
        refs.pbHoldProgress.progress = 0
        refs.tvHoldCountdown.text = "${HOLD_PASS_DURATION_MS / 1000L}s"
        refs.btnHoldPass.setOnTouchListener { v, event ->
            if (latestState.emergencyPassUsedThisSession || latestState.isEmergencyPassActive) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.isPressed = true
                    isHoldingPass = true
                    holdStartElapsedMs = SystemClock.elapsedRealtime()
                    refs.pbHoldProgress.progress = 0
                    refs.tvHoldCountdown.text = "${HOLD_PASS_DURATION_MS / 1000L}s"
                    holdHandler.removeCallbacks(holdTickRunnable)
                    holdHandler.post(holdTickRunnable)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.isPressed = false
                    cancelHoldChallenge()
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    v.isPressed = false
                    cancelHoldChallenge()
                    true
                }
                else -> false
            }
        }

        // Option A - Multi-Step Math Challenge
        generateMathChallenge(refs)
        fun validateMathAnswer() {
            val guess = refs.etMathAnswer.text?.toString()?.trim()?.toIntOrNull()
            if (guess != null && guess == currentMathAnswer) {
                refs.tvMathError.visibility = View.GONE
                TimerService.sendAction(this, TimerService.ACTION_GRANT_EMERGENCY_PASS)
            } else {
                refs.tvMathError.visibility = View.VISIBLE
                generateMathChallenge(refs)
            }
        }
        refs.btnMathSubmit.setOnClickListener { validateMathAnswer() }
        refs.etMathAnswer.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                validateMathAnswer()
                true
            } else {
                false
            }
        }

        // Option B - Step 1: Exact Typing Challenge with copy-paste disabled
        val targetPhrase = getString(R.string.emergency_typing_phrase)
        val blockedActionMode = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
            override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false
            override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode?) = Unit
        }
        view.findViewById<TextView>(R.id.tvTargetPhrase).apply {
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = blockedActionMode
        }
        refs.etTypingPhrase.apply {
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = blockedActionMode
            customInsertionActionModeCallback = blockedActionMode
        }

        var previousTypingText = ""
        var revertingPaste = false
        refs.etTypingPhrase.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (revertingPaste) return
                val current = s?.toString().orEmpty()
                // Reject clipboard / paste-chip insertions larger than a single keystroke burst
                if (count > MAX_PASTE_BURST_CHARS) {
                    revertingPaste = true
                    refs.etTypingPhrase.setText(previousTypingText)
                    refs.etTypingPhrase.setSelection(previousTypingText.length)
                    revertingPaste = false
                    refs.tvTypingError.setText(R.string.emergency_typing_mismatch)
                    refs.tvTypingError.visibility = View.VISIBLE
                    return
                }
                previousTypingText = current
                val matches = current == targetPhrase
                refs.btnStartAbortCooldown.isEnabled = matches
                refs.btnStartAbortCooldown.alpha = if (matches) 1f else 0.4f
                refs.tvTypingError.visibility = if (current.isNotEmpty() && !matches) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        refs.btnStartAbortCooldown.setOnClickListener {
            if (refs.etTypingPhrase.text?.toString() == targetPhrase) {
                TimerService.sendAction(this, TimerService.ACTION_START_ABORT_COOLDOWN)
            }
        }

        // Option B - Step 2: Confirm End Session after persistent 15-min cooldown reaches 00:00
        refs.btnConfirmAbortSession.setOnClickListener {
            if (latestState.isAbortUnlocked) {
                TimerService.sendAction(this, TimerService.ACTION_CONFIRM_ABORT_SESSION)
                dialog.dismiss()
            }
        }

        dialog.setOnDismissListener {
            cancelHoldChallenge()
            if (emergencyDialog === dialog) {
                emergencyDialog = null
                emergencyRefs = null
            }
            resetStandbyTimer()
        }

        emergencyDialog = dialog
        refreshEmergencyDialogIfOpen(latestState)
        dialog.show()
    }

    private fun cancelHoldChallenge() {
        isHoldingPass = false
        holdHandler.removeCallbacks(holdTickRunnable)
        emergencyRefs?.let { refs ->
            refs.pbHoldProgress.progress = 0
            refs.tvHoldCountdown.text = "${HOLD_PASS_DURATION_MS / 1000L}s"
        }
    }

    private fun generateMathChallenge(refs: EmergencyDialogRefs) {
        val a = Random.nextInt(14, 60)
        val b = Random.nextInt(6, 13)
        val c = Random.nextInt(11, 50)
        val product = a * b
        val useAdd = Random.nextBoolean()
        val result = if (useAdd) product + c else product - c
        val opSymbol = if (useAdd) "+" else "−"
        currentMathAnswer = result
        refs.tvMathEquation.text = "($a × $b) $opSymbol $c = ?"
        refs.etMathAnswer.text?.clear()
    }

    private fun refreshEmergencyDialogIfOpen(state: TimerUiState) {
        val dialog = emergencyDialog ?: return
        val refs = emergencyRefs ?: return
        if (!dialog.isShowing) return

        if (!state.isSessionActive) {
            dialog.dismiss()
            return
        }

        // Option A badge & challenge visibility
        when {
            state.isEmergencyPassActive -> {
                cancelHoldChallenge()
                refs.passChallengeContainer.visibility = View.GONE
                refs.tvPassStatusBadge.text = getString(
                    R.string.emergency_badge_active,
                    FocusConfig.formatDuration(state.emergencyPassRemainingMillis)
                )
                refs.tvPassStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.white))
            }
            state.emergencyPassUsedThisSession -> {
                cancelHoldChallenge()
                refs.passChallengeContainer.visibility = View.GONE
                refs.tvPassStatusBadge.setText(R.string.emergency_badge_used)
                refs.tvPassStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            }
            else -> {
                refs.passChallengeContainer.visibility = View.VISIBLE
                refs.tvPassStatusBadge.setText(R.string.emergency_badge_available)
                refs.tvPassStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        // Option B step 1 vs persistent cooldown step 2
        if (state.emergencyAbortEndTime > 0L) {
            refs.abortTypingStep.visibility = View.GONE
            refs.abortCooldownStep.visibility = View.VISIBLE
            refs.tvAbortCooldownTime.text = FocusConfig.formatDuration(state.emergencyAbortRemainingMillis)
            refs.btnConfirmAbortSession.isEnabled = state.isAbortUnlocked
            refs.btnConfirmAbortSession.alpha = if (state.isAbortUnlocked) 1f else 0.38f
        } else {
            refs.abortTypingStep.visibility = View.VISIBLE
            refs.abortCooldownStep.visibility = View.GONE
        }
    }

    // --- Monochrome Settings & Protection Control Panel ---

    private fun showSettingsPanel() {
        settingsDialog?.dismiss()
        standbyHandler.removeCallbacks(enterStandbyRunnable)

        val dialog = BottomSheetDialog(this, R.style.Theme_FocusStandby_Dialog)
        val view = layoutInflater.inflate(R.layout.dialog_settings_panel, null)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val bottomSheet = dialog.findViewById<FrameLayout>(
            com.google.android.material.R.id.design_bottom_sheet
        )
        bottomSheet?.setBackgroundColor(Color.TRANSPARENT)
        bottomSheet?.let { sheet ->
            BottomSheetBehavior.from(sheet).apply {
                skipCollapsed = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
        }

        val refs = SettingsPanelRefs(
            btnPlayPause = view.findViewById(R.id.btnSettingsPlayPause),
            statusAccessibility = view.findViewById(R.id.statusPermAccessibility),
            statusNotifications = view.findViewById(R.id.statusPermNotifications),
            statusDeviceAdmin = view.findViewById(R.id.statusPermDeviceAdmin),
            statusPostNotif = view.findViewById(R.id.statusPermPostNotif),
            switchAppLock = view.findViewById(R.id.switchAppLock),
            switchAdultBlock = view.findViewById(R.id.switchAdultBlock),
            switchUninstallProtect = view.findViewById(R.id.switchUninstallProtect)
        )
        settingsRefs = refs

        val thumbColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
            intArrayOf(Color.BLACK, Color.parseColor("#FF888888"))
        )
        val trackColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
            intArrayOf(Color.WHITE, Color.parseColor("#FF242424"))
        )
        listOf(refs.switchAppLock, refs.switchAdultBlock, refs.switchUninstallProtect).forEach { sw ->
            sw.thumbTintList = thumbColors
            sw.trackTintList = trackColors
        }

        view.findViewById<ImageButton>(R.id.btnCloseSettings).setOnClickListener {
            dialog.dismiss()
        }

        refs.btnPlayPause.setOnClickListener {
            dialog.dismiss()
            if (!latestState.isSessionActive) {
                TimerService.sendAction(this, TimerService.ACTION_START_SESSION)
            }
        }
        view.findViewById<TextView>(R.id.btnSettingsReset).setOnClickListener {
            TimerService.sendAction(this, TimerService.ACTION_STOPWATCH_RESET)
        }
        view.findViewById<TextView>(R.id.btnSettingsCustomize).setOnClickListener {
            dialog.dismiss()
            showSessionDurationPicker()
        }

        view.findViewById<View>(R.id.rowPermAccessibility).setOnClickListener {
            openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }
        view.findViewById<View>(R.id.rowPermNotifications).setOnClickListener {
            openSystemSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        view.findViewById<View>(R.id.rowPermDeviceAdmin).setOnClickListener {
            launchDeviceAdminPrompt()
        }
        view.findViewById<View>(R.id.rowPermPostNotif).setOnClickListener {
            requestPostNotificationPermission()
        }

        view.findViewById<View>(R.id.containerToggleAppLock).setOnClickListener {
            val next = !FocusConfig.isAppLockEnabled(this)
            FocusConfig.setAppLockEnabled(this, next)
            if (next) {
                FocusNotificationListener.sweepDisallowedNotifications()
                if (!FocusConfig.isAccessibilityServiceEnabled(this)) {
                    Toast.makeText(this, R.string.accessibility_required_toast, Toast.LENGTH_SHORT).show()
                }
            }
            refreshSettingsPanelIfOpen()
        }

        view.findViewById<View>(R.id.containerToggleAdultBlock).setOnClickListener {
            val next = !FocusConfig.isAdultBlockEnabled(this)
            FocusConfig.setAdultBlockEnabled(this, next)
            if (next && !FocusConfig.isAccessibilityServiceEnabled(this)) {
                Toast.makeText(this, R.string.accessibility_required_toast, Toast.LENGTH_SHORT).show()
            }
            refreshSettingsPanelIfOpen()
        }

        view.findViewById<View>(R.id.containerToggleUninstall).setOnClickListener {
            val currentlyOn = FocusConfig.isUninstallProtectionEnabled(this) &&
                FocusConfig.isDeviceAdminActive(this)
            if (!currentlyOn) {
                FocusConfig.setUninstallProtectionEnabled(this, true)
                if (!FocusConfig.isDeviceAdminActive(this)) {
                    launchDeviceAdminPrompt()
                } else {
                    Toast.makeText(this, R.string.admin_enabled_toast, Toast.LENGTH_SHORT).show()
                }
            } else {
                FocusConfig.setUninstallProtectionEnabled(this, false)
                removeDeviceAdminIfActive()
                Toast.makeText(this, R.string.admin_disabled_toast, Toast.LENGTH_SHORT).show()
            }
            refreshSettingsPanelIfOpen()
        }

        dialog.setOnDismissListener {
            if (settingsDialog === dialog) {
                settingsDialog = null
                settingsRefs = null
            }
            resetStandbyTimer()
        }

        settingsDialog = dialog
        refreshSettingsPanelIfOpen()
        dialog.show()
    }

    private fun refreshSettingsPanelIfOpen() {
        val refs = settingsRefs ?: return
        refreshSettingsPanelTimerButton()

        val accOn = FocusConfig.isAccessibilityServiceEnabled(this)
        val notifOn = FocusConfig.isNotificationListenerEnabled(this)
        val adminOn = FocusConfig.isDeviceAdminActive(this)
        val postNotifOn = FocusConfig.hasPostNotificationsPermission(this)

        setStatusText(refs.statusAccessibility, accOn)
        setStatusText(refs.statusNotifications, notifOn)
        setStatusText(refs.statusDeviceAdmin, adminOn)
        setStatusText(refs.statusPostNotif, postNotifOn)

        refs.switchAppLock.isChecked = FocusConfig.isAppLockEnabled(this)
        refs.switchAdultBlock.isChecked = FocusConfig.isAdultBlockEnabled(this)
        refs.switchUninstallProtect.isChecked =
            FocusConfig.isUninstallProtectionEnabled(this) && adminOn
    }

    private fun refreshSettingsPanelTimerButton() {
        val btn = settingsRefs?.btnPlayPause ?: return
        btn.setText(if (latestState.isSessionActive) R.string.action_pause else R.string.action_start)
    }

    private fun setStatusText(view: TextView, enabled: Boolean) {
        view.setText(if (enabled) R.string.perm_status_on else R.string.perm_status_off)
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) R.color.white else R.color.text_secondary
            )
        )
    }

    private fun launchDeviceAdminPrompt() {
        val component = ComponentName(this, MyDeviceAdminReceiver::class.java)
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                getString(R.string.device_admin_prompt_explanation)
            )
        }
        try {
            deviceAdminLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.settings_open_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeDeviceAdminIfActive() {
        val dpm = getSystemService(DevicePolicyManager::class.java) ?: return
        val component = ComponentName(this, MyDeviceAdminReceiver::class.java)
        if (dpm.isAdminActive(component)) {
            try {
                dpm.removeActiveAdmin(component)
            } catch (_: SecurityException) {
                // Ignored if system refuses
            }
        }
    }

    private fun openSystemSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.settings_open_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestPostNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (FocusConfig.hasPostNotificationsPermission(this)) {
                openAppNotificationSettings()
            } else {
                postNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            openAppNotificationSettings()
        }
    }

    private fun openAppNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(fallback)
        }
    }

    // --- Liquid-Glass 3-App Study Dock (Monochrome White Icons) ---

    private fun refreshDockSlots() {
        val pm = packageManager
        val monoFilter = createMonochromeWhiteFilter()

        dockSlots.forEachIndexed { index, views ->
            val pkg = FocusConfig.getDockSlot(this, index)
            if (pkg == null) {
                views.icon.colorFilter = null
                views.icon.setImageResource(R.drawable.ic_add)
                views.icon.setColorFilter(Color.WHITE)
                views.icon.alpha = 0.72f
                views.container.contentDescription = getString(R.string.dock_slot_empty_cd, index + 1)
                return@forEachIndexed
            }

            try {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                val appName = pm.getApplicationLabel(appInfo).toString()
                val appIcon = pm.getApplicationIcon(appInfo).mutate()
                views.icon.clearColorFilter()
                views.icon.setImageDrawable(appIcon)
                views.icon.colorFilter = monoFilter
                views.icon.alpha = 0.96f
                views.container.contentDescription = getString(R.string.dock_slot_filled_cd, appName)
            } catch (_: PackageManager.NameNotFoundException) {
                FocusConfig.clearDockSlot(this, index)
                views.icon.colorFilter = null
                views.icon.setImageResource(R.drawable.ic_add)
                views.icon.setColorFilter(Color.WHITE)
                views.icon.alpha = 0.72f
                views.container.contentDescription = getString(R.string.dock_slot_empty_cd, index + 1)
            }
        }
    }

    private fun createMonochromeWhiteFilter(): ColorMatrixColorFilter {
        val desaturate = ColorMatrix().apply { setSaturation(0f) }
        val liftContrast = ColorMatrix(
            floatArrayOf(
                1.18f, 0f, 0f, 0f, 24f,
                0f, 1.18f, 0f, 0f, 24f,
                0f, 0f, 1.18f, 0f, 24f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        desaturate.postConcat(liftContrast)
        return ColorMatrixColorFilter(desaturate)
    }

    private fun launchDockApp(slotIndex: Int, packageName: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            FocusConfig.clearDockSlot(this, slotIndex)
            refreshDockSlots()
            Toast.makeText(this, R.string.dock_app_missing_toast, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launchIntent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.dock_launch_failed_toast, Toast.LENGTH_SHORT).show()
        }
    }

    // --- Searchable App Picker Dialog ---

    private fun showAppPickerDialog(slotIndex: Int) {
        activeDialog?.dismiss()
        standbyHandler.removeCallbacks(enterStandbyRunnable)

        val dialog = Dialog(this, R.style.Theme_FocusStandby_Dialog)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = layoutInflater.inflate(R.layout.dialog_app_picker, null)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        val tvSubtitle = view.findViewById<TextView>(R.id.tvPickerSubtitle)
        val btnClose = view.findViewById<ImageButton>(R.id.btnPickerClose)
        val btnCancel = view.findViewById<TextView>(R.id.btnCancelPicker)
        val btnClearSlot = view.findViewById<TextView>(R.id.btnClearSlot)
        val etSearch = view.findViewById<EditText>(R.id.etSearchApps)
        val btnClearSearch = view.findViewById<ImageButton>(R.id.btnClearSearch)
        val rvApps = view.findViewById<RecyclerView>(R.id.rvApps)
        val pbLoading = view.findViewById<ProgressBar>(R.id.pbLoadingApps)
        val tvEmpty = view.findViewById<TextView>(R.id.tvEmptyApps)

        tvSubtitle.text = getString(R.string.picker_subtitle, slotIndex + 1)

        val existingPkg = FocusConfig.getDockSlot(this, slotIndex)
        btnClearSlot.visibility = if (existingPkg != null) View.VISIBLE else View.GONE
        btnClearSlot.setOnClickListener {
            FocusConfig.clearDockSlot(this, slotIndex)
            refreshDockSlots()
            dialog.dismiss()
        }

        val closeAction = View.OnClickListener { dialog.dismiss() }
        btnClose.setOnClickListener(closeAction)
        btnCancel.setOnClickListener(closeAction)

        var allApps: List<LaunchableApp> = emptyList()
        val adapter = AppPickerAdapter { selected ->
            FocusConfig.setDockSlot(this, slotIndex, selected.packageName)
            refreshDockSlots()
            dialog.dismiss()
        }

        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        fun applyFilter(rawQuery: String) {
            val query = rawQuery.trim().lowercase(Locale.ROOT)
            val filtered = if (query.isEmpty()) {
                allApps
            } else {
                allApps.filter { app ->
                    app.label.lowercase(Locale.ROOT).contains(query) ||
                        app.packageName.lowercase(Locale.ROOT).contains(query)
                }
            }
            adapter.submitList(filtered)
            tvEmpty.visibility = if (filtered.isEmpty() && pbLoading.visibility != View.VISIBLE) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                btnClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                applyFilter(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnClearSearch.setOnClickListener { etSearch.text?.clear() }

        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            resetStandbyTimer()
        }

        activeDialog = dialog
        dialog.show()

        pbLoading.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        lifecycleScope.launch {
            val loadedApps = withContext(Dispatchers.IO) { queryLaunchableApps() }
            if (!dialog.isShowing) return@launch
            pbLoading.visibility = View.GONE
            allApps = loadedApps
            applyFilter(etSearch.text?.toString().orEmpty())
        }
    }

    private fun queryLaunchableApps(): List<LaunchableApp> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val seenPackages = mutableSetOf<String>()
        val items = mutableListOf<LaunchableApp>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == packageName || !seenPackages.add(pkg)) continue
            val label = info.loadLabel(pm).toString().ifBlank { pkg }
            val icon = info.loadIcon(pm)
            items.add(LaunchableApp(label = label, packageName = pkg, icon = icon))
        }
        items.sortBy { it.label.lowercase(Locale.ROOT) }
        return items
    }

    // --- Inner Data & Adapter Classes ---

    private data class BlockBody(
        val view: View,
        var x: Float = 0f,
        var y: Float = 0f,
        var width: Float = 0f,
        var height: Float = 0f,
        var vx: Float,
        var vy: Float,
        val cruiseSpeed: Float,
        var isDragging: Boolean = false
    ) {
        fun centerX(): Float = x + width * 0.5f
        fun centerY(): Float = y + height * 0.5f
        fun syncView() {
            view.x = x
            view.y = y
        }
    }

    private data class DockSlotViews(
        val container: FrameLayout,
        val icon: ImageView
    )

    private data class SettingsPanelRefs(
        val btnPlayPause: TextView,
        val statusAccessibility: TextView,
        val statusNotifications: TextView,
        val statusDeviceAdmin: TextView,
        val statusPostNotif: TextView,
        val switchAppLock: MaterialSwitch,
        val switchAdultBlock: MaterialSwitch,
        val switchUninstallProtect: MaterialSwitch
    )

    private data class EmergencyDialogRefs(
        val tvPassStatusBadge: TextView,
        val passChallengeContainer: View,
        val tabHoldChallenge: TextView,
        val tabMathChallenge: TextView,
        val panelHoldChallenge: View,
        val btnHoldPass: FrameLayout,
        val pbHoldProgress: ProgressBar,
        val tvHoldCountdown: TextView,
        val panelMathChallenge: View,
        val tvMathEquation: TextView,
        val etMathAnswer: EditText,
        val btnMathSubmit: TextView,
        val tvMathError: TextView,
        val abortTypingStep: View,
        val etTypingPhrase: EditText,
        val tvTypingError: TextView,
        val btnStartAbortCooldown: TextView,
        val abortCooldownStep: View,
        val tvAbortCooldownTime: TextView,
        val btnConfirmAbortSession: TextView
    )

    private data class LaunchableApp(
        val label: String,
        val packageName: String,
        val icon: Drawable
    )

    private class AppPickerAdapter(
        private val onAppSelected: (LaunchableApp) -> Unit
    ) : RecyclerView.Adapter<AppPickerAdapter.AppViewHolder>() {

        private var items: List<LaunchableApp> = emptyList()

        fun submitList(newItems: List<LaunchableApp>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_app_picker, parent, false)
            return AppViewHolder(view)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivIcon: ImageView = itemView.findViewById(R.id.ivAppIcon)
            private val tvName: TextView = itemView.findViewById(R.id.tvAppName)
            private val tvPackage: TextView = itemView.findViewById(R.id.tvPackageName)

            fun bind(app: LaunchableApp) {
                ivIcon.setImageDrawable(app.icon)
                tvName.text = app.label
                tvPackage.text = app.packageName
                itemView.setOnClickListener { onAppSelected(app) }
            }
        }
    }

    companion object {
        private const val STANDBY_DELAY_MS = 5_000L
        private const val STANDBY_FADE_MS = 450L
        private const val WAKE_FADE_MS = 220L
        private const val STANDBY_BLOCK_ALPHA = 0.56f
        private const val MAX_FLING_SPEED_DP_S = 360f
        private const val HOLD_PASS_DURATION_MS = 15_000L
        private const val HOLD_TICK_MS = 50L
        private const val MAX_PASTE_BURST_CHARS = 3
    }
}
