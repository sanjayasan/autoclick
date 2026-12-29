package com.auto.autoclick

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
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
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.checkbox.MaterialCheckBox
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

    private enum class TargetSlot(val label: String?) {
        SINGLE(null),
        T1("1"),
        T2("2"),
        T3("3")
    }

    private class TargetMarkerState(
        val slot: TargetSlot,
        var view: CrosshairView? = null,
        var params: WindowManager.LayoutParams? = null,
        var state: TargetState = TargetState.NONE,
        var hasCoordinates: Boolean = false,
        var rawX: Float = 0f,
        var rawY: Float = 0f
    )

    private enum class RunPhase {
        IDLE,
        ARMED,
        RUNNING
    }

    private sealed class SplitOutcome {
        data class Completed(val totalTaps: Int) : SplitOutcome()
        data class AbortedPriceTooHigh(val priceRp: Long) : SplitOutcome()
        data class TimedOut(val watchText: String, val waitingForPrice: Boolean) : SplitOutcome()
    }

    private var windowManager: WindowManager? = null
    private var serviceScope: CoroutineScope? = null
    private val ntpClient = NtpTimeClient()
    private val networkProbe = NetworkProbe()
    private val prefs: SharedPreferences by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var isOverlayFocusable = false
    private var isCollapsed = false
    private var isToolsExpanded = false
    private var restoreExpandedAfterPlacement = false
    private var pendingFocusClear: Runnable? = null
    private var copyFeedbackReset: Runnable? = null
    private var lastAccessibilityEventMs = 0L

    private var lastInspectorReadout: String? = null
    private var lastProbeResult: NetworkProbeResult? = null
    private var isProbing = false
    private var baseTargetTime: LocalTime? = null
    private var isUpdatingTimeFieldsProgrammatically = false
    private var isLoadingPrefs = false

    private val targetMarkers = mapOf(
        TargetSlot.SINGLE to TargetMarkerState(TargetSlot.SINGLE),
        TargetSlot.T1 to TargetMarkerState(TargetSlot.T1),
        TargetSlot.T2 to TargetMarkerState(TargetSlot.T2),
        TargetSlot.T3 to TargetMarkerState(TargetSlot.T3)
    )
    private var activeEditingSlot: TargetSlot? = null
    private var lastSplitInspectedSlot: TargetSlot = TargetSlot.T1
    private var splitPinsVisible = true

    private var clickMode = ClickMode.REPEAT
    private var activeRunMode = ClickMode.REPEAT
    private var splitT2ToT3Mode = T2ToT3Mode.WAIT_TEXT
    private var activeSplitConfig: SplitConfig? = null
    private var splitStage = SplitStage.NONE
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
    private var overlayBodyScroll: MaxHeightScrollView? = null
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
    private var modeSplitButton: MaterialButton? = null

    private var repeatOptionsRow: View? = null
    private var intervalInput: EditText? = null
    private var durationInput: EditText? = null

    private var singleTargetRow: View? = null
    private var targetCoordText: MaterialTextView? = null
    private var setTargetButton: MaterialButton? = null

    private var splitOptionsContainer: View? = null
    private var splitPinsToggleButton: MaterialButton? = null
    private var splitT1CoordText: MaterialTextView? = null
    private var splitT1SetButton: MaterialButton? = null
    private var splitT2CoordText: MaterialTextView? = null
    private var splitT2SetButton: MaterialButton? = null
    private var splitT3CoordText: MaterialTextView? = null
    private var splitT3SetButton: MaterialButton? = null
    private var splitT1CountInput: EditText? = null
    private var splitT1IntervalInput: EditText? = null
    private var splitHandoffInput: EditText? = null
    private var splitT2T3Toggle: MaterialButtonToggleGroup? = null
    private var splitModeWaitTextButton: MaterialButton? = null
    private var splitModeFixedDelayButton: MaterialButton? = null
    private var splitWaitTextGroup: View? = null
    private var splitWaitTextInput: EditText? = null
    private var splitWaitPriceCheckbox: MaterialCheckBox? = null
    private var splitMaxPriceInput: EditText? = null
    private var splitPostDetectInput: EditText? = null
    private var splitTimeoutInput: EditText? = null
    private var splitFixedDelayGroup: View? = null
    private var splitFixedDelayInput: EditText? = null

    private var toolsToggleRow: View? = null
    private var toolsToggleText: MaterialTextView? = null
    private var toolsDrawer: View? = null
    private var inspectTargetButton: MaterialButton? = null
    private var copyInspectorButton: MaterialButton? = null
    private var inspectorScrollView: ScrollView? = null
    private var inspectorReadoutText: MaterialTextView? = null
    private var probeUrlInput: EditText? = null
    private var probeButton: MaterialButton? = null
    private var probeReadoutText: MaterialTextView? = null
    private var probeBaseLeadInput: EditText? = null
    private var applyLeadButton: MaterialButton? = null
    private var leadChip450: MaterialButton? = null
    private var leadChip500: MaterialButton? = null
    private var leadChip525: MaterialButton? = null
    private var leadChip550: MaterialButton? = null
    private var probeApplyStatusText: MaterialTextView? = null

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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayView?.post {
            updateScrollMaxHeight()
            clampOverlayToScreen()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastAccessibilityEventMs < ACCESSIBILITY_EVENT_THROTTLE_MS) {
            return
        }
        lastAccessibilityEventMs = nowMs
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
        loadPersistedSettingsIntoViews()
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
        restoreExpandedAfterPlacement = false
        splitPinsVisible = true
        splitStage = SplitStage.NONE
        lastInspectorReadout = null
        lastProbeResult = null
        isProbing = false
        baseTargetTime = null
        lastHelperRefreshSecond = Long.MIN_VALUE
        _isOverlayVisible.value = true

        updateScrollMaxHeight()
        updateTimezoneBadge()
        applyCollapsedState()
        applyToolsExpandedState()
        applyClickModeUi()
        applySplitT2T3ModeUi()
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

        view.post {
            updateScrollMaxHeight()
            clampOverlayToScreen()
        }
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
        restoreExpandedAfterPlacement = false
        pendingFocusClear?.let { mainHandler.removeCallbacks(it) }
        pendingFocusClear = null
        copyFeedbackReset?.let { mainHandler.removeCallbacks(it) }
        copyFeedbackReset = null

        removeAllCrosshairs()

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
        overlayBodyScroll = root.findViewById(R.id.overlayBodyScroll)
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
        modeSplitButton = root.findViewById(R.id.modeSplitButton)

        repeatOptionsRow = root.findViewById(R.id.repeatOptionsRow)
        intervalInput = root.findViewById(R.id.intervalInput)
        durationInput = root.findViewById(R.id.durationInput)

        singleTargetRow = root.findViewById(R.id.singleTargetRow)
        targetCoordText = root.findViewById(R.id.targetCoordText)
        setTargetButton = root.findViewById(R.id.setTargetButton)

        splitOptionsContainer = root.findViewById(R.id.splitOptionsContainer)
        splitPinsToggleButton = root.findViewById(R.id.splitPinsToggleButton)
        splitT1CoordText = root.findViewById(R.id.splitT1CoordText)
        splitT1SetButton = root.findViewById(R.id.splitT1SetButton)
        splitT2CoordText = root.findViewById(R.id.splitT2CoordText)
        splitT2SetButton = root.findViewById(R.id.splitT2SetButton)
        splitT3CoordText = root.findViewById(R.id.splitT3CoordText)
        splitT3SetButton = root.findViewById(R.id.splitT3SetButton)
        splitT1CountInput = root.findViewById(R.id.splitT1CountInput)
        splitT1IntervalInput = root.findViewById(R.id.splitT1IntervalInput)
        splitHandoffInput = root.findViewById(R.id.splitHandoffInput)
        splitT2T3Toggle = root.findViewById(R.id.splitT2T3Toggle)
        splitModeWaitTextButton = root.findViewById(R.id.splitModeWaitTextButton)
        splitModeFixedDelayButton = root.findViewById(R.id.splitModeFixedDelayButton)
        splitWaitTextGroup = root.findViewById(R.id.splitWaitTextGroup)
        splitWaitTextInput = root.findViewById(R.id.splitWaitTextInput)
        splitWaitPriceCheckbox = root.findViewById(R.id.splitWaitPriceCheckbox)
        splitMaxPriceInput = root.findViewById(R.id.splitMaxPriceInput)
        splitPostDetectInput = root.findViewById(R.id.splitPostDetectInput)
        splitTimeoutInput = root.findViewById(R.id.splitTimeoutInput)
        splitFixedDelayGroup = root.findViewById(R.id.splitFixedDelayGroup)
        splitFixedDelayInput = root.findViewById(R.id.splitFixedDelayInput)

        toolsToggleRow = root.findViewById(R.id.toolsToggleRow)
        toolsToggleText = root.findViewById(R.id.toolsToggleText)
        toolsDrawer = root.findViewById(R.id.toolsDrawer)
        inspectTargetButton = root.findViewById(R.id.inspectTargetButton)
        copyInspectorButton = root.findViewById(R.id.copyInspectorButton)
        inspectorScrollView = root.findViewById(R.id.inspectorScrollView)
        inspectorReadoutText = root.findViewById(R.id.inspectorReadoutText)
        probeUrlInput = root.findViewById(R.id.probeUrlInput)
        probeButton = root.findViewById(R.id.probeButton)
        probeReadoutText = root.findViewById(R.id.probeReadoutText)
        probeBaseLeadInput = root.findViewById(R.id.probeBaseLeadInput)
        applyLeadButton = root.findViewById(R.id.applyLeadButton)
        leadChip450 = root.findViewById(R.id.leadChip450)
        leadChip500 = root.findViewById(R.id.leadChip500)
        leadChip525 = root.findViewById(R.id.leadChip525)
        leadChip550 = root.findViewById(R.id.leadChip550)
        probeApplyStatusText = root.findViewById(R.id.probeApplyStatusText)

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
        overlayBodyScroll = null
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
        modeSplitButton = null

        repeatOptionsRow = null
        intervalInput = null
        durationInput = null

        singleTargetRow = null
        targetCoordText = null
        setTargetButton = null

        splitOptionsContainer = null
        splitPinsToggleButton = null
        splitT1CoordText = null
        splitT1SetButton = null
        splitT2CoordText = null
        splitT2SetButton = null
        splitT3CoordText = null
        splitT3SetButton = null
        splitT1CountInput = null
        splitT1IntervalInput = null
        splitHandoffInput = null
        splitT2T3Toggle = null
        splitModeWaitTextButton = null
        splitModeFixedDelayButton = null
        splitWaitTextGroup = null
        splitWaitTextInput = null
        splitWaitPriceCheckbox = null
        splitMaxPriceInput = null
        splitPostDetectInput = null
        splitTimeoutInput = null
        splitFixedDelayGroup = null
        splitFixedDelayInput = null

        toolsToggleRow = null
        toolsToggleText = null
        toolsDrawer = null
        inspectTargetButton = null
        copyInspectorButton = null
        inspectorScrollView = null
        inspectorReadoutText = null
        probeUrlInput = null
        probeButton = null
        probeReadoutText = null
        probeBaseLeadInput = null
        applyLeadButton = null
        leadChip450 = null
        leadChip500 = null
        leadChip525 = null
        leadChip550 = null
        probeApplyStatusText = null

        runStatusText = null
        startStopButton = null
    }

    private fun loadPersistedSettingsIntoViews() {
        isLoadingPrefs = true
        try {
            val savedBaseMs = prefs.getLong(KEY_PROBE_BASE_MS, NetworkProbe.DEFAULT_BASE_LEAD_MS)
                .coerceIn(NetworkProbe.MIN_BASE_LEAD_MS, NetworkProbe.MAX_BASE_LEAD_MS)
            probeBaseLeadInput?.setText(savedBaseMs.toString())

            val t1Count = prefs.getInt(KEY_SPLIT_T1_COUNT, SplitConfig.DEFAULT_T1_TAP_COUNT)
                .coerceIn(SplitConfig.MIN_T1_TAP_COUNT, SplitConfig.MAX_T1_TAP_COUNT)
            val t1Interval = prefs.getLong(KEY_SPLIT_T1_INTERVAL_MS, SplitConfig.DEFAULT_T1_INTERVAL_MS)
                .coerceIn(SplitConfig.MIN_T1_INTERVAL_MS, SplitConfig.MAX_T1_INTERVAL_MS)
            val handoffMs = prefs.getLong(KEY_SPLIT_HANDOFF_MS, SplitConfig.DEFAULT_HANDOFF_DELAY_MS)
                .coerceIn(SplitConfig.MIN_HANDOFF_DELAY_MS, SplitConfig.MAX_HANDOFF_DELAY_MS)
            val modeName = prefs.getString(KEY_SPLIT_T2_T3_MODE, T2ToT3Mode.WAIT_TEXT.name)
            splitT2ToT3Mode = if (modeName == T2ToT3Mode.FIXED_DELAY.name) {
                T2ToT3Mode.FIXED_DELAY
            } else {
                T2ToT3Mode.WAIT_TEXT
            }
            val waitText = prefs.getString(KEY_SPLIT_WAIT_TEXT, SplitConfig.DEFAULT_WAIT_TEXT)
                ?: SplitConfig.DEFAULT_WAIT_TEXT
            val waitPrice = prefs.getBoolean(KEY_SPLIT_WAIT_PRICE, SplitConfig.DEFAULT_WAIT_PRICE)
            val maxPriceText = if (prefs.contains(KEY_SPLIT_MAX_PRICE_RP)) {
                val savedMaxPrice = prefs.getLong(KEY_SPLIT_MAX_PRICE_RP, 0L)
                if (savedMaxPrice in SplitConfig.MIN_MAX_PRICE_RP..SplitConfig.MAX_MAX_PRICE_RP) {
                    savedMaxPrice.toString()
                } else {
                    ""
                }
            } else {
                ""
            }
            val postDetectMs = prefs.getLong(KEY_SPLIT_POST_DETECT_MS, SplitConfig.DEFAULT_POST_DETECT_DELAY_MS)
                .coerceIn(SplitConfig.MIN_POST_DETECT_DELAY_MS, SplitConfig.MAX_POST_DETECT_DELAY_MS)
            val timeoutMs = prefs.getLong(KEY_SPLIT_TIMEOUT_MS, SplitConfig.DEFAULT_WAIT_TIMEOUT_MS)
                .coerceIn(SplitConfig.MIN_WAIT_TIMEOUT_MS, SplitConfig.MAX_WAIT_TIMEOUT_MS)
            val fixedDelayMs = prefs.getLong(KEY_SPLIT_FIXED_DELAY_MS, SplitConfig.DEFAULT_FIXED_DELAY_MS)
                .coerceIn(SplitConfig.MIN_FIXED_DELAY_MS, SplitConfig.MAX_FIXED_DELAY_MS)

            splitT1CountInput?.setText(t1Count.toString())
            splitT1IntervalInput?.setText(t1Interval.toString())
            splitHandoffInput?.setText(handoffMs.toString())
            splitWaitTextInput?.setText(waitText)
            splitWaitPriceCheckbox?.isChecked = waitPrice
            splitMaxPriceInput?.setText(maxPriceText)
            splitPostDetectInput?.setText(postDetectMs.toString())
            splitTimeoutInput?.setText(timeoutMs.toString())
            splitFixedDelayInput?.setText(fixedDelayMs.toString())
            updateWaitPriceInputState()
        } finally {
            isLoadingPrefs = false
        }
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

        // Allow inner Node Inspector ScrollView to scroll smoothly inside outer MaxHeightScrollView.
        inspectorScrollView?.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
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
            if (runPhase != RunPhase.IDLE) {
                stopRun(interrupted = false)
            } else {
                val editing = activeEditingSlot
                if (editing != null) {
                    lockMarker(editing, restorePanel = true)
                } else {
                    startRun()
                }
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
            toggleMarkerPlacement(TargetSlot.SINGLE)
        }

        splitT1SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            toggleMarkerPlacement(TargetSlot.T1)
        }

        splitT2SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            toggleMarkerPlacement(TargetSlot.T2)
        }

        splitT3SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            toggleMarkerPlacement(TargetSlot.T3)
        }

        splitPinsToggleButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            splitPinsVisible = !splitPinsVisible
            updateMarkerVisibilities()
            updateTargetUi()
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

        leadChip450?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            applyLeadTimeMs(450L)
        }
        leadChip500?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            applyLeadTimeMs(500L)
        }
        leadChip525?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            applyLeadTimeMs(525L)
        }
        leadChip550?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            applyLeadTimeMs(550L)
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
            val selectedMode = when (checkedId) {
                R.id.modeSingleButton -> ClickMode.SINGLE
                R.id.modeSplitButton -> ClickMode.SPLIT
                else -> ClickMode.REPEAT
            }
            if (selectedMode != clickMode) {
                clearInputFocusAndRestoreFlags()
                activeEditingSlot?.let { lockMarker(it, restorePanel = false) }
                if (runPhase == RunPhase.IDLE) {
                    splitStage = SplitStage.NONE
                }
                clickMode = selectedMode
                applyClickModeUi()
                updateMarkerVisibilities()
                updateTargetUi()
                updateRunUi()
                overlayView?.post {
                    updateScrollMaxHeight()
                    clampOverlayToScreen()
                }
            }
        }

        splitT2T3Toggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selected = if (checkedId == R.id.splitModeFixedDelayButton) {
                T2ToT3Mode.FIXED_DELAY
            } else {
                T2ToT3Mode.WAIT_TEXT
            }
            if (selected != splitT2ToT3Mode) {
                clearInputFocusAndRestoreFlags()
                splitT2ToT3Mode = selected
                if (!isLoadingPrefs) {
                    prefs.edit().putString(KEY_SPLIT_T2_T3_MODE, selected.name).apply()
                }
                applySplitT2T3ModeUi()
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

        probeBaseLeadInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val baseMs = NetworkProbe.parseBaseLeadMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_PROBE_BASE_MS, baseMs).apply()
                lastProbeResult?.let { current ->
                    val updated = current.withBaseMs(baseMs)
                    lastProbeResult = updated
                    probeReadoutText?.text = updated.formatSummary()
                }
            }
        }

        splitT1CountInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val count = ClickSchedule.parseT1TapCount(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                prefs.edit().putInt(KEY_SPLIT_T1_COUNT, count).apply()
            }
        }
        splitT1IntervalInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_T1_INTERVAL_MS,
                    SplitConfig.MAX_T1_INTERVAL_MS
                ) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_SPLIT_T1_INTERVAL_MS, ms).apply()
            }
        }
        splitHandoffInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_HANDOFF_DELAY_MS,
                    SplitConfig.MAX_HANDOFF_DELAY_MS
                ) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_SPLIT_HANDOFF_MS, ms).apply()
            }
        }
        splitWaitTextInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val text = editable?.toString().orEmpty().trim()
                if (text.isNotEmpty()) {
                    prefs.edit().putString(KEY_SPLIT_WAIT_TEXT, text).apply()
                }
            }
        }
        splitWaitPriceCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                if (!isChecked) {
                    clearInputFocusAndRestoreFlags()
                }
                prefs.edit().putBoolean(KEY_SPLIT_WAIT_PRICE, isChecked).apply()
            }
            updateWaitPriceInputState()
        }
        splitMaxPriceInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty().trim()
                if (raw.isEmpty()) {
                    prefs.edit().remove(KEY_SPLIT_MAX_PRICE_RP).apply()
                } else {
                    val value = ClickSchedule.parseBoundedLong(
                        raw,
                        SplitConfig.MIN_MAX_PRICE_RP,
                        SplitConfig.MAX_MAX_PRICE_RP
                    ) ?: return@doAfterTextChanged
                    prefs.edit().putLong(KEY_SPLIT_MAX_PRICE_RP, value).apply()
                }
            }
        }
        splitPostDetectInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_POST_DETECT_DELAY_MS,
                    SplitConfig.MAX_POST_DETECT_DELAY_MS
                ) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_SPLIT_POST_DETECT_MS, ms).apply()
            }
        }
        splitTimeoutInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_WAIT_TIMEOUT_MS,
                    SplitConfig.MAX_WAIT_TIMEOUT_MS
                ) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_SPLIT_TIMEOUT_MS, ms).apply()
            }
        }
        splitFixedDelayInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_FIXED_DELAY_MS,
                    SplitConfig.MAX_FIXED_DELAY_MS
                ) ?: return@doAfterTextChanged
                prefs.edit().putLong(KEY_SPLIT_FIXED_DELAY_MS, ms).apply()
            }
        }
    }

    private fun allInputs(): List<EditText> = listOfNotNull(
        targetHourInput,
        targetMinuteInput,
        targetSecondInput,
        targetMillisInput,
        intervalInput,
        durationInput,
        splitT1CountInput,
        splitT1IntervalInput,
        splitHandoffInput,
        splitWaitTextInput,
        splitMaxPriceInput,
        splitPostDetectInput,
        splitTimeoutInput,
        splitFixedDelayInput,
        probeUrlInput,
        probeBaseLeadInput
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

    private fun updateScrollMaxHeight() {
        val scroll = overlayBodyScroll ?: return
        val screenH = getRealScreenSize().second
        if (screenH <= 0) return
        // Cap total panel around ~40% of current display height so it stays inside one split-screen pane.
        val maxTotalPx = (screenH * OVERLAY_MAX_HEIGHT_RATIO).roundToInt()
        val chromePx = dpToPx(PANEL_CHROME_RESERVE_DP)
        scroll.maxHeightPx = (maxTotalPx - chromePx).coerceAtLeast(dpToPx(MIN_SCROLL_HEIGHT_DP))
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

    // ---- Crosshair target markers (Single + Split T1/T2/T3) ----

    private fun toggleMarkerPlacement(slot: TargetSlot) {
        val marker = targetMarkers[slot] ?: return
        if (marker.state == TargetState.EDITING) {
            lockMarker(slot, restorePanel = true)
        } else {
            showOrEditMarker(slot)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOrEditMarker(slot: TargetSlot) {
        val wm = windowManager ?: return
        val marker = targetMarkers[slot] ?: return

        // If another marker is currently being edited, lock it first without reopening the panel yet.
        val previousEditing = activeEditingSlot
        if (previousEditing != null && previousEditing != slot) {
            lockMarker(previousEditing, restorePanel = false)
        } else if (previousEditing == null) {
            restoreExpandedAfterPlacement = !isCollapsed
        }

        val sizePx = dpToPx(CROSSHAIR_SIZE_DP)
        val halfSize = sizePx / 2
        val (screenW, screenH) = getRealScreenSize()

        val defaultYOffset = when (slot) {
            TargetSlot.SINGLE -> 0f
            TargetSlot.T1 -> -dpToPx(64).toFloat()
            TargetSlot.T2 -> 0f
            TargetSlot.T3 -> dpToPx(64).toFloat()
        }
        val initialCenterX = if (marker.hasCoordinates) marker.rawX else (screenW / 2f)
        val initialCenterY = if (marker.hasCoordinates) marker.rawY else ((screenH / 2f) + defaultYOffset)
        val targetX = (initialCenterX - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenW - halfSize).coerceAtLeast(-halfSize))
        val targetY = (initialCenterY - halfSize).roundToInt()
            .coerceIn(-halfSize, (screenH - halfSize).coerceAtLeast(-halfSize))

        val existingView = marker.view
        val existingParams = marker.params
        if (existingView != null && existingParams != null) {
            existingParams.flags = CROSSHAIR_EDITING_FLAGS
            existingParams.x = targetX
            existingParams.y = targetY
            existingView.label = slot.label
            existingView.mode = CrosshairView.Mode.EDITING
            existingView.visibility = View.VISIBLE
            runCatching { wm.updateViewLayout(existingView, existingParams) }
        } else {
            val view = CrosshairView(this).apply {
                label = slot.label
                mode = CrosshairView.Mode.EDITING
            }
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
            installCrosshairTouchListener(marker, view, wm, params)
            val added = runCatching { wm.addView(view, params) }.isSuccess
            if (!added) return
            marker.view = view
            marker.params = params
        }

        marker.state = TargetState.EDITING
        marker.hasCoordinates = true
        marker.rawX = initialCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        marker.rawY = initialCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        activeEditingSlot = slot
        if (slot != TargetSlot.SINGLE) {
            lastSplitInspectedSlot = slot
        }

        // Auto-collapse overlay into compact 1-line pill while placing target pin.
        setCollapsed(true)
        updateMarkerVisibilities()
        updateTargetUi()
        updatePillUi()

        marker.view?.post {
            syncMarkerCenterFromScreen(marker)
            updateTargetUi()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installCrosshairTouchListener(
        marker: TargetMarkerState,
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
            if (marker.state != TargetState.EDITING) return@setOnTouchListener false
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
                        if (marker.view === v) {
                            runCatching { wm.updateViewLayout(v, params) }
                            syncMarkerCenterFromScreen(marker)
                            updateTargetUi()
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        syncMarkerCenterFromScreen(marker)
                        updateTargetUi()
                    } else {
                        v.performClick()
                        lockMarker(marker.slot, restorePanel = true)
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

    private fun lockMarker(slot: TargetSlot, restorePanel: Boolean) {
        val marker = targetMarkers[slot] ?: return
        val view = marker.view ?: return
        syncMarkerCenterFromScreen(marker)
        marker.hasCoordinates = true
        marker.state = TargetState.LOCKED
        view.mode = CrosshairView.Mode.LOCKED
        setMarkerPassThrough(marker, true)
        if (activeEditingSlot == slot) {
            activeEditingSlot = null
        }
        updateMarkerVisibilities()
        updateTargetUi()

        if (restorePanel && restoreExpandedAfterPlacement) {
            restoreExpandedAfterPlacement = false
            setCollapsed(false)
        }
        updatePillUi()
    }

    private fun setMarkerPassThrough(marker: TargetMarkerState, passThrough: Boolean) {
        val view = marker.view ?: return
        val params = marker.params ?: return
        val wm = windowManager ?: return
        val targetFlags = if (passThrough) CROSSHAIR_PASSTHROUGH_FLAGS else CROSSHAIR_EDITING_FLAGS
        if (params.flags != targetFlags) {
            params.flags = targetFlags
            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    private fun setAllActiveMarkersRunning(running: Boolean) {
        targetMarkers.values.forEach { marker ->
            val view = marker.view ?: return@forEach
            if (marker.state == TargetState.LOCKED) {
                view.mode = if (running) CrosshairView.Mode.RUNNING else CrosshairView.Mode.LOCKED
                setMarkerPassThrough(marker, true)
            }
        }
    }

    private fun updateMarkerVisibilities() {
        val isSplit = clickMode == ClickMode.SPLIT
        targetMarkers.values.forEach { marker ->
            val view = marker.view ?: return@forEach
            val shouldShow = when {
                marker.state == TargetState.NONE -> false
                marker.state == TargetState.EDITING -> true
                marker.slot == TargetSlot.SINGLE -> !isSplit
                else -> isSplit && splitPinsVisible
            }
            view.visibility = if (shouldShow) View.VISIBLE else View.GONE
            if (marker.state != TargetState.EDITING) {
                setMarkerPassThrough(marker, true)
            }
        }
    }

    private fun syncMarkerCenterFromScreen(marker: TargetMarkerState) {
        val view = marker.view ?: return
        val params = marker.params ?: return
        val (screenW, screenH) = getRealScreenSize()
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height
        val rawCenterX = loc[0] + (width / 2f)
        val rawCenterY = loc[1] + (height / 2f)
        marker.rawX = rawCenterX.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        marker.rawY = rawCenterY.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
    }

    private fun removeAllCrosshairs() {
        val wm = windowManager
        targetMarkers.values.forEach { marker ->
            val view = marker.view
            if (view != null && wm != null) {
                runCatching { wm.removeView(view) }
            }
            marker.view = null
            marker.params = null
            marker.state = TargetState.NONE
            marker.hasCoordinates = false
            marker.rawX = 0f
            marker.rawY = 0f
        }
        activeEditingSlot = null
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
        val isIdle = runPhase == RunPhase.IDLE

        // Single / Repeat target row
        targetMarkers[TargetSlot.SINGLE]?.let { single ->
            val coordText = targetCoordText
            val button = setTargetButton
            val xInt = single.rawX.roundToInt()
            val yInt = single.rawY.roundToInt()
            if (coordText != null) {
                when (single.state) {
                    TargetState.NONE -> {
                        coordText.text = getString(R.string.overlay_target_unset)
                        coordText.setTextColor(
                            MaterialColors.getColor(coordText, com.google.android.material.R.attr.colorOnSurfaceVariant)
                        )
                    }

                    TargetState.EDITING -> {
                        coordText.text = getString(R.string.overlay_target_editing, xInt, yInt)
                        coordText.setTextColor(COLOR_CYAN)
                    }

                    TargetState.LOCKED -> {
                        coordText.text = getString(R.string.overlay_target_locked, xInt, yInt)
                        coordText.setTextColor(COLOR_GREEN)
                    }
                }
            }
            if (button != null) {
                button.text = getString(
                    if (single.state == TargetState.EDITING) R.string.overlay_lock_target else R.string.overlay_set_target
                )
                button.isEnabled = isIdle
            }
        }

        // Split target rows
        updateSplitTargetRow(TargetSlot.T1, splitT1CoordText, splitT1SetButton, isIdle)
        updateSplitTargetRow(TargetSlot.T2, splitT2CoordText, splitT2SetButton, isIdle)
        updateSplitTargetRow(TargetSlot.T3, splitT3CoordText, splitT3SetButton, isIdle)

        splitPinsToggleButton?.setText(
            if (splitPinsVisible) R.string.overlay_split_pins_hide else R.string.overlay_split_pins_show
        )
    }

    private fun updateSplitTargetRow(
        slot: TargetSlot,
        coordView: MaterialTextView?,
        button: MaterialButton?,
        isIdle: Boolean
    ) {
        val marker = targetMarkers[slot] ?: return
        val xInt = marker.rawX.roundToInt()
        val yInt = marker.rawY.roundToInt()
        if (coordView != null) {
            when (marker.state) {
                TargetState.NONE -> {
                    coordView.setText(R.string.overlay_split_coord_unset)
                    coordView.setTextColor(
                        MaterialColors.getColor(coordView, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    )
                }

                TargetState.EDITING -> {
                    coordView.text = getString(R.string.overlay_split_coord_editing, xInt, yInt)
                    coordView.setTextColor(COLOR_CYAN)
                }

                TargetState.LOCKED -> {
                    coordView.text = getString(R.string.overlay_split_coord_locked, xInt, yInt)
                    coordView.setTextColor(COLOR_GREEN)
                }
            }
        }
        if (button != null) {
            button.setText(
                if (marker.state == TargetState.EDITING) R.string.overlay_split_lock else R.string.overlay_split_set
            )
            button.isEnabled = isIdle
        }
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

        val parsedTime = parseTargetTimeFromFields()
        if (parsedTime == null) {
            showStatusError(getString(R.string.overlay_status_invalid_time))
            return
        }

        val mode = clickMode
        var intervalMs = 0L
        var durationMs = 0L
        var strokeDurationMs = ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS
        var splitConfig: SplitConfig? = null

        when (mode) {
            ClickMode.SINGLE -> {
                val single = targetMarkers[TargetSlot.SINGLE]
                if (single == null || !single.hasCoordinates || single.state != TargetState.LOCKED) {
                    showStatusError(getString(R.string.overlay_status_target_required))
                    return
                }
            }

            ClickMode.REPEAT -> {
                val single = targetMarkers[TargetSlot.SINGLE]
                if (single == null || !single.hasCoordinates || single.state != TargetState.LOCKED) {
                    showStatusError(getString(R.string.overlay_status_target_required))
                    return
                }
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
                strokeDurationMs = ClickSchedule.computeSafeStrokeDurationMs(parsedInterval)
            }

            ClickMode.SPLIT -> {
                val t1 = targetMarkers[TargetSlot.T1]
                val t2 = targetMarkers[TargetSlot.T2]
                val t3 = targetMarkers[TargetSlot.T3]
                val allLocked = listOf(t1, t2, t3).all {
                    it != null && it.hasCoordinates && it.state == TargetState.LOCKED
                }
                if (!allLocked) {
                    showStatusError(getString(R.string.overlay_status_split_targets_required))
                    return
                }
                val validated = parseSplitConfigOrReportError() ?: return
                splitConfig = validated
                persistSplitConfig(validated)
            }
        }

        val resolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = parsedTime,
            nowInternetEpochMs = nowInternetMs,
            zoneId = ZoneId.systemDefault()
        )
        val endEpochMs = resolved.targetEpochMs + durationMs

        probeJob?.cancel()
        probeJob = null
        isProbing = false
        restoreExpandedAfterPlacement = false

        // Always switch all active markers to FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE while armed/running.
        setAllActiveMarkersRunning(true)

        activeRunMode = mode
        activeSplitConfig = splitConfig
        splitStage = if (mode == ClickMode.SPLIT) SplitStage.ARMED else SplitStage.NONE
        armedTarget = resolved
        val runToken = runGeneration.incrementAndGet()
        tapsDispatched.set(0)
        runPhase = RunPhase.ARMED
        lastStatusMessage = null
        lastStatusIsError = false

        // Auto-collapse panel into compact 1-line pill when Arm/Start is tapped.
        setCollapsed(true)
        updateRunUi()
        updateRunStatusLine(nowInternetMs)

        val singleMarker = targetMarkers[TargetSlot.SINGLE]
        val t1Marker = targetMarkers[TargetSlot.T1]
        val t2Marker = targetMarkers[TargetSlot.T2]
        val t3Marker = targetMarkers[TargetSlot.T3]
        val targetX = singleMarker?.rawX ?: 0f
        val targetY = singleMarker?.rawY ?: 0f
        val t1X = t1Marker?.rawX ?: 0f
        val t1Y = t1Marker?.rawY ?: 0f
        val t2X = t2Marker?.rawX ?: 0f
        val t2Y = t2Marker?.rawY ?: 0f
        val t3X = t3Marker?.rawX ?: 0f
        val t3Y = t3Marker?.rawY ?: 0f

        runJob?.cancel()
        runJob = scope.launch(Dispatchers.Default) {
            var finishedNormally = false
            var splitOutcome: SplitOutcome? = null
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

                when (mode) {
                    ClickMode.SINGLE -> {
                        if (dispatchTap(targetX, targetY, strokeDurationMs)) {
                            tapsDispatched.incrementAndGet()
                        }
                        finishedNormally = true
                    }

                    ClickMode.REPEAT -> {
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

                    ClickMode.SPLIT -> {
                        val cfg = splitConfig ?: return@launch
                        splitOutcome = executeSplitSequence(
                            runToken = runToken,
                            config = cfg,
                            t1X = t1X,
                            t1Y = t1Y,
                            t2X = t2X,
                            t2Y = t2Y,
                            t3X = t3X,
                            t3Y = t3Y
                        )
                        finishedNormally = splitOutcome != null
                    }
                }
            } catch (_: CancellationException) {
                // Stopped by user, service interrupt, or overlay close.
            } finally {
                val totalTaps = tapsDispatched.get()
                if (finishedNormally) {
                    mainHandler.post {
                        if (runGeneration.get() == runToken && overlayView != null) {
                            val outcome = splitOutcome
                            if (outcome != null) {
                                completeSplitRun(outcome)
                            } else {
                                completeRun(totalTaps)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeSplitSequence(
        runToken: Int,
        config: SplitConfig,
        t1X: Float,
        t1Y: Float,
        t2X: Float,
        t2Y: Float,
        t3X: Float,
        t3Y: Float
    ): SplitOutcome? {
        // Step 1: T1 (Claim) - 1 tap or configured burst (1-5).
        postSplitStage(runToken, SplitStage.T1)
        val t1StrokeMs = if (config.t1TapCount > 1) {
            ClickSchedule.computeSafeStrokeDurationMs(config.t1IntervalMs)
        } else {
            ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS
        }

        val t1StartElapsed = SystemClock.elapsedRealtime()
        for (i in 0 until config.t1TapCount) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null
            if (i > 0) {
                val nextTapElapsed = t1StartElapsed + (i * config.t1IntervalMs)
                val waitMs = nextTapElapsed - SystemClock.elapsedRealtime()
                if (waitMs > 0L) {
                    delay(waitMs)
                }
            }
            awaitGestureIdle(t1StrokeMs + 120L)
            if (dispatchTap(t1X, t1Y, t1StrokeMs)) {
                tapsDispatched.incrementAndGet()
            }
        }
        awaitGestureIdle(t1StrokeMs + 120L)

        // Step 2: T1 -> T2 Handoff Delay.
        if (config.handoffDelayMs > 0L) {
            postSplitStage(runToken, SplitStage.HANDOFF)
            delay(config.handoffDelayMs)
        }
        if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null

        // Step 3: T2 (Enter) - single tap.
        postSplitStage(runToken, SplitStage.T2)
        awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
        if (dispatchTap(t2X, t2Y, ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS)) {
            tapsDispatched.incrementAndGet()
        }
        awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)

        // Step 4: Wait condition between T2 and T3.
        postSplitStage(runToken, SplitStage.WAITING_T3)
        if (config.t2ToT3Mode == T2ToT3Mode.WAIT_TEXT) {
            val deadlineElapsedMs = SystemClock.elapsedRealtime() + config.waitTimeoutMs
            val tracker = PriceWaitTracker(
                waitPrice = config.waitPrice,
                maxPriceRp = config.maxPriceRp
            )
            var currentWaitStage = SplitStage.WAITING_T3
            var ready = false

            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                val currentWindows = runCatching { windows }.getOrNull().orEmpty()
                val snapshot = NodeInspector.scanCheckoutWindows(
                    windows = currentWindows,
                    targetPackage = NodeInspector.SHOPEE_LITE_PACKAGE,
                    targetText = config.waitText,
                    collectPrices = config.waitPrice
                )
                val evaluation = tracker.evaluate(snapshot, SystemClock.elapsedRealtime())

                when (evaluation.decision) {
                    WaitTextDecision.WAIT_BUTTON -> {
                        if (currentWaitStage != SplitStage.WAITING_T3) {
                            currentWaitStage = SplitStage.WAITING_T3
                            postSplitStage(runToken, SplitStage.WAITING_T3)
                        }
                    }

                    WaitTextDecision.WAIT_PRICE -> {
                        if (currentWaitStage != SplitStage.WAITING_PRICE) {
                            currentWaitStage = SplitStage.WAITING_PRICE
                            postSplitStage(runToken, SplitStage.WAITING_PRICE)
                        }
                    }

                    WaitTextDecision.ABORT_PRICE_TOO_HIGH -> {
                        return SplitOutcome.AbortedPriceTooHigh(evaluation.observedPrice ?: 0L)
                    }

                    WaitTextDecision.READY -> {
                        if (config.postDetectDelayMs > 0L) {
                            delay(config.postDetectDelayMs)
                            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null
                            val postDelayWindows = runCatching { windows }.getOrNull().orEmpty()
                            val loadingReappeared = NodeInspector.hasLoadingTextInPackage(
                                windows = postDelayWindows,
                                targetPackage = NodeInspector.SHOPEE_LITE_PACKAGE
                            )
                            if (loadingReappeared) {
                                if (SystemClock.elapsedRealtime() >= deadlineElapsedMs) {
                                    break
                                }
                                delay(SPLIT_WAIT_POLL_MS)
                                continue
                            }
                        }
                        ready = true
                        break
                    }
                }

                if (SystemClock.elapsedRealtime() >= deadlineElapsedMs) {
                    break
                }
                delay(SPLIT_WAIT_POLL_MS)
            }
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null
            if (!ready) {
                return SplitOutcome.TimedOut(
                    watchText = config.waitText,
                    waitingForPrice = currentWaitStage == SplitStage.WAITING_PRICE
                )
            }
        } else {
            if (config.fixedDelayMs > 0L) {
                delay(config.fixedDelayMs)
            }
        }

        if (!kotlinx.coroutines.currentCoroutineContext().isActive) return null

        // Step 5: T3 (Order) - single tap.
        awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
        if (dispatchTap(t3X, t3Y, ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS)) {
            tapsDispatched.incrementAndGet()
        }
        return SplitOutcome.Completed(tapsDispatched.get())
    }

    private fun postSplitStage(runToken: Int, stage: SplitStage) {
        mainHandler.post {
            if (runGeneration.get() == runToken && runPhase != RunPhase.IDLE && overlayView != null) {
                splitStage = stage
                updateRunStatusLine(ntpClient.currentInternetTimeMs())
                updatePillUi()
            }
        }
    }

    private suspend fun awaitGestureIdle(maxWaitMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        while (gestureInFlight.get() && SystemClock.elapsedRealtime() < deadline) {
            delay(GESTURE_POLL_MS)
        }
    }

    private fun parseSplitConfigOrReportError(): SplitConfig? {
        val t1Count = ClickSchedule.parseT1TapCount(splitT1CountInput?.text?.toString().orEmpty())
        if (t1Count == null) {
            showStatusError(getString(R.string.overlay_status_invalid_split_count))
            return null
        }
        val t1IntervalMs = ClickSchedule.parseBoundedLong(
            splitT1IntervalInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_T1_INTERVAL_MS,
            SplitConfig.MAX_T1_INTERVAL_MS
        )
        if (t1IntervalMs == null) {
            showStatusError(getString(R.string.overlay_status_invalid_split_interval))
            return null
        }
        val handoffDelayMs = ClickSchedule.parseBoundedLong(
            splitHandoffInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_HANDOFF_DELAY_MS,
            SplitConfig.MAX_HANDOFF_DELAY_MS
        )
        if (handoffDelayMs == null) {
            showStatusError(getString(R.string.overlay_status_invalid_split_handoff))
            return null
        }
        val waitText = splitWaitTextInput?.text?.toString().orEmpty().trim()
        val waitPrice = splitWaitPriceCheckbox?.isChecked ?: SplitConfig.DEFAULT_WAIT_PRICE
        val maxPriceRaw = splitMaxPriceInput?.text?.toString().orEmpty().trim()
        val parsedMaxPriceRp: Long? = if (maxPriceRaw.isEmpty()) {
            null
        } else {
            ClickSchedule.parseBoundedLong(
                maxPriceRaw,
                SplitConfig.MIN_MAX_PRICE_RP,
                SplitConfig.MAX_MAX_PRICE_RP
            )
        }
        val postDetectDelayMs = ClickSchedule.parseBoundedLong(
            splitPostDetectInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_POST_DETECT_DELAY_MS,
            SplitConfig.MAX_POST_DETECT_DELAY_MS
        )
        val waitTimeoutMs = ClickSchedule.parseBoundedLong(
            splitTimeoutInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_WAIT_TIMEOUT_MS,
            SplitConfig.MAX_WAIT_TIMEOUT_MS
        )
        val fixedDelayMs = ClickSchedule.parseBoundedLong(
            splitFixedDelayInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_FIXED_DELAY_MS,
            SplitConfig.MAX_FIXED_DELAY_MS
        )

        if (splitT2ToT3Mode == T2ToT3Mode.WAIT_TEXT) {
            if (waitText.isEmpty()) {
                showStatusError(getString(R.string.overlay_status_invalid_split_watch_text))
                return null
            }
            if (waitPrice && maxPriceRaw.isNotEmpty() && parsedMaxPriceRp == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_max_price))
                return null
            }
            if (postDetectDelayMs == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_post_detect))
                return null
            }
            if (waitTimeoutMs == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_timeout))
                return null
            }
        } else {
            if (fixedDelayMs == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_fixed_delay))
                return null
            }
        }

        return SplitConfig(
            t1TapCount = t1Count,
            t1IntervalMs = t1IntervalMs,
            handoffDelayMs = handoffDelayMs,
            t2ToT3Mode = splitT2ToT3Mode,
            waitText = waitText.ifEmpty { SplitConfig.DEFAULT_WAIT_TEXT },
            waitPrice = waitPrice,
            maxPriceRp = parsedMaxPriceRp,
            postDetectDelayMs = postDetectDelayMs ?: SplitConfig.DEFAULT_POST_DETECT_DELAY_MS,
            waitTimeoutMs = waitTimeoutMs ?: SplitConfig.DEFAULT_WAIT_TIMEOUT_MS,
            fixedDelayMs = fixedDelayMs ?: SplitConfig.DEFAULT_FIXED_DELAY_MS
        )
    }

    private fun persistSplitConfig(config: SplitConfig) {
        val editor = prefs.edit()
            .putInt(KEY_SPLIT_T1_COUNT, config.t1TapCount)
            .putLong(KEY_SPLIT_T1_INTERVAL_MS, config.t1IntervalMs)
            .putLong(KEY_SPLIT_HANDOFF_MS, config.handoffDelayMs)
            .putString(KEY_SPLIT_T2_T3_MODE, config.t2ToT3Mode.name)
            .putString(KEY_SPLIT_WAIT_TEXT, config.waitText)
            .putBoolean(KEY_SPLIT_WAIT_PRICE, config.waitPrice)
            .putLong(KEY_SPLIT_POST_DETECT_MS, config.postDetectDelayMs)
            .putLong(KEY_SPLIT_TIMEOUT_MS, config.waitTimeoutMs)
            .putLong(KEY_SPLIT_FIXED_DELAY_MS, config.fixedDelayMs)
        if (config.maxPriceRp != null) {
            editor.putLong(KEY_SPLIT_MAX_PRICE_RP, config.maxPriceRp)
        } else {
            editor.remove(KEY_SPLIT_MAX_PRICE_RP)
        }
        editor.apply()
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
        activeSplitConfig = null
        runPhase = RunPhase.IDLE
        splitStage = SplitStage.NONE
        setAllActiveMarkersRunning(false)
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

    private fun completeSplitRun(outcome: SplitOutcome) {
        runJob = null
        armedTarget = null
        activeSplitConfig = null
        runPhase = RunPhase.IDLE
        setAllActiveMarkersRunning(false)
        when (outcome) {
            is SplitOutcome.Completed -> {
                splitStage = SplitStage.DONE
                lastStatusMessage = getString(R.string.overlay_status_split_done, outcome.totalTaps)
                lastStatusIsError = false
            }

            is SplitOutcome.AbortedPriceTooHigh -> {
                splitStage = SplitStage.ABORTED
                lastStatusMessage = getString(
                    R.string.overlay_status_split_abort_price,
                    NodeInspector.formatRupiah(outcome.priceRp)
                )
                lastStatusIsError = true
            }

            is SplitOutcome.TimedOut -> {
                splitStage = SplitStage.TIMED_OUT
                lastStatusMessage = if (outcome.waitingForPrice) {
                    getString(R.string.overlay_status_split_timeout_price)
                } else {
                    getString(R.string.overlay_status_split_timeout, outcome.watchText)
                }
                lastStatusIsError = true
            }
        }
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
        activeSplitConfig = null
        runPhase = RunPhase.IDLE
        splitStage = SplitStage.NONE

        setAllActiveMarkersRunning(false)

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
                    activeRunMode == ClickMode.SPLIT && target.isNextDay -> getString(
                        R.string.overlay_status_armed_split_tomorrow,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )

                    activeRunMode == ClickMode.SPLIT -> getString(
                        R.string.overlay_status_armed_split_today,
                        target.formattedTarget,
                        target.zoneLabel,
                        remaining
                    )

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
                statusView.text = if (activeRunMode == ClickMode.SPLIT) {
                    val cfg = activeSplitConfig
                    when (splitStage) {
                        SplitStage.T1 -> getString(
                            R.string.overlay_status_split_t1,
                            cfg?.t1TapCount ?: 1
                        )

                        SplitStage.HANDOFF -> getString(
                            R.string.overlay_status_split_handoff,
                            cfg?.handoffDelayMs ?: 0L
                        )

                        SplitStage.T2 -> getString(R.string.overlay_status_split_t2)

                        SplitStage.WAITING_T3 -> {
                            if (cfg?.t2ToT3Mode == T2ToT3Mode.WAIT_TEXT) {
                                getString(R.string.overlay_status_split_wait_text, cfg.waitText)
                            } else {
                                getString(R.string.overlay_status_split_wait_fixed, cfg?.fixedDelayMs ?: 0L)
                            }
                        }

                        SplitStage.WAITING_PRICE -> {
                            val maxPrice = cfg?.maxPriceRp
                            if (maxPrice != null) {
                                getString(
                                    R.string.overlay_status_split_wait_price_max,
                                    NodeInspector.formatRupiah(maxPrice)
                                )
                            } else {
                                getString(R.string.overlay_status_split_wait_price)
                            }
                        }

                        else -> getString(R.string.overlay_status_running, tapsDispatched.get())
                    }
                } else if (activeRunMode == ClickMode.SINGLE) {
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
        val checkedId = when (clickMode) {
            ClickMode.SINGLE -> R.id.modeSingleButton
            ClickMode.REPEAT -> R.id.modeRepeatButton
            ClickMode.SPLIT -> R.id.modeSplitButton
        }
        clickModeToggle?.let { toggle ->
            if (toggle.checkedButtonId != checkedId) {
                toggle.check(checkedId)
            }
        }
        repeatOptionsRow?.visibility = if (clickMode == ClickMode.REPEAT) View.VISIBLE else View.GONE
        singleTargetRow?.visibility = if (clickMode == ClickMode.SPLIT) View.GONE else View.VISIBLE
        splitOptionsContainer?.visibility = if (clickMode == ClickMode.SPLIT) View.VISIBLE else View.GONE
    }

    private fun applySplitT2T3ModeUi() {
        val checkedId = if (splitT2ToT3Mode == T2ToT3Mode.FIXED_DELAY) {
            R.id.splitModeFixedDelayButton
        } else {
            R.id.splitModeWaitTextButton
        }
        splitT2T3Toggle?.let { toggle ->
            if (toggle.checkedButtonId != checkedId) {
                toggle.check(checkedId)
            }
        }
        splitWaitTextGroup?.visibility = if (splitT2ToT3Mode == T2ToT3Mode.WAIT_TEXT) View.VISIBLE else View.GONE
        splitFixedDelayGroup?.visibility = if (splitT2ToT3Mode == T2ToT3Mode.FIXED_DELAY) View.VISIBLE else View.GONE
    }

    private fun updateWaitPriceInputState() {
        val isIdle = runPhase == RunPhase.IDLE
        val waitPriceEnabled = splitWaitPriceCheckbox?.isChecked ?: SplitConfig.DEFAULT_WAIT_PRICE
        splitMaxPriceInput?.let { input ->
            input.isEnabled = isIdle && waitPriceEnabled
            input.alpha = if (waitPriceEnabled) 1.0f else 0.5f
        }
    }

    private fun updateRunUi() {
        val isIdle = runPhase == RunPhase.IDLE
        allInputs().forEach { it.isEnabled = isIdle }
        splitWaitPriceCheckbox?.isEnabled = isIdle
        updateWaitPriceInputState()
        modeSingleButton?.isEnabled = isIdle
        modeRepeatButton?.isEnabled = isIdle
        modeSplitButton?.isEnabled = isIdle
        splitModeWaitTextButton?.isEnabled = isIdle
        splitModeFixedDelayButton?.isEnabled = isIdle
        setTargetButton?.isEnabled = isIdle
        splitT1SetButton?.isEnabled = isIdle
        splitT2SetButton?.isEnabled = isIdle
        splitT3SetButton?.isEnabled = isIdle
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

        updatePillUi()
        updateRunStatusLine(ntpClient.currentInternetTimeMs())
    }

    private fun updatePillUi() {
        val isIdle = runPhase == RunPhase.IDLE
        val editing = activeEditingSlot

        val (dotColor, labelRes, labelColor) = when {
            runPhase == RunPhase.ARMED -> Triple(
                COLOR_AMBER,
                R.string.overlay_pill_armed,
                COLOR_AMBER
            )

            runPhase == RunPhase.RUNNING && activeRunMode == ClickMode.SPLIT -> when (splitStage) {
                SplitStage.T1 -> Triple(COLOR_GREEN, R.string.overlay_pill_split_t1, COLOR_GREEN)
                SplitStage.HANDOFF -> Triple(COLOR_AMBER, R.string.overlay_pill_split_handoff, COLOR_AMBER)
                SplitStage.T2 -> Triple(COLOR_GREEN, R.string.overlay_pill_split_t2, COLOR_GREEN)
                SplitStage.WAITING_T3 -> Triple(COLOR_AMBER, R.string.overlay_pill_split_wait, COLOR_AMBER)
                SplitStage.WAITING_PRICE -> Triple(COLOR_AMBER, R.string.overlay_pill_split_price, COLOR_AMBER)
                else -> Triple(COLOR_GREEN, R.string.overlay_pill_running, COLOR_GREEN)
            }

            runPhase == RunPhase.RUNNING -> Triple(
                COLOR_GREEN,
                R.string.overlay_pill_running,
                COLOR_GREEN
            )

            editing != null -> Triple(
                COLOR_CYAN,
                when (editing) {
                    TargetSlot.SINGLE -> R.string.overlay_pill_place_target
                    TargetSlot.T1 -> R.string.overlay_pill_place_t1
                    TargetSlot.T2 -> R.string.overlay_pill_place_t2
                    TargetSlot.T3 -> R.string.overlay_pill_place_t3
                },
                COLOR_CYAN
            )

            splitStage == SplitStage.DONE -> Triple(
                COLOR_GREEN,
                R.string.overlay_pill_split_done,
                COLOR_GREEN
            )

            splitStage == SplitStage.ABORTED -> Triple(
                collapsedStateLabel?.let {
                    MaterialColors.getColor(it, androidx.appcompat.R.attr.colorError)
                } ?: Color.RED,
                R.string.overlay_pill_split_abort,
                collapsedStateLabel?.let {
                    MaterialColors.getColor(it, androidx.appcompat.R.attr.colorError)
                } ?: Color.RED
            )

            splitStage == SplitStage.TIMED_OUT -> Triple(
                collapsedStateLabel?.let {
                    MaterialColors.getColor(it, androidx.appcompat.R.attr.colorError)
                } ?: Color.RED,
                R.string.overlay_pill_split_timeout,
                collapsedStateLabel?.let {
                    MaterialColors.getColor(it, androidx.appcompat.R.attr.colorError)
                } ?: Color.RED
            )

            else -> Triple(
                collapsedStatusDot?.let {
                    MaterialColors.getColor(it, com.google.android.material.R.attr.colorOutline)
                } ?: Color.GRAY,
                R.string.overlay_pill_idle,
                collapsedStateLabel?.let {
                    MaterialColors.getColor(it, com.google.android.material.R.attr.colorOnSurfaceVariant)
                } ?: Color.GRAY
            )
        }

        collapsedStatusDot?.let { dot ->
            ViewCompat.setBackgroundTintList(dot, ColorStateList.valueOf(dotColor))
        }
        collapsedStateLabel?.let { label ->
            label.setText(labelRes)
            label.setTextColor(labelColor)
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
    }

    // ---- Collapsible Tools drawer (Node Inspector + Network Probe) ----

    private fun setToolsExpanded(expanded: Boolean) {
        if (isToolsExpanded == expanded) return
        isToolsExpanded = expanded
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
        probeBaseLeadInput?.isEnabled = isIdle && !isProbing
        probeButton?.isEnabled = isIdle && !isProbing
        probeButton?.setText(
            if (isProbing) R.string.overlay_probe_probing else R.string.overlay_probe_action
        )
        applyLeadButton?.isEnabled = isIdle && !isProbing && lastProbeResult != null
        leadChip450?.isEnabled = isIdle
        leadChip500?.isEnabled = isIdle
        leadChip525?.isEnabled = isIdle
        leadChip550?.isEnabled = isIdle
    }

    private fun resolveMarkerForInspector(): TargetMarkerState? {
        return if (clickMode == ClickMode.SPLIT) {
            targetMarkers[lastSplitInspectedSlot]?.takeIf { it.hasCoordinates }
                ?: targetMarkers[TargetSlot.T1]?.takeIf { it.hasCoordinates }
                ?: targetMarkers[TargetSlot.T2]?.takeIf { it.hasCoordinates }
                ?: targetMarkers[TargetSlot.T3]?.takeIf { it.hasCoordinates }
        } else {
            targetMarkers[TargetSlot.SINGLE]?.takeIf { it.hasCoordinates }
        }
    }

    private fun inspectTargetNode() {
        val readoutView = inspectorReadoutText ?: return
        val marker = resolveMarkerForInspector()
        if (marker == null) {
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

        val xInt = marker.rawX.roundToInt()
        val yInt = marker.rawY.roundToInt()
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

    private fun currentProbeBaseMs(): Long {
        val parsed = NetworkProbe.parseBaseLeadMs(probeBaseLeadInput?.text?.toString().orEmpty())
        if (parsed != null) return parsed
        return prefs.getLong(KEY_PROBE_BASE_MS, NetworkProbe.DEFAULT_BASE_LEAD_MS)
            .coerceIn(NetworkProbe.MIN_BASE_LEAD_MS, NetworkProbe.MAX_BASE_LEAD_MS)
    }

    private fun triggerNetworkProbe() {
        val scope = serviceScope ?: return
        if (isProbing || runPhase != RunPhase.IDLE) return

        val rawUrl = probeUrlInput?.text?.toString().orEmpty()
        val baseMs = currentProbeBaseMs()
        prefs.edit().putLong(KEY_PROBE_BASE_MS, baseMs).apply()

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
                val probeOutcome = networkProbe.probe(rawUrl = rawUrl, baseMs = baseMs)
                probeOutcome.onSuccess { result ->
                    lastProbeResult = result.withBaseMs(currentProbeBaseMs())
                    probeReadoutText?.let { readout ->
                        readout.text = lastProbeResult?.formatSummary().orEmpty()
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
        val current = lastProbeResult ?: return
        val updated = current.withBaseMs(currentProbeBaseMs())
        lastProbeResult = updated
        probeReadoutText?.text = updated.formatSummary()
        applyLeadTimeMs(updated.suggestedLeadMs)
    }

    private fun applyLeadTimeMs(leadMs: Long) {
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

        // Preserve unadjusted base target time so tapping Apply or quick chips never double-subtracts.
        baseTargetTime = baseTime
        val adjusted = ClickSchedule.subtractLeadTime(baseTime, leadMs)
        setTargetTimeFields(adjusted)

        statusView?.let {
            it.text = getString(
                R.string.overlay_probe_applied,
                leadMs,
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
        private const val PREFS_NAME = "autoclick_prefs"
        private const val KEY_PROBE_BASE_MS = "probe_base_ms"
        private const val KEY_SPLIT_T1_COUNT = "split_t1_count"
        private const val KEY_SPLIT_T1_INTERVAL_MS = "split_t1_interval_ms"
        private const val KEY_SPLIT_HANDOFF_MS = "split_handoff_ms"
        private const val KEY_SPLIT_T2_T3_MODE = "split_t2_t3_mode"
        private const val KEY_SPLIT_WAIT_TEXT = "split_wait_text"
        private const val KEY_SPLIT_WAIT_PRICE = "split_wait_price"
        private const val KEY_SPLIT_MAX_PRICE_RP = "split_max_price_rp"
        private const val KEY_SPLIT_POST_DETECT_MS = "split_post_detect_ms"
        private const val KEY_SPLIT_TIMEOUT_MS = "split_timeout_ms"
        private const val KEY_SPLIT_FIXED_DELAY_MS = "split_fixed_delay_ms"

        private const val INITIAL_X_DP = 12
        private const val INITIAL_Y_DP = 72
        private const val CROSSHAIR_SIZE_DP = 56
        private const val OVERLAY_MAX_HEIGHT_RATIO = 0.40f
        private const val PANEL_CHROME_RESERVE_DP = 78
        private const val MIN_SCROLL_HEIGHT_DP = 110
        private const val CLOCK_TICK_INTERVAL_MS = 33L
        private const val WAIT_SLICE_MS = 500L
        private const val SPLIT_WAIT_POLL_MS = 25L
        private const val GESTURE_POLL_MS = 10L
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
