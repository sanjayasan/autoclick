package com.auto.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AutoClickAccessibilityService : AccessibilityService() {

    private enum class TargetState {
        NONE,
        EDITING,
        LOCKED
    }

    private enum class RunPhase {
        IDLE,
        ARMED,
        RUNNING
    }

    private var windowManager: WindowManager? = null
    private var serviceScope: CoroutineScope? = null
    private val ntpClient = NtpTimeClient()
    private val networkProbe = NetworkProbe()

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var isOverlayFocusable = false
    private var isCollapsed = false
    private var isToolsExpanded = false
    private var pendingFocusClear: Runnable? = null
    private var copyFeedbackReset: Runnable? = null
    private var lastAccessibilityEventMs = 0L

    private var lastInspectorReadout: String? = null
    private var lastProbeResult: NetworkProbeResult? = null
    private var isProbing = false
    private var baseTargetTime: LocalTime? = null
    private var isUpdatingTimeFieldsProgrammatically = false

    private var crosshairView: CrosshairView? = null
    private var crosshairParams: WindowManager.LayoutParams? = null
    private var targetState = TargetState.NONE
    private var hasTargetCoordinates = false
    private var targetRawX = 0f
    private var targetRawY = 0f

    private var clickMode = ClickMode.REPEAT
    private var activeRunMode = ClickMode.REPEAT
    private var runPhase = RunPhase.IDLE
    private var armedTarget: ResolvedTarget? = null
    private val runGeneration = AtomicInteger(0)
    private val tapsDispatched = AtomicInteger(0)
    private val gestureInFlight = AtomicBoolean(false)
    private var lastStatusMessage: String? = null
    private var lastStatusIsError = false
    private var lastHelperRefreshSecond = Long.MIN_VALUE

    private var clockTickerJob: Job? = null
    private var syncObserveJob: Job? = null
    private var syncJob: Job? = null
    private var probeJob: Job? = null
    private var runJob: Job? = null

    // Overlay view references
    private var collapsedPill: View? = null
    private var collapsedStatusDot: View? = null
    private var collapsedClockText: MaterialTextView? = null
    private var collapsedStateLabel: MaterialTextView? = null
    private var collapsedActionButton: ImageButton? = null
    private var collapsedExpandButton: ImageButton? = null

    private var expandedContainer: View? = null
    private var overlayHeader: View? = null
    private var overlayCollapseButton: ImageButton? = null
    private var overlayCloseButton: ImageButton? = null
    private var clockReadoutText: MaterialTextView? = null
    private var syncStatusDot: View? = null
    private var syncStatusText: MaterialTextView? = null
    private var syncButton: MaterialButton? = null
    private var timezoneBadge: MaterialTextView? = null
    private var targetHourInput: EditText? = null
    private var targetMinuteInput: EditText? = null
    private var targetSecondInput: EditText? = null
    private var targetMillisInput: EditText? = null
    private var targetTimeHelperText: MaterialTextView? = null
    private var clickModeToggle: MaterialButtonToggleGroup? = null
    private var modeSingleButton: MaterialButton? = null
    private var modeRepeatButton: MaterialButton? = null
    private var repeatOptionsRow: View? = null
    private var intervalInput: EditText? = null
    private var durationInput: EditText? = null
    private var targetCoordText: MaterialTextView? = null
    private var setTargetButton: MaterialButton? = null
    private var toolsToggleRow: View? = null
    private var toolsToggleText: MaterialTextView? = null
    private var toolsDrawer: View? = null
    private var inspectTargetButton: MaterialButton? = null
    private var copyInspectorButton: MaterialButton? = null
    private var inspectorReadoutText: MaterialTextView? = null
    private var probeUrlInput: EditText? = null
    private var probeButton: MaterialButton? = null
    private var probeReadoutText: MaterialTextView? = null
    private var probeApplyStatusText: MaterialTextView? = null
    private var applyLeadButton: MaterialButton? = null
    private var runStatusText: MaterialTextView? = null
    private var startStopButton: MaterialButton? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        serviceScope?.cancel()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        activeService = this
        _isServiceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastAccessibilityEventMs < ACCESSIBILITY_EVENT_THROTTLE_MS) {
            return
        }
        lastAccessibilityEventMs = nowMs
        // Lightweight throttle hook for window state/content events; node inspection runs on demand.
    }

    override fun onInterrupt() {
        stopRun(interrupted = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detachService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detachService()
        super.onDestroy()
    }

    private fun detachService() {
        hideOverlay()
        syncJob?.cancel()
        syncJob = null
        probeJob?.cancel()
        probeJob = null
        serviceScope?.cancel()
        serviceScope = null
        if (activeService === this) {
            activeService = null
        }
        _isServiceConnected.value = false
        windowManager = null
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun showOverlay(): Boolean {
        if (overlayView != null) {
            _isOverlayVisible.value = true
            return true
        }
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)?.also {
            windowManager = it
        } ?: return false
        val scope = serviceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            serviceScope = it
        }

        val themedContext = ContextThemeWrapper(this, R.style.Theme_AutoClick)
        val view = LayoutInflater.from(themedContext)
            .inflate(R.layout.overlay_panel, null, false)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(INITIAL_X_DP)
            y = dpToPx(INITIAL_Y_DP)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }

        bindOverlayViews(view)
        installOverlayInteractions(view, wm, params)

        val added = runCatching {
            wm.addView(view, params)
        }.isSuccess

        if (!added) {
            clearOverlayViewRefs()
            return false
        }

        overlayView = view
        overlayParams = params
        isOverlayFocusable = false
        isCollapsed = false
        isToolsExpanded = false
        lastInspectorReadout = null
        lastProbeResult = null
        isProbing = false
        baseTargetTime = null
        lastHelperRefreshSecond = Long.MIN_VALUE
        _isOverlayVisible.value = true

        updateTimezoneBadge()
        applyCollapsedState()
        applyToolsExpandedState()
        applyClickModeUi()
        updateSyncUi(ntpClient.state.value)
        updateTargetUi()
        updateRunUi()
        updateToolsUi()
        updateTargetTimeHelper(force = true)

        syncObserveJob?.cancel()
        syncObserveJob = scope.launch {
            ntpClient.state.collect { state ->
                updateSyncUi(state)
                if (state.status == NtpSyncStatus.SYNCED) {
                    maybePrefillDefaultTargetTime()
                    updateTimezoneBadge()
                    updateTargetTimeHelper(force = true)
                }
            }
        }

        startClockTicker(scope)

        if (ntpClient.state.value.status == NtpSyncStatus.IDLE) {
            triggerSync()
        }

        view.post { clampOverlayToScreen() }
        return true
    }

    private fun hideOverlay() {
        stopRun(interrupted = false, silent = true)
        clearInputFocusAndRestoreFlags()

        clockTickerJob?.cancel()
        clockTickerJob = null
        syncObserveJob?.cancel()
        syncObserveJob = null
        probeJob?.cancel()
        probeJob = null
        isProbing = false
        baseTargetTime = null
        pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
        pendingFocusClear = null
        copyFeedbackReset?.let { mainHandler.removeCallbacks(it) }
        copyFeedbackReset = null

        removeCrosshair()

        val view = overlayView
        val wm = windowManager
        if (view != null && wm != null) {
            runCatching { wm.removeView(view) }
        }
        overlayView = null
        overlayParams = null
        isOverlayFocusable = false
        clearOverlayViewRefs()
        _isOverlayVisible.value = false
    }

    private fun bindOverlayViews(root: View) {
        collapsedPill = root.findViewById(R.id.collapsedPill)
        collapsedStatusDot = root.findViewById(R.id.collapsedStatusDot)
        collapsedClockText = root.findViewById(R.id.collapsedClockText)
        collapsedStateLabel = root.findViewById(R.id.collapsedStateLabel)
        collapsedActionButton = root.findViewById(R.id.collapsedActionButton)
        collapsedExpandButton = root.findViewById(R.id.collapsedExpandButton)

        expandedContainer = root.findViewById(R.id.expandedContainer)
        overlayHeader = root.findViewById(R.id.overlayHeader)
        overlayCollapseButton = root.findViewById(R.id.overlayCollapseButton)
        overlayCloseButton = root.findViewById(R.id.overlayCloseButton)
        clockReadoutText = root.findViewById(R.id.clockReadoutText)
        syncStatusDot = root.findViewById(R.id.syncStatusDot)
        syncStatusText = root.findViewById(R.id.syncStatusText)
        syncButton = root.findViewById(R.id.syncButton)
        timezoneBadge = root.findViewById(R.id.timezoneBadge)
        targetHourInput = root.findViewById(R.id.targetHourInput)
        targetMinuteInput = root.findViewById(R.id.targetMinuteInput)
        targetSecondInput = root.findViewById(R.id.targetSecondInput)
        targetMillisInput = root.findViewById(R.id.targetMillisInput)
        targetTimeHelperText = root.findViewById(R.id.targetTimeHelperText)
        clickModeToggle = root.findViewById(R.id.clickModeToggle)
        modeSingleButton = root.findViewById(R.id.modeSingleButton)
        modeRepeatButton = root.findViewById(R.id.modeRepeatButton)
        repeatOptionsRow = root.findViewById(R.id.repeatOptionsRow)
        intervalInput = root.findViewById(R.id.intervalInput)
        durationInput = root.findViewById(R.id.durationInput)
        targetCoordText = root.findViewById(R.id.targetCoordText)
        setTargetButton = root.findViewById(R.id.setTargetButton)
        toolsToggleRow = root.findViewById(R.id.toolsToggleRow)
        toolsToggleText = root.findViewById(R.id.toolsToggleText)
        toolsDrawer = root.findViewById(R.id.toolsDrawer)
        inspectTargetButton = root.findViewById(R.id.inspectTargetButton)
        copyInspectorButton = root.findViewById(R.id.copyInspectorButton)
        inspectorReadoutText = root.findViewById(R.id.inspectorReadoutText)
        probeUrlInput = root.findViewById(R.id.probeUrlInput)
        probeButton = root.findViewById(R.id.probeButton)
        probeReadoutText = root.findViewById(R.id.probeReadoutText)
        probeApplyStatusText = root.findViewById(R.id.probeApplyStatusText)
        applyLeadButton = root.findViewById(R.id.applyLeadButton)
        runStatusText = root.findViewById(R.id.runStatusText)
        startStopButton = root.findViewById(R.id.startStopButton)
    }

    private fun clearOverlayViewRefs() {
        collapsedPill = null
        collapsedStatusDot = null
        collapsedClockText = null
        collapsedStateLabel = null
        collapsedActionButton = null
        collapsedExpandButton = null

        expandedContainer = null
        overlayHeader = null
        overlayCollapseButton = null
        overlayCloseButton = null
        clockReadoutText = null
        syncStatusDot = null
        syncStatusText = null
        syncButton = null
        timezoneBadge = null
        targetHourInput = null
        targetMinuteInput = null
        targetSecondInput = null
        targetMillisInput = null
        targetTimeHelperText = null
        clickModeToggle = null
        modeSingleButton = null
        modeRepeatButton = null
        repeatOptionsRow = null
        intervalInput = null
        durationInput = null
        targetCoordText = null
        setTargetButton = null
        toolsToggleRow = null
        toolsToggleText = null
        toolsDrawer = null
        inspectTargetButton = null
        copyInspectorButton = null
        inspectorReadoutText = null
        probeUrlInput = null
        probeButton = null
        probeReadoutText = null
        probeApplyStatusText = null
        applyLeadButton = null
        runStatusText = null
        startStopButton = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installOverlayInteractions(
        root: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        // When FLAG_WATCH_OUTSIDE_TOUCH is active during text editing, tapping outside
        // dismisses focus and restores FLAG_NOT_FOCUSABLE without blocking underlying apps.
        root.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && isOverlayFocusable) {
                clearInputFocusAndRestoreFlags()
            }
            false
        }

        overlayHeader?.let { header ->
            installOverlayDragListener(header, root, wm, params) {
                clearInputFocusAndRestoreFlags()
            }
        }

        collapsedPill?.let { pill ->
            installOverlayDragListener(pill, root, wm, params) {
                setCollapsed(false)
            }
        }

        collapsedExpandButton?.setOnClickListener {
            setCollapsed(false)
        }

        collapsedActionButton?.setOnClickListener {
            if (runPhase == RunPhase.IDLE) {
                startRun()
            } else {
                stopRun(interrupted = false)
            }
        }

        overlayCollapseButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            setCollapsed(true)
        }

        overlayCloseButton?.setOnClickListener {
            hideOverlay()
        }

        syncButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            triggerSync()
        }

        setTargetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            when (targetState) {
                TargetState.EDITING -> lockCrosshair()
                TargetState.NONE, TargetState.LOCKED -> showOrEditCrosshair()
            }
        }

        toolsToggleRow?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            setToolsExpanded(!isToolsExpanded)
        }

        inspectTargetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            inspectTargetNode()
        }

        copyInspectorButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            copyInspectorReadout()
        }

        probeButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            triggerNetworkProbe()
        }

        applyLeadButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            applyProbeLeadTime()
        }

        startStopButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase == RunPhase.IDLE) {
                startRun()
            } else {
                stopRun(interrupted = false)
            }
        }

        clickModeToggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selectedMode = if (checkedId == R.id.modeSingleButton) {
                ClickMode.SINGLE
            } else {
                ClickMode.REPEAT
            }
            if (selectedMode != clickMode) {
                clearInputFocusAndRestoreFlags()
                clickMode = selectedMode
                applyClickModeUi()
                overlayView?.post { clampOverlayToScreen() }
            }
        }

        targetHourInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetMinuteInput, padDigits = 2, maxVal = 23)
            input.doAfterTextChanged {
                if (!isUpdatingTimeFieldsProgrammatically) baseTargetTime = null
                updateTargetTimeHelper(force = true)
            }
        }
        targetMinuteInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetSecondInput, padDigits = 2, maxVal = 59)
            input.doAfterTextChanged {
                if (!isUpdatingTimeFieldsProgrammatically) baseTargetTime = null
                updateTargetTimeHelper(force = true)
            }
        }
        targetSecondInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetMillisInput, padDigits = 2, maxVal = 59)
            input.doAfterTextChanged {
                if (!isUpdatingTimeFieldsProgrammatically) baseTargetTime = null
                updateTargetTimeHelper(force = true)
            }
        }
        targetMillisInput?.let { input ->
            installInputFocusHandling(input, nextInput = null, padDigits = 3, maxVal = 999)
            input.doAfterTextChanged {
                if (!isUpdatingTimeFieldsProgrammatically) baseTargetTime = null
                updateTargetTimeHelper(force = true)
            }
        }
        intervalInput?.let { installInputFocusHandling(it) }
        durationInput?.let { installInputFocusHandling(it) }
        probeUrlInput?.let { installInputFocusHandling(it) }
    }

    private fun allInputs(): List<EditText> = listOfNotNull(
        targetHourInput,
        targetMinuteInput,
        targetSecondInput,
        targetMillisInput,
        intervalInput,
        durationInput,
        probeUrlInput
    )

    private fun parseTargetTimeFromFields(): LocalTime? {
        return ClickSchedule.parseTargetTimeParts(
            hourRaw = targetHourInput?.text?.toString().orEmpty(),
            minuteRaw = targetMinuteInput?.text?.toString().orEmpty(),
            secondRaw = targetSecondInput?.text?.toString().orEmpty(),
            millisRaw = targetMillisInput?.text?.toString().orEmpty()
        )
    }

    private fun padTimeField(input: EditText, padDigits: Int, maxVal: Int) {
        val raw = input.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) return
        val value = raw.toIntOrNull() ?: return
        if (value !in 0..maxVal) return
        val padded = String.format(Locale.US, "%0${padDigits}d", value)
        if (raw != padded) {
            isUpdatingTimeFieldsProgrammatically = true
            try {
                input.setText(padded)
            } finally {
                isUpdatingTimeFieldsProgrammatically = false
            }
        }
    }

    private fun setTargetTimeFields(time: LocalTime) {
        val parts = ClickSchedule.toTargetTimeParts(time)
        isUpdatingTimeFieldsProgrammatically = true
        try {
            targetHourInput?.setText(parts.hour)
            targetMinuteInput?.setText(parts.minute)
            targetSecondInput?.setText(parts.second)
            targetMillisInput?.setText(parts.millis)
        } finally {
            isUpdatingTimeFieldsProgrammatically = false
        }
        updateTargetTimeHelper(force = true)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installInputFocusHandling(
        input: EditText,
        nextInput: EditText? = null,
        padDigits: Int? = null,
        maxVal: Int? = null
    ) {
        input.setSelectAllOnFocus(true)
        var shouldSelectAllOnTap = false

        input.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
                    pendingFocusClear = null
                    shouldSelectAllOnTap = !v.hasFocus()
                    setOverlayFocusable(true)
                    v.post {
                        if (overlayView != null && isOverlayFocusable) {
                            v.requestFocus()
                            showSoftKeyboard(v)
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (shouldSelectAllOnTap) {
                        shouldSelectAllOnTap = false
                        v.post {
                            if (overlayView != null && input.hasFocus()) {
                                input.selectAll()
                            }
                        }
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    shouldSelectAllOnTap = false
                }
            }
            false
        }

        input.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
                pendingFocusClear = null
                setOverlayFocusable(true)
                input.post {
                    if (overlayView != null && input.hasFocus()) {
                        input.selectAll()
                    }
                }
            } else {
                if (padDigits != null && maxVal != null) {
                    padTimeField(input, padDigits, maxVal)
                }
                scheduleFocusCheck()
            }
        }

        input.setOnEditorActionListener { _, actionId, _ ->
            when (actionId) {
                EditorInfo.IME_ACTION_NEXT -> {
                    if (nextInput != null) {
                        pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
                        pendingFocusClear = null
                        setOverlayFocusable(true)
                        nextInput.requestFocus()
                        nextInput.post {
                            if (overlayView != null && nextInput.hasFocus()) {
                                nextInput.selectAll()
                                showSoftKeyboard(nextInput)
                            }
                        }
                        true
                    } else {
                        clearInputFocusAndRestoreFlags()
                        true
                    }
                }

                EditorInfo.IME_ACTION_DONE -> {
                    clearInputFocusAndRestoreFlags()
                    true
                }

                else -> false
            }
        }

        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                clearInputFocusAndRestoreFlags()
                true
            } else {
                false
            }
        }
    }

    private fun scheduleFocusCheck() {
        pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
        val check = Runnable {
            pendingFocusClear = null
            if (allInputs().none { it.hasFocus() }) {
                clearInputFocusAndRestoreFlags()
            }
        }
        pendingFocusClear = check
        mainHandler.post(check)
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val wm = windowManager ?: return
        if (isOverlayFocusable == focusable) return

        isOverlayFocusable = focusable
        params.flags = if (focusable) {
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            (params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv() and
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
        }
        params.softInputMode = if (focusable) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun clearInputFocusAndRestoreFlags() {
        pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
        pendingFocusClear = null

        val inputs = allInputs()
        val focusedView = inputs.firstOrNull { it.hasFocus() } ?: overlayView

        inputs.forEach { it.clearFocus() }

        focusedView?.let { hideSoftKeyboard(it) }
        setOverlayFocusable(false)
    }

    private fun showSoftKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard(view: View) {
        val token = view.windowToken ?: return
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun setCollapsed(collapsed: Boolean) {
        if (isCollapsed == collapsed) return
        if (collapsed) {
            clearInputFocusAndRestoreFlags()
        }
        isCollapsed = collapsed
        applyCollapsedState()
        overlayView?.post { clampOverlayToScreen() }
    }

    private fun applyCollapsedState() {
        collapsedPill?.visibility = if (isCollapsed) View.VISIBLE else View.GONE
        expandedContainer?.visibility = if (isCollapsed) View.GONE else View.VISIBLE
    }

    private fun clampOverlayToScreen() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val wm = windowManager ?: return
        val metrics = resources.displayMetrics
        val maxX = (metrics.widthPixels - view.width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - view.height).coerceAtLeast(0)
        val clampedX = params.x.coerceIn(0, maxX)
        val clampedY = params.y.coerceIn(0, maxY)
        if (clampedX != params.x || clampedY != params.y) {
            params.x = clampedX
            params.y = clampedY
            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installOverlayDragListener(
        dragHandle: View,
        moveTarget: View,
        wm: WindowManager,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        dragHandle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        clearInputFocusAndRestoreFlags()
                    }
                    if (isDragging) {
                        val metrics = resources.displayMetrics
                        val maxX = (metrics.widthPixels - moveTarget.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - moveTarget.height).coerceAtLeast(0)
                        params.x = (initialX + dx.roundToInt()).coerceIn(0, maxX)
                        params.y = (initialY + dy.roundToInt()).coerceIn(0, maxY)
                        if (overlayView === moveTarget) {
                            runCatching { wm.updateViewLayout(moveTarget, params) }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        v.performClick()
                        onTap?.invoke()
                    }
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }

                else -> false
            }
        }
    }

    // ---- Crosshair target marker ----

    @SuppressLint("ClickableViewAccessibility")
    private fun showOrEditCrosshair() {
        val wm = windowManager ?: return
        val sizePx = dpToPx(CROSSHAIR_SIZE_DP)
        val halfSize = sizePx / 2
        val (screenW, screenH) = getRealScreenSize()

        val initialCenterX = if (hasTargetCoordinates) targetRawX else (screenW / 2f)
        val initialCenterY = if (hasTargetCoordinates) targetRawY else (screenH / 2f)
        val targetX = (initialCenterX - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenW - halfSize).coerceAtLeast(-halfSize))
        val targetY = (initialCenterY - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenH - halfSize).coerceAtLeast(-halfSize))

        val existingView = crosshairView
        val existingParams = crosshairParams
        if (existingView != null && existingParams != null) {
            existingParams.flags = CROSSHAIR_EDITING_FLAGS
            existingParams.x = targetX
            existingParams.y = targetY
            existingView.mode = CrosshairView.Mode.EDITING
            runCatching { wm.updateViewLayout(existingView, existingParams) }
        } else {
            val view = CrosshairView(this)
            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                CROSSHAIR_EDITING_FLAGS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = targetX
                y = targetY
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            installCrosshairTouchListener(view, wm, params)
            val added = runCatching { wm.addView(view, params) }.isSuccess
            if (!added) return
            crosshairView = view
            crosshairParams = params
            view.mode = CrosshairView.Mode.EDITING
        }

        targetState = TargetState.EDITING
        hasTargetCoordinates = true
        targetRawX = initialCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        targetRawY = initialCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        updateTargetUi()

        crosshairView?.post {
            syncCrosshairCenterFromScreen()
            updateTargetUi()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installCrosshairTouchListener(
        view: CrosshairView,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        view.setOnTouchListener { v, event ->
            if (targetState != TargetState.EDITING) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (screenW, screenH) = getRealScreenSize()
                        val halfW = v.width / 2
                        val halfH = v.height / 2
                        params.x = (initialX + dx.roundToInt())
                            .coerceIn(-halfW, (screenW - halfW).coerceAtLeast(-halfW))
                        params.y = (initialY + dy.roundToInt())
                            .coerceIn(-halfH, (screenH - halfH).coerceAtLeast(-halfH))
                        if (crosshairView === v) {
                            runCatching { wm.updateViewLayout(v, params) }
                            syncCrosshairCenterFromScreen()
                            updateTargetUi()
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        syncCrosshairCenterFromScreen()
                        updateTargetUi()
                    } else {
                        v.performClick()
                        lockCrosshair()
                    }
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun lockCrosshair() {
        val view = crosshairView ?: return
        syncCrosshairCenterFromScreen()
        hasTargetCoordinates = true
        targetState = TargetState.LOCKED
        view.mode = CrosshairView.Mode.LOCKED
        setCrosshairPassThrough(true)
        updateTargetUi()
    }

    private fun setCrosshairPassThrough(passThrough: Boolean) {
        val view = crosshairView ?: return
        val params = crosshairParams ?: return
        val wm = windowManager ?: return
        params.flags = if (passThrough) CROSSHAIR_PASSTHROUGH_FLAGS else CROSSHAIR_EDITING_FLAGS
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun syncCrosshairCenterFromScreen() {
        val view = crosshairView ?: return
        val params = crosshairParams ?: return
        val (screenW, screenH) = getRealScreenSize()
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height
        val rawCenterX = loc[0] + (width / 2f)
        val rawCenterY = loc[1] + (height / 2f)
        targetRawX = rawCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        targetRawY = rawCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
    }

    private fun removeCrosshair() {
        val view = crosshairView
        val wm = windowManager
        if (view != null && wm != null) {
            runCatching { wm.removeView(view) }
        }
        crosshairView = null
        crosshairParams = null
        targetState = TargetState.NONE
        hasTargetCoordinates = false
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = windowManager ?: return resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val point = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(point)
            point.x to point.y
        }
    }

    // ---- SNTP clock & live ticker ----

    private fun triggerSync() {
        val scope = serviceScope ?: return
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            try {
                ntpClient.sync()
            } finally {
                syncJob = null
            }
        }
    }

    private fun startClockTicker(scope: CoroutineScope) {
        clockTickerJob?.cancel()
        clockTickerJob = scope.launch {
            while (isActive && overlayView != null) {
                val nowInternetMs = ntpClient.currentInternetTimeMs()
                val formatted = if (nowInternetMs != null) {
                    ClickSchedule.formatClockTime(nowInternetMs)
                } else {
                    getString(R.string.overlay_clock_unsynced)
                }
                clockReadoutText?.text = formatted
                collapsedClockText?.text = formatted

                updateTargetTimeHelper(force = false)
                if (runPhase != RunPhase.IDLE) {
                    updateRunStatusLine(nowInternetMs)
                }
                delay(CLOCK_TICK_INTERVAL_MS)
            }
        }
    }

    private fun maybePrefillDefaultTargetTime() {
        val hour = targetHourInput ?: return
        val minute = targetMinuteInput ?: return
        val second = targetSecondInput ?: return
        val millis = targetMillisInput ?: return
        val hasAnyInput = !hour.text.isNullOrBlank() ||
            !minute.text.isNullOrBlank() ||
            !second.text.isNullOrBlank() ||
            !millis.text.isNullOrBlank()
        if (hasAnyInput) return
        val nowInternetMs = ntpClient.currentInternetTimeMs() ?: return
        val parts = ClickSchedule.suggestDefaultTargetTimeParts(nowInternetMs)
        baseTargetTime = null
        isUpdatingTimeFieldsProgrammatically = true
        try {
            hour.setText(parts.hour)
            minute.setText(parts.minute)
            second.setText(parts.second)
            millis.setText(parts.millis)
        } finally {
            isUpdatingTimeFieldsProgrammatically = false
        }
    }

    private fun updateTimezoneBadge() {
        val badge = timezoneBadge ?: return
        val referenceEpochMs = ntpClient.currentInternetTimeMs() ?: 0L
        val zoneLabel = ClickSchedule.formatZoneAbbreviation(ZoneId.systemDefault(), referenceEpochMs)
        badge.text = zoneLabel
        val bgColor = MaterialColors.getColor(
            badge,
            com.google.android.material.R.attr.colorSecondaryContainer
        )
        ViewCompat.setBackgroundTintList(badge, ColorStateList.valueOf(bgColor))
    }

    private fun updateSyncUi(state: NtpSyncState) {
        val dot = syncStatusDot ?: return
        val statusText = syncStatusText ?: return
        val button = syncButton ?: return

        val (dotColor, message, buttonEnabled, buttonLabel) = when (state.status) {
            NtpSyncStatus.IDLE -> Quad(
                MaterialColors.getColor(dot, com.google.android.material.R.attr.colorOutline),
                getString(R.string.overlay_sync_status_idle),
                true,
                getString(R.string.overlay_sync_button)
            )

            NtpSyncStatus.SYNCING -> Quad(
                COLOR_AMBER,
                getString(R.string.overlay_sync_status_syncing),
                false,
                getString(R.string.overlay_sync_syncing)
            )

            NtpSyncStatus.SYNCED -> {
                val offset = state.clockOffsetMs?.let { ClickSchedule.formatOffsetMs(it) } ?: "0 ms"
                val rtt = state.rttMs ?: 0L
                Quad(
                    COLOR_GREEN,
                    getString(R.string.overlay_sync_status_synced, offset, rtt),
                    runPhase != RunPhase.RUNNING,
                    getString(R.string.overlay_sync_button)
                )
            }

            NtpSyncStatus.ERROR -> Quad(
                MaterialColors.getColor(dot, androidx.appcompat.R.attr.colorError),
                getString(R.string.overlay_sync_status_error),
                runPhase != RunPhase.RUNNING,
                getString(R.string.overlay_sync_button)
            )
        }

        ViewCompat.setBackgroundTintList(dot, ColorStateList.valueOf(dotColor))
        statusText.text = message
        button.isEnabled = buttonEnabled
        button.text = buttonLabel
    }

    private fun updateTargetTimeHelper(force: Boolean) {
        val helper = targetTimeHelperText ?: return
        val nowInternetMs = ntpClient.currentInternetTimeMs()
        val currentSecondBucket = nowInternetMs?.let { it / 1_000L } ?: Long.MIN_VALUE

        if (!force && currentSecondBucket == lastHelperRefreshSecond) {
            return
        }
        lastHelperRefreshSecond = currentSecondBucket

        val parsed = parseTargetTimeFromFields()
        if (parsed == null) {
            helper.text = getString(R.string.overlay_target_time_invalid)
            helper.setTextColor(
                MaterialColors.getColor(helper, androidx.appcompat.R.attr.colorError)
            )
            return
        }

        val zoneId = ZoneId.systemDefault()
        if (nowInternetMs == null) {
            val zoneLabel = ClickSchedule.formatZoneAbbreviation(zoneId, 0L)
            helper.text = getString(R.string.overlay_target_time_unsynced, zoneLabel)
            helper.setTextColor(
                MaterialColors.getColor(helper, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
            return
        }

        val resolved = ClickSchedule.resolveTargetEpochMs(parsed, nowInternetMs, zoneId)
        if (resolved.isNextDay) {
            helper.text = getString(R.string.overlay_target_time_tomorrow, resolved.zoneLabel)
            helper.setTextColor(COLOR_AMBER)
        } else {
            val remaining = ClickSchedule.formatCountdown(resolved.targetEpochMs - nowInternetMs)
            helper.text = getString(
                R.string.overlay_target_time_today,
                remaining,
                resolved.zoneLabel
            )
            helper.setTextColor(
                MaterialColors.getColor(helper, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }
    }

    private fun updateTargetUi() {
        val coordText = targetCoordText ?: return
        val button = setTargetButton ?: return
        val xInt = targetRawX.roundToInt()
        val yInt = targetRawY.roundToInt()

        when (targetState) {
            TargetState.NONE -> {
                coordText.text = getString(R.string.overlay_target_unset)
                coordText.setTextColor(
                    MaterialColors.getColor(coordText, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                button.text = getString(R.string.overlay_set_target)
            }

            TargetState.EDITING -> {
                coordText.text = getString(R.string.overlay_target_editing, xInt, yInt)
                coordText.setTextColor(COLOR_CYAN)
                button.text = getString(R.string.overlay_lock_target)
            }

            TargetState.LOCKED -> {
                coordText.text = getString(R.string.overlay_target_locked, xInt, yInt)
                coordText.setTextColor(COLOR_GREEN)
                button.text = getString(R.string.overlay_set_target)
            }
        }
        button.isEnabled = runPhase == RunPhase.IDLE
    }

    // ---- Execution loop ----

    private fun startRun() {
        if (runPhase != RunPhase.IDLE) return
        val scope = serviceScope ?: return

        val nowInternetMs = ntpClient.currentInternetTimeMs()
        if (nowInternetMs == null) {
            showStatusError(getString(R.string.overlay_status_sync_required))
            return
        }

        if (!hasTargetCoordinates || targetState != TargetState.LOCKED) {
            showStatusError(getString(R.string.overlay_status_target_required))
            return
        }

        val parsedTime = parseTargetTimeFromFields()
        if (parsedTime == null) {
            showStatusError(getString(R.string.overlay_status_invalid_time))
            return
        }

        val mode = clickMode
        var intervalMs = 0L
        var durationMs = 0L
        val strokeDurationMs = if (mode == ClickMode.SINGLE) {
            ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS
        } else {
            val parsedInterval = ClickSchedule.parseIntervalMs(intervalInput?.text?.toString().orEmpty())
            if (parsedInterval == null) {
                showStatusError(getString(R.string.overlay_status_invalid_interval))
                return
            }
            val parsedDuration = ClickSchedule.parseDurationMs(durationInput?.text?.toString().orEmpty())
            if (parsedDuration == null) {
                showStatusError(getString(R.string.overlay_status_invalid_duration))
                return
            }
            intervalMs = parsedInterval
            durationMs = parsedDuration
            ClickSchedule.computeSafeStrokeDurationMs(parsedInterval)
        }

        val resolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = parsedTime,
            nowInternetEpochMs = nowInternetMs,
            zoneId = ZoneId.systemDefault()
        )
        val targetX = targetRawX
        val targetY = targetRawY
        val endEpochMs = resolved.targetEpochMs + durationMs

        probeJob?.cancel()
        probeJob = null
        isProbing = false

        // Ensure target marker never intercepts dispatched gestures.
        setCrosshairPassThrough(true)
        crosshairView?.mode = CrosshairView.Mode.RUNNING

        activeRunMode = mode
        armedTarget = resolved
        val runToken = runGeneration.incrementAndGet()
        tapsDispatched.set(0)
        runPhase = RunPhase.ARMED
        lastStatusMessage = null
        lastStatusIsError = false
        updateRunUi()
        updateRunStatusLine(nowInternetMs)

        runJob?.cancel()
        runJob = scope.launch(Dispatchers.Default) {
            var finishedNormally = false
            try {
                // Phase 1: sleep coarsely with coroutine delay until ~20 ms before target.
                while (isActive) {
                    val nowMs = ntpClient.currentInternetTimeMs() ?: return@launch
                    val remainingMs = resolved.targetEpochMs - nowMs
                    if (remainingMs <= ClickSchedule.BUSY_WAIT_WINDOW_MS) break
                    delay(minOf(remainingMs - ClickSchedule.BUSY_WAIT_WINDOW_MS, WAIT_SLICE_MS))
                }

                // Phase 2: busy-check against elapsedRealtime()-backed internet time.
                while (isActive) {
                    val nowMs = ntpClient.currentInternetTimeMs() ?: return@launch
                    if (nowMs >= resolved.targetEpochMs) break
                }

                if (!isActive) return@launch

                mainHandler.post {
                    if (runGeneration.get() == runToken && runPhase == RunPhase.ARMED) {
                        runPhase = RunPhase.RUNNING
                        updateRunUi()
                        updateRunStatusLine(ntpClient.currentInternetTimeMs())
                    }
                }

                // Phase 3: dispatch single tap or repeating taps anchored to targetEpochMs.
                if (mode == ClickMode.SINGLE) {
                    if (dispatchTap(targetX, targetY, strokeDurationMs)) {
                        tapsDispatched.incrementAndGet()
                    }
                    finishedNormally = true
                } else {
                    var nextTapMs = resolved.targetEpochMs
                    while (isActive) {
                        val nowMs = ntpClient.currentInternetTimeMs() ?: break
                        if (nowMs >= endEpochMs) {
                            finishedNormally = true
                            break
                        }

                        val waitMs = nextTapMs - nowMs
                        if (waitMs > ClickSchedule.BUSY_WAIT_WINDOW_MS) {
                            delay(minOf(waitMs - ClickSchedule.BUSY_WAIT_WINDOW_MS, WAIT_SLICE_MS))
                            continue
                        }
                        if (waitMs > 0L) {
                            continue
                        }

                        if (dispatchTap(targetX, targetY, strokeDurationMs)) {
                            tapsDispatched.incrementAndGet()
                        }

                        nextTapMs += intervalMs
                        val afterMs = ntpClient.currentInternetTimeMs() ?: break
                        if (nextTapMs < afterMs) {
                            val skipped = ((afterMs - nextTapMs) / intervalMs) + 1L
                            nextTapMs += skipped * intervalMs
                        }
                        if (nextTapMs >= endEpochMs) {
                            finishedNormally = true
                            break
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Stopped by user, service interrupt, or overlay close.
            } finally {
                val totalTaps = tapsDispatched.get()
                if (finishedNormally) {
                    mainHandler.post {
                        if (runGeneration.get() == runToken && overlayView != null) {
                            completeRun(totalTaps)
                        }
                    }
                }
            }
        }
    }

    private fun dispatchTap(x: Float, y: Float, strokeDurationMs: Long): Boolean {
        if (!gestureInFlight.compareAndSet(false, true)) {
            return false
        }
        val path = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, strokeDurationMs)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        gestureInFlight.set(false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        gestureInFlight.set(false)
                    }
                },
                mainHandler
            )
        } catch (_: IllegalStateException) {
            false
        }

        if (!dispatched) {
            gestureInFlight.set(false)
        }
        return dispatched
    }

    private fun completeRun(totalTaps: Int) {
        runJob = null
        armedTarget = null
        runPhase = RunPhase.IDLE
        if (targetState == TargetState.LOCKED) {
            crosshairView?.mode = CrosshairView.Mode.LOCKED
            setCrosshairPassThrough(true)
        }
        lastStatusMessage = if (activeRunMode == ClickMode.SINGLE && totalTaps == 1) {
            getString(R.string.overlay_status_done_single)
        } else {
            getString(R.string.overlay_status_done, totalTaps)
        }
        lastStatusIsError = false
        updateRunUi()
        updateSyncUi(ntpClient.state.value)
        updateTargetUi()
    }

    private fun stopRun(interrupted: Boolean, silent: Boolean = false) {
        val wasActive = runPhase != RunPhase.IDLE || runJob?.isActive == true
        runGeneration.incrementAndGet()
        runJob?.cancel()
        runJob = null
        armedTarget = null
        runPhase = RunPhase.IDLE

        if (targetState == TargetState.LOCKED) {
            crosshairView?.mode = CrosshairView.Mode.LOCKED
            setCrosshairPassThrough(true)
        }

        if (wasActive && !silent) {
            val count = tapsDispatched.get()
            lastStatusMessage = getString(
                if (interrupted) R.string.overlay_status_interrupted else R.string.overlay_status_stopped,
                count
            )
            lastStatusIsError = interrupted
        }

        if (overlayView != null) {
            updateRunUi()
            updateSyncUi(ntpClient.state.value)
            updateTargetUi()
        }
    }

    private fun showStatusError(message: String) {
        lastStatusMessage = message
        lastStatusIsError = true
        val statusView = runStatusText ?: return
        statusView.text = message
        statusView.setTextColor(
            MaterialColors.getColor(statusView, androidx.appcompat.R.attr.colorError)
        )
        statusView.visibility = View.VISIBLE
    }

    private fun updateRunStatusLine(nowInternetMs: Long?) {
        val statusView = runStatusText ?: return
        when (runPhase) {
            RunPhase.ARMED -> {
                val target = armedTarget ?: return
                val remaining = if (nowInternetMs != null) {
                    ClickSchedule.formatCountdown(target.targetEpochMs - nowInternetMs)
                } else {
                    "--:--.-"
                }
                statusView.text = when {
                    activeRunMode == ClickMode.SINGLE && target.isNextDay -> getString(
                        R.string.overlay_status_armed_single_tomorrow,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )

                    activeRunMode == ClickMode.SINGLE -> getString(
                        R.string.overlay_status_armed_single_today,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )

                    target.isNextDay -> getString(
                        R.string.overlay_status_armed_tomorrow,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )

                    else -> getString(
                        R.string.overlay_status_armed_today,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )
                }
                statusView.setTextColor(COLOR_AMBER)
                statusView.visibility = View.VISIBLE
            }

            RunPhase.RUNNING -> {
                statusView.text = if (activeRunMode == ClickMode.SINGLE) {
                    getString(R.string.overlay_status_running_single)
                } else {
                    getString(R.string.overlay_status_running, tapsDispatched.get())
                }
                statusView.setTextColor(COLOR_GREEN)
                statusView.visibility = View.VISIBLE
            }

            RunPhase.IDLE -> {
                val message = lastStatusMessage
                if (message.isNullOrEmpty()) {
                    statusView.visibility = View.GONE
                } else {
                    statusView.text = message
                    statusView.setTextColor(
                        if (lastStatusIsError) {
                            MaterialColors.getColor(statusView, androidx.appcompat.R.attr.colorError)
                        } else {
                            MaterialColors.getColor(statusView, com.google.android.material.R.attr.colorOnSurfaceVariant)
                        }
                    )
                    statusView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun applyClickModeUi() {
        val checkedId = if (clickMode == ClickMode.SINGLE) {
            R.id.modeSingleButton
        } else {
            R.id.modeRepeatButton
        }
        clickModeToggle?.let { toggle ->
            if (toggle.checkedButtonId != checkedId) {
                toggle.check(checkedId)
            }
        }
        repeatOptionsRow?.visibility = if (clickMode == ClickMode.SINGLE) View.GONE else View.VISIBLE
    }

    private fun updateRunUi() {
        val isIdle = runPhase == RunPhase.IDLE
        allInputs().forEach { it.isEnabled = isIdle }
        modeSingleButton?.isEnabled = isIdle
        modeRepeatButton?.isEnabled = isIdle
        setTargetButton?.isEnabled = isIdle
        syncButton?.isEnabled = runPhase != RunPhase.RUNNING &&
            ntpClient.state.value.status != NtpSyncStatus.SYNCING
        updateToolsUi()

        startStopButton?.let { button ->
            if (isIdle) {
                button.setText(R.string.overlay_arm_start)
                val bg = MaterialColors.getColor(button, androidx.appcompat.R.attr.colorPrimary)
                val fg = MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnPrimary)
                button.backgroundTintList = ColorStateList.valueOf(bg)
                button.setTextColor(fg)
            } else {
                button.setText(R.string.overlay_stop)
                val bg = MaterialColors.getColor(button, androidx.appcompat.R.attr.colorError)
                val fg = MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnError)
                button.backgroundTintList = ColorStateList.valueOf(bg)
                button.setTextColor(fg)
            }
        }

        collapsedStatusDot?.let { dot ->
            val dotColor = when (runPhase) {
                RunPhase.IDLE -> MaterialColors.getColor(dot, com.google.android.material.R.attr.colorOutline)
                RunPhase.ARMED -> COLOR_AMBER
                RunPhase.RUNNING -> COLOR_GREEN
            }
            ViewCompat.setBackgroundTintList(dot, ColorStateList.valueOf(dotColor))
        }

        collapsedStateLabel?.let { label ->
            when (runPhase) {
                RunPhase.IDLE -> {
                    label.setText(R.string.overlay_pill_idle)
                    label.setTextColor(
                        MaterialColors.getColor(label, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    )
                }

                RunPhase.ARMED -> {
                    label.setText(R.string.overlay_pill_armed)
                    label.setTextColor(COLOR_AMBER)
                }

                RunPhase.RUNNING -> {
                    label.setText(R.string.overlay_pill_running)
                    label.setTextColor(COLOR_GREEN)
                }
            }
        }

        collapsedActionButton?.let { button ->
            if (isIdle) {
                button.setImageResource(R.drawable.ic_play)
                button.contentDescription = getString(R.string.overlay_pill_start_action)
            } else {
                button.setImageResource(R.drawable.ic_stop)
                button.contentDescription = getString(R.string.overlay_pill_stop_action)
            }
        }

        updateRunStatusLine(ntpClient.currentInternetTimeMs())
    }

    // ---- Collapsible Tools drawer (Node Inspector + Network Probe) ----

    private fun setToolsExpanded(expanded: Boolean) {
        if (isToolsExpanded == expanded) return
        isToolsExpanded = expanded
        if (!expanded) {
            // Remember the unadjusted base target time only while the drawer is open.
            baseTargetTime = null
        }
        applyToolsExpandedState()
        overlayView?.post { clampOverlayToScreen() }
    }

    private fun applyToolsExpandedState() {
        toolsDrawer?.visibility = if (isToolsExpanded) View.VISIBLE else View.GONE
        toolsToggleText?.setText(
            if (isToolsExpanded) R.string.overlay_tools_expanded else R.string.overlay_tools_collapsed
        )
    }

    private fun updateToolsUi() {
        val isIdle = runPhase == RunPhase.IDLE
        inspectTargetButton?.isEnabled = isIdle
        copyInspectorButton?.isEnabled = !lastInspectorReadout.isNullOrEmpty()
        probeUrlInput?.isEnabled = isIdle && !isProbing
        probeButton?.isEnabled = isIdle && !isProbing
        probeButton?.setText(
            if (isProbing) R.string.overlay_probe_probing else R.string.overlay_probe_action
        )
        applyLeadButton?.isEnabled = isIdle && !isProbing && lastProbeResult != null
    }

    private fun inspectTargetNode() {
        val readoutView = inspectorReadoutText ?: return
        if (!hasTargetCoordinates) {
            lastInspectorReadout = null
            readoutView.setText(R.string.overlay_inspector_no_target)
            readoutView.setTextColor(
                MaterialColors.getColor(readoutView, androidx.appcompat.R.attr.colorError)
            )
            updateToolsUi()
            return
        }

        val currentWindows = runCatching { windows }.getOrNull().orEmpty()
        if (currentWindows.isEmpty()) {
            lastInspectorReadout = null
            readoutView.setText(R.string.overlay_inspector_empty_windows)
            readoutView.setTextColor(
                MaterialColors.getColor(readoutView, androidx.appcompat.R.attr.colorError)
            )
            updateToolsUi()
            return
        }

        val xInt = targetRawX.roundToInt()
        val yInt = targetRawY.roundToInt()
        val info = NodeInspector.inspectAt(
            windows = currentWindows,
            ownPackageName = packageName,
            targetX = xInt,
            targetY = yInt
        )
        if (info == null) {
            lastInspectorReadout = null
            readoutView.text = getString(R.string.overlay_inspector_not_found, xInt, yInt)
            readoutView.setTextColor(
                MaterialColors.getColor(readoutView, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        } else {
            val formatted = info.format()
            lastInspectorReadout = formatted
            readoutView.text = formatted
            readoutView.setTextColor(
                MaterialColors.getColor(readoutView, com.google.android.material.R.attr.colorOnSurface)
            )
        }
        updateToolsUi()
        overlayView?.post { clampOverlayToScreen() }
    }

    private fun copyInspectorReadout() {
        val text = lastInspectorReadout ?: return
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Node Info", text))

        copyFeedbackReset?.let { mainHandler.removeCallbacks(it) }
        copyInspectorButton?.setText(R.string.overlay_inspector_copied)
        Toast.makeText(this, R.string.overlay_inspector_copied, Toast.LENGTH_SHORT).show()

        val reset = Runnable {
            copyFeedbackReset = null
            copyInspectorButton?.setText(R.string.overlay_inspector_copy)
        }
        copyFeedbackReset = reset
        mainHandler.postDelayed(reset, COPY_FEEDBACK_DURATION_MS)
    }

    private fun triggerNetworkProbe() {
        val scope = serviceScope ?: return
        if (isProbing || runPhase != RunPhase.IDLE) return

        val rawUrl = probeUrlInput?.text?.toString().orEmpty()
        isProbing = true
        lastProbeResult = null
        probeApplyStatusText?.visibility = View.GONE
        probeReadoutText?.let { readout ->
            readout.setText(R.string.overlay_probe_running)
            readout.setTextColor(
                MaterialColors.getColor(readout, com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }
        updateToolsUi()

        probeJob?.cancel()
        probeJob = scope.launch {
            try {
                val probeOutcome = networkProbe.probe(rawUrl) { ntpClient.currentInternetTimeMs() }
                probeOutcome.onSuccess { result ->
                    lastProbeResult = result
                    probeReadoutText?.let { readout ->
                        readout.text = result.formatSummary()
                        readout.setTextColor(
                            MaterialColors.getColor(readout, com.google.android.material.R.attr.colorOnSurface)
                        )
                    }
                }.onFailure { error ->
                    lastProbeResult = null
                    probeReadoutText?.let { readout ->
                        val msg = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                        readout.text = getString(R.string.overlay_probe_failed, msg)
                        readout.setTextColor(
                            MaterialColors.getColor(readout, androidx.appcompat.R.attr.colorError)
                        )
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled by overlay close or run start.
            } finally {
                isProbing = false
                probeJob = null
                if (overlayView != null) {
                    updateToolsUi()
                    overlayView?.post { clampOverlayToScreen() }
                }
            }
        }
    }

    private fun applyProbeLeadTime() {
        val result = lastProbeResult ?: return
        if (runPhase != RunPhase.IDLE) return

        val statusView = probeApplyStatusText
        val baseTime = baseTargetTime ?: parseTargetTimeFromFields()
        if (baseTime == null) {
            statusView?.let {
                it.setText(R.string.overlay_probe_apply_invalid_time)
                it.setTextColor(MaterialColors.getColor(it, androidx.appcompat.R.attr.colorError))
                it.visibility = View.VISIBLE
            }
            overlayView?.post { clampOverlayToScreen() }
            return
        }

        baseTargetTime = baseTime
        val adjusted = ClickSchedule.subtractLeadTime(baseTime, result.leadTimeMs)
        setTargetTimeFields(adjusted)

        statusView?.let {
            it.text = getString(
                R.string.overlay_probe_applied,
                result.leadTimeMs,
                ClickSchedule.formatLocalTime(baseTime),
                ClickSchedule.formatLocalTime(adjusted)
            )
            it.setTextColor(COLOR_GREEN)
            it.visibility = View.VISIBLE
        }
        overlayView?.post { clampOverlayToScreen() }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )

    companion object {
        private const val INITIAL_X_DP = 16
        private const val INITIAL_Y_DP = 96
        private const val CROSSHAIR_SIZE_DP = 56
        private const val CLOCK_TICK_INTERVAL_MS = 33L
        private const val WAIT_SLICE_MS = 500L
        private const val ACCESSIBILITY_EVENT_THROTTLE_MS = 200L
        private const val COPY_FEEDBACK_DURATION_MS = 1_500L

        private const val CROSSHAIR_EDITING_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        private const val CROSSHAIR_PASSTHROUGH_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        private val COLOR_GREEN = Color.rgb(46, 125, 50)
        private val COLOR_AMBER = Color.rgb(217, 119, 6)
        private val COLOR_CYAN = Color.rgb(0, 151, 167)

        private val mainHandler = Handler(Looper.getMainLooper())

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _isOverlayVisible = MutableStateFlow(false)
        val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

        @Volatile
        private var activeService: AutoClickAccessibilityService? = null

        fun setOverlayVisible(visible: Boolean): Boolean {
            val service = activeService ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) {
                mainHandler.post { setOverlayVisible(visible) }
                return true
            }
            return if (visible) {
                service.showOverlay()
            } else {
                service.hideOverlay()
                true
            }
        }

        fun toggleOverlay(): Boolean {
            return setOverlayVisible(!_isOverlayVisible.value)
        }
    }
}
