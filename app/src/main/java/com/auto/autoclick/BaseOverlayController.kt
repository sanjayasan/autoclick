package com.auto.autoclick

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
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
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Shared floating overlay shell used by all [OverlayKind] panel controllers.
 *
 * Centralizes:
 * - Collapsed 1-line pill + expanded drag header + close/collapse controls
 * - `MaxHeightScrollView` capped to ~40% of display height
 * - Dynamic `FLAG_NOT_FOCUSABLE` soft-keyboard handling for all `EditText` inputs
 * - SNTP internet clock ticker, sync UI, timezone badge, and 4-box start time input
 * - Collapsible `Tools` drawer (Node Inspector + Shopee Network Probe)
 * - Countdown arming loop anchored to monotonic `SystemClock.elapsedRealtime()`
 * - Shared [TargetMarkerOverlay] lifecycle and persisted coordinates per mode namespace
 */
abstract class BaseOverlayController(protected val host: OverlayHost) {

    enum class RunPhase {
        IDLE,
        ARMED,
        RUNNING
    }

    protected data class PillState(
        val dotColor: Int,
        val labelText: String,
        val labelColor: Int
    )

    protected interface PreparedRun
    protected interface RunOutcome

    abstract val kind: OverlayKind
    protected abstract val layoutResId: Int
    protected abstract val panelTitleRes: Int
    protected abstract val modePrefsName: String
    protected abstract val markerSlots: List<TargetSlot>

    protected val commonPrefs: SharedPreferences by lazy {
        host.getSharedPrefs(COMMON_PREFS_NAME)
    }

    protected val modePrefs: SharedPreferences by lazy {
        host.getSharedPrefs(modePrefsName)
    }

    protected lateinit var markers: TargetMarkerOverlay
        private set

    protected var overlayView: View? = null
        private set
    private var overlayParams: WindowManager.LayoutParams? = null
    private var isOverlayFocusable = false
    protected var isCollapsed = false
        private set
    private var isToolsExpanded = false
    private var restoreExpandedAfterPlacement = false
    private var pendingFocusClear: Runnable? = null
    private var copyFeedbackReset: Runnable? = null
    private var copyT1LogFeedbackReset: Runnable? = null

    private var lastInspectorReadout: String? = null
    private var lastProbeResult: NetworkProbeResult? = null
    private var isProbing = false
    private var baseTargetTime: LocalTime? = null
    private var isUpdatingTimeFieldsProgrammatically = false
    protected var isLoadingPrefs = false
        private set

    protected var runPhase = RunPhase.IDLE
        private set
    protected var armedTarget: ResolvedTarget? = null
        private set
    @Volatile
    protected var armedTargetElapsedMs: Long = 0L
        private set
    protected val runGeneration = AtomicInteger(0)
    protected val tapsDispatched = AtomicInteger(0)
    protected var lastStatusMessage: String? = null
    protected var lastStatusIsError = false
    private var lastHelperRefreshSecond = Long.MIN_VALUE

    private var clockTickerJob: Job? = null
    private var syncObserveJob: Job? = null
    private var syncJob: Job? = null
    private var probeJob: Job? = null
    private var runJob: Job? = null

    // Shared view references
    private var collapsedPill: View? = null
    private var collapsedStatusDot: View? = null
    private var collapsedClockText: MaterialTextView? = null
    private var collapsedStateLabel: MaterialTextView? = null
    private var collapsedActionButton: ImageButton? = null
    private var collapsedExpandButton: ImageButton? = null

    private var expandedContainer: View? = null
    private var overlayHeader: View? = null
    private var overlayTitleText: MaterialTextView? = null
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
    private var t1LogSection: View? = null
    private var copyT1LogButton: MaterialButton? = null
    private var t1LogSummaryText: MaterialTextView? = null

    private var runStatusText: MaterialTextView? = null
    private var startStopButton: MaterialButton? = null

    @SuppressLint("InflateParams")
    fun show(): Boolean {
        if (overlayView != null) return true

        markers = TargetMarkerOverlay(
            host = host,
            slots = markerSlots,
            onEditingStarted = { slot ->
                if (!isCollapsed) {
                    restoreExpandedAfterPlacement = true
                    setCollapsed(true)
                }
                onMarkerEditingStarted(slot)
                updateTargetUi()
                updatePillUi()
            },
            onLocked = { slot, restorePanel ->
                markers.getLockedCoordinates(slot)?.let { coords ->
                    persistMarkerCoordinates(slot, coords)
                }
                onMarkerLocked(slot, restorePanel)
                updateTargetUi()
                if (restorePanel && restoreExpandedAfterPlacement) {
                    restoreExpandedAfterPlacement = false
                    setCollapsed(false)
                }
                updatePillUi()
            },
            onUpdated = { slot ->
                markers.getCoordinates(slot)?.let { coords ->
                    if (markers.getState(slot) == TargetState.LOCKED) {
                        persistMarkerCoordinates(slot, coords)
                    }
                }
                onMarkerUpdated(slot)
                updateTargetUi()
            }
        )

        val themedContext = ContextThemeWrapper(host.serviceContext, R.style.Theme_AutoClick)
        val view = LayoutInflater.from(themedContext).inflate(layoutResId, null, false)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = host.dpToPx(INITIAL_X_DP)
            y = host.dpToPx(INITIAL_Y_DP)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }

        bindSharedViews(view)
        overlayTitleText?.setText(panelTitleRes)
        bindModeViews(view)

        isLoadingPrefs = true
        try {
            loadSharedSettings()
            loadModeSettings()
        } finally {
            isLoadingPrefs = false
        }

        installSharedInteractions(view, params)
        installModeInteractions()

        val added = runCatching {
            host.windowManager.addView(view, params)
        }.isSuccess
        if (!added) {
            clearModeViewRefs()
            clearSharedViewRefs()
            return false
        }

        overlayView = view
        overlayParams = params
        isOverlayFocusable = false
        isCollapsed = false
        isToolsExpanded = false
        restoreExpandedAfterPlacement = false
        lastInspectorReadout = null
        lastProbeResult = null
        isProbing = false
        baseTargetTime = null
        lastHelperRefreshSecond = Long.MIN_VALUE

        // Restore persisted target pins for this mode (locked & pass-through).
        restorePersistedMarkers()

        updateScrollMaxHeight()
        updateTimezoneBadge()
        applyCollapsedState()
        applyToolsExpandedState()
        updateSyncUi(host.ntpClient.state.value)
        updateTargetUi()
        updateRunUi()
        updateToolsUi()
        updateTargetTimeHelper(force = true)

        syncObserveJob?.cancel()
        syncObserveJob = host.scope.launch {
            host.ntpClient.state.collect { state ->
                updateSyncUi(state)
                if (state.status == NtpSyncStatus.SYNCED) {
                    maybePrefillDefaultTargetTime()
                    updateTimezoneBadge()
                    updateTargetTimeHelper(force = true)
                }
            }
        }

        startClockTicker()

        if (host.ntpClient.state.value.status == NtpSyncStatus.IDLE) {
            triggerSync()
        }

        view.post {
            updateScrollMaxHeight()
            clampOverlayToScreen()
        }
        return true
    }

    fun hide() {
        stopRun(interrupted = false, silent = true)
        clearInputFocusAndRestoreFlags()

        clockTickerJob?.cancel()
        clockTickerJob = null
        syncObserveJob?.cancel()
        syncObserveJob = null
        syncJob?.cancel()
        syncJob = null
        probeJob?.cancel()
        probeJob = null
        isProbing = false
        baseTargetTime = null
        restoreExpandedAfterPlacement = false
        pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
        pendingFocusClear = null
        copyFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyFeedbackReset = null
        copyT1LogFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyT1LogFeedbackReset = null

        if (::markers.isInitialized) {
            markers.removeAll()
        }

        val view = overlayView
        if (view != null) {
            runCatching { host.windowManager.removeView(view) }
        }
        overlayView = null
        overlayParams = null
        isOverlayFocusable = false
        clearModeViewRefs()
        clearSharedViewRefs()
    }

    fun onConfigurationChanged() {
        overlayView?.post {
            updateScrollMaxHeight()
            clampOverlayToScreen()
        }
    }

    fun stopRun(interrupted: Boolean, silent: Boolean = false) {
        val wasActive = runPhase != RunPhase.IDLE || runJob?.isActive == true
        runGeneration.incrementAndGet()
        runJob?.cancel()
        runJob = null
        armedTarget = null
        armedTargetElapsedMs = 0L
        runPhase = RunPhase.IDLE
        restoreExpandedAfterPlacement = false

        if (::markers.isInitialized) {
            markers.setAllRunning(false)
            markers.resetPendingRestore()
        }
        onRunStopped()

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
            updateSyncUi(host.ntpClient.state.value)
            updateTargetUi()
        }
    }

    // ---- Subclass hooks ----

    protected abstract fun bindModeViews(root: View)
    protected abstract fun clearModeViewRefs()
    protected abstract fun loadModeSettings()
    protected abstract fun installModeInteractions()
    protected abstract fun modeInputs(): List<EditText>
    protected abstract fun resolveMarkerForInspector(): TargetSlot?
    protected abstract fun prepareRun(): PreparedRun?
    protected open fun preSnapshotLeadMs(prepared: PreparedRun): Long = 0L
    protected open fun preSnapshotMinRemainingMs(prepared: PreparedRun): Long =
        ClickSchedule.PRE_SNAPSHOT_MIN_REMAINING_MS
    protected open suspend fun onBeforeTargetTime(
        runToken: Int,
        resolved: ResolvedTarget,
        prepared: PreparedRun,
        targetElapsedMs: Long
    ) {}
    protected open fun autoPostRunningBeforeExecute(prepared: PreparedRun): Boolean = true
    protected abstract suspend fun executeModeRun(
        runToken: Int,
        resolved: ResolvedTarget,
        prepared: PreparedRun
    ): RunOutcome?

    protected abstract fun onRunCompleted(outcome: RunOutcome)
    protected open fun onRunStopped() {}
    protected abstract fun updateModeUi(isIdle: Boolean)
    protected abstract fun updateModeTargetUi(isIdle: Boolean)
    protected abstract fun computeModePillState(): PillState?
    protected abstract fun formatArmedStatus(target: ResolvedTarget, remaining: String): String
    protected abstract fun formatRunningStatus(): String
    protected open fun onMarkerEditingStarted(slot: TargetSlot) {}
    protected open fun onMarkerLocked(slot: TargetSlot, restorePanel: Boolean) {}
    protected open fun onMarkerUpdated(slot: TargetSlot) {}
    protected open fun hasT1LogTool(): Boolean = false
    protected open fun getT1LogText(): String? = null
    protected open fun getT1LogSummary(): String? = null
    open fun onAccessibilityEvent(event: AccessibilityEvent) {}

    // ---- Helpers available to subclasses ----

    protected fun getString(resId: Int): String = host.serviceContext.getString(resId)

    protected fun getString(resId: Int, vararg args: Any): String =
        host.serviceContext.getString(resId, *args)

    protected fun colorAttr(view: View?, attrRes: Int, fallback: Int): Int {
        return if (view != null) MaterialColors.getColor(view, attrRes) else fallback
    }

    protected fun errorColor(view: View? = null): Int {
        return colorAttr(view ?: collapsedStateLabel ?: runStatusText, androidx.appcompat.R.attr.colorError, Color.RED)
    }

    protected fun showStatusError(message: String) {
        lastStatusMessage = message
        lastStatusIsError = true
        val statusView = runStatusText ?: return
        statusView.text = message
        statusView.setTextColor(errorColor(statusView))
        statusView.visibility = View.VISIBLE
    }

    protected fun notifyRunStarted(runToken: Int) {
        host.mainHandler.post {
            if (runGeneration.get() == runToken && runPhase == RunPhase.ARMED) {
                runPhase = RunPhase.RUNNING
                updateRunUi()
                updateRunStatusLine(host.ntpClient.currentInternetTimeMs())
            }
        }
    }

    protected fun postToMainIfActiveRun(runToken: Int, action: () -> Unit) {
        host.mainHandler.post {
            if (runGeneration.get() == runToken && runPhase != RunPhase.IDLE && overlayView != null) {
                action()
            }
        }
    }

    protected fun updateRunStatusLine(nowInternetMs: Long? = host.ntpClient.currentInternetTimeMs()) {
        val statusView = runStatusText ?: return
        when (runPhase) {
            RunPhase.ARMED -> {
                val target = armedTarget ?: return
                val remaining = if (nowInternetMs != null) {
                    ClickSchedule.formatCountdown(target.targetEpochMs - nowInternetMs)
                } else {
                    "--:--.-"
                }
                statusView.text = formatArmedStatus(target, remaining)
                statusView.setTextColor(COLOR_AMBER)
                statusView.visibility = View.VISIBLE
            }

            RunPhase.RUNNING -> {
                statusView.text = formatRunningStatus()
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
                            errorColor(statusView)
                        } else {
                            MaterialColors.getColor(
                                statusView,
                                com.google.android.material.R.attr.colorOnSurfaceVariant
                            )
                        }
                    )
                    statusView.visibility = View.VISIBLE
                }
            }
        }
    }

    protected fun updatePillUi() {
        val isIdle = runPhase == RunPhase.IDLE
        val editing = if (::markers.isInitialized) markers.getActiveEditingSlot() else null

        val pillState = when {
            runPhase == RunPhase.ARMED -> PillState(
                dotColor = COLOR_AMBER,
                labelText = getString(R.string.overlay_pill_armed),
                labelColor = COLOR_AMBER
            )

            editing != null -> PillState(
                dotColor = COLOR_CYAN,
                labelText = getString(
                    when (editing) {
                        TargetSlot.SINGLE -> R.string.overlay_pill_place_target
                        TargetSlot.T1 -> R.string.overlay_pill_place_t1
                        TargetSlot.T2 -> R.string.overlay_pill_place_t2
                        TargetSlot.T3 -> R.string.overlay_pill_place_t3
                    }
                ),
                labelColor = COLOR_CYAN
            )

            else -> computeModePillState() ?: PillState(
                dotColor = colorAttr(
                    collapsedStatusDot,
                    com.google.android.material.R.attr.colorOutline,
                    Color.GRAY
                ),
                labelText = getString(R.string.overlay_pill_idle),
                labelColor = colorAttr(
                    collapsedStateLabel,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    Color.GRAY
                )
            )
        }

        collapsedStatusDot?.let { dot ->
            ViewCompat.setBackgroundTintList(dot, ColorStateList.valueOf(pillState.dotColor))
        }
        collapsedStateLabel?.let { label ->
            label.text = pillState.labelText
            label.setTextColor(pillState.labelColor)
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

    protected fun updateTargetUi() {
        val isIdle = runPhase == RunPhase.IDLE
        updateModeTargetUi(isIdle)
    }

    protected fun requestClampToScreen() {
        overlayView?.post { clampOverlayToScreen() }
    }

    protected fun requestLayoutRefresh() {
        overlayView?.post {
            updateScrollMaxHeight()
            clampOverlayToScreen()
        }
    }

    protected fun formatAndStyleCoordView(
        slot: TargetSlot,
        coordView: MaterialTextView?,
        button: MaterialButton?,
        isIdle: Boolean,
        unsetRes: Int,
        editingRes: Int,
        lockedRes: Int,
        setRes: Int,
        lockRes: Int
    ) {
        val state = markers.getState(slot)
        val coords = markers.getCoordinates(slot)
        val xInt = coords?.rawX?.roundToInt() ?: 0
        val yInt = coords?.rawY?.roundToInt() ?: 0

        if (coordView != null) {
            when (state) {
                TargetState.NONE -> {
                    coordView.setText(unsetRes)
                    coordView.setTextColor(
                        MaterialColors.getColor(
                            coordView,
                            com.google.android.material.R.attr.colorOnSurfaceVariant
                        )
                    )
                }

                TargetState.EDITING -> {
                    coordView.text = getString(editingRes, xInt, yInt)
                    coordView.setTextColor(COLOR_CYAN)
                }

                TargetState.LOCKED -> {
                    coordView.text = getString(lockedRes, xInt, yInt)
                    coordView.setTextColor(COLOR_GREEN)
                }
            }
        }
        if (button != null) {
            button.setText(if (state == TargetState.EDITING) lockRes else setRes)
            button.isEnabled = isIdle
        }
    }

    protected fun clearInputFocusAndRestoreFlags() {
        pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
        pendingFocusClear = null

        val inputs = allInputs()
        val focusedView = inputs.firstOrNull { it.hasFocus() } ?: overlayView

        inputs.forEach { it.clearFocus() }
        focusedView?.let { hideSoftKeyboard(it) }
        setOverlayFocusable(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    protected fun installInputFocusHandling(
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
                    pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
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
                pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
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
                        pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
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

    // ---- Private shared implementation ----

    private fun bindSharedViews(root: View) {
        collapsedPill = root.findViewById(R.id.collapsedPill)
        collapsedStatusDot = root.findViewById(R.id.collapsedStatusDot)
        collapsedClockText = root.findViewById(R.id.collapsedClockText)
        collapsedStateLabel = root.findViewById(R.id.collapsedStateLabel)
        collapsedActionButton = root.findViewById(R.id.collapsedActionButton)
        collapsedExpandButton = root.findViewById(R.id.collapsedExpandButton)

        expandedContainer = root.findViewById(R.id.expandedContainer)
        overlayHeader = root.findViewById(R.id.overlayHeader)
        overlayTitleText = root.findViewById(R.id.overlayTitleText)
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
        t1LogSection = root.findViewById(R.id.t1LogSection)
        copyT1LogButton = root.findViewById(R.id.copyT1LogButton)
        t1LogSummaryText = root.findViewById(R.id.t1LogSummaryText)

        runStatusText = root.findViewById(R.id.runStatusText)
        startStopButton = root.findViewById(R.id.startStopButton)
    }

    private fun clearSharedViewRefs() {
        collapsedPill = null
        collapsedStatusDot = null
        collapsedClockText = null
        collapsedStateLabel = null
        collapsedActionButton = null
        collapsedExpandButton = null

        expandedContainer = null
        overlayHeader = null
        overlayTitleText = null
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
        t1LogSection = null
        copyT1LogButton = null
        t1LogSummaryText = null

        runStatusText = null
        startStopButton = null
    }

    private fun loadSharedSettings() {
        val savedBaseMs = commonPrefs.getLong(KEY_PROBE_BASE_MS, NetworkProbe.DEFAULT_BASE_LEAD_MS)
            .coerceIn(NetworkProbe.MIN_BASE_LEAD_MS, NetworkProbe.MAX_BASE_LEAD_MS)
        probeBaseLeadInput?.setText(savedBaseMs.toString())

        val savedUrl = commonPrefs.getString(KEY_PROBE_URL, NetworkProbe.DEFAULT_PROBE_URL)
            ?.takeIf { it.isNotBlank() }
            ?: NetworkProbe.DEFAULT_PROBE_URL
        probeUrlInput?.setText(savedUrl)

        val savedHour = modePrefs.getString(KEY_TARGET_HOUR, null)
        val savedMinute = modePrefs.getString(KEY_TARGET_MINUTE, null)
        val savedSecond = modePrefs.getString(KEY_TARGET_SECOND, null)
        val savedMillis = modePrefs.getString(KEY_TARGET_MILLIS, null)
        if (!savedHour.isNullOrEmpty() || !savedMinute.isNullOrEmpty()) {
            isUpdatingTimeFieldsProgrammatically = true
            try {
                targetHourInput?.setText(savedHour.orEmpty())
                targetMinuteInput?.setText(savedMinute.orEmpty())
                targetSecondInput?.setText(savedSecond.orEmpty())
                targetMillisInput?.setText(savedMillis.orEmpty())
            } finally {
                isUpdatingTimeFieldsProgrammatically = false
            }
        }
    }

    private fun persistTargetTimeFields() {
        modePrefs.edit()
            .putString(KEY_TARGET_HOUR, targetHourInput?.text?.toString().orEmpty())
            .putString(KEY_TARGET_MINUTE, targetMinuteInput?.text?.toString().orEmpty())
            .putString(KEY_TARGET_SECOND, targetSecondInput?.text?.toString().orEmpty())
            .putString(KEY_TARGET_MILLIS, targetMillisInput?.text?.toString().orEmpty())
            .apply()
    }

    private fun persistMarkerCoordinates(slot: TargetSlot, coords: TargetCoordinates) {
        val prefix = "pin_${slot.prefKey}_"
        modePrefs.edit()
            .putBoolean("${prefix}has", true)
            .putFloat("${prefix}x", coords.rawX)
            .putFloat("${prefix}y", coords.rawY)
            .apply()
    }

    private fun restorePersistedMarkers() {
        for (slot in markerSlots) {
            val prefix = "pin_${slot.prefKey}_"
            if (modePrefs.getBoolean("${prefix}has", false)) {
                val x = modePrefs.getFloat("${prefix}x", 0f)
                val y = modePrefs.getFloat("${prefix}y", 0f)
                markers.restoreLocked(slot, x, y)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installSharedInteractions(root: View, params: WindowManager.LayoutParams) {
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
            installOverlayDragListener(header, root, params) {
                clearInputFocusAndRestoreFlags()
            }
        }

        collapsedPill?.let { pill ->
            installOverlayDragListener(pill, root, params) {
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
                val editing = markers.getActiveEditingSlot()
                if (editing != null) {
                    markers.lock(editing, restorePanel = true)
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
            host.requestClose(kind)
        }

        syncButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            triggerSync()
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

        copyT1LogButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            copyT1Log()
        }

        startStopButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase == RunPhase.IDLE) {
                startRun()
            } else {
                stopRun(interrupted = false)
            }
        }

        targetHourInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetMinuteInput, padDigits = 2, maxVal = 23)
            input.doAfterTextChanged { onTargetTimeFieldChanged() }
        }
        targetMinuteInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetSecondInput, padDigits = 2, maxVal = 59)
            input.doAfterTextChanged { onTargetTimeFieldChanged() }
        }
        targetSecondInput?.let { input ->
            installInputFocusHandling(input, nextInput = targetMillisInput, padDigits = 2, maxVal = 59)
            input.doAfterTextChanged { onTargetTimeFieldChanged() }
        }
        targetMillisInput?.let { input ->
            installInputFocusHandling(input, nextInput = null, padDigits = 3, maxVal = 999)
            input.doAfterTextChanged { onTargetTimeFieldChanged() }
        }

        probeUrlInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val trimmed = editable?.toString().orEmpty().trim()
                if (trimmed.isNotEmpty()) {
                    commonPrefs.edit().putString(KEY_PROBE_URL, trimmed).apply()
                }
            }
        }

        probeBaseLeadInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val baseMs = NetworkProbe.parseBaseLeadMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                commonPrefs.edit().putLong(KEY_PROBE_BASE_MS, baseMs).apply()
                lastProbeResult?.let { current ->
                    val updated = current.withBaseMs(baseMs)
                    lastProbeResult = updated
                    probeReadoutText?.text = updated.formatSummary()
                }
            }
        }
    }

    private fun onTargetTimeFieldChanged() {
        if (!isUpdatingTimeFieldsProgrammatically) {
            baseTargetTime = null
        }
        if (!isLoadingPrefs) {
            persistTargetTimeFields()
        }
        updateTargetTimeHelper(force = true)
    }

    private fun allInputs(): List<EditText> = buildList {
        addNotNull(targetHourInput)
        addNotNull(targetMinuteInput)
        addNotNull(targetSecondInput)
        addNotNull(targetMillisInput)
        addAll(modeInputs())
        addNotNull(probeUrlInput)
        addNotNull(probeBaseLeadInput)
    }

    private fun MutableList<EditText>.addNotNull(input: EditText?) {
        if (input != null) add(input)
    }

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
            if (!isLoadingPrefs) {
                persistTargetTimeFields()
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
        if (!isLoadingPrefs) {
            persistTargetTimeFields()
        }
        updateTargetTimeHelper(force = true)
    }

    private fun scheduleFocusCheck() {
        pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
        val check = Runnable {
            pendingFocusClear = null
            if (allInputs().none { it.hasFocus() }) {
                clearInputFocusAndRestoreFlags()
            }
        }
        pendingFocusClear = check
        host.mainHandler.post(check)
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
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
        runCatching { host.windowManager.updateViewLayout(view, params) }
    }

    private fun showSoftKeyboard(view: View) {
        val imm = host.serviceContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard(view: View) {
        val token = view.windowToken ?: return
        val imm = host.serviceContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    protected fun setCollapsed(collapsed: Boolean) {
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
        val screenH = host.getRealScreenSize().second
        if (screenH <= 0) return
        val maxTotalPx = (screenH * OVERLAY_MAX_HEIGHT_RATIO).roundToInt()
        val chromePx = host.dpToPx(PANEL_CHROME_RESERVE_DP)
        scroll.maxHeightPx = (maxTotalPx - chromePx).coerceAtLeast(host.dpToPx(MIN_SCROLL_HEIGHT_DP))
    }

    private fun clampOverlayToScreen() {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val metrics = host.getDisplayMetrics()
        val maxX = (metrics.widthPixels - view.width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - view.height).coerceAtLeast(0)
        val clampedX = params.x.coerceIn(0, maxX)
        val clampedY = params.y.coerceIn(0, maxY)
        if (clampedX != params.x || clampedY != params.y) {
            params.x = clampedX
            params.y = clampedY
            runCatching { host.windowManager.updateViewLayout(view, params) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installOverlayDragListener(
        dragHandle: View,
        moveTarget: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(host.serviceContext).scaledTouchSlop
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
                        val metrics = host.getDisplayMetrics()
                        val maxX = (metrics.widthPixels - moveTarget.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - moveTarget.height).coerceAtLeast(0)
                        params.x = (initialX + dx.roundToInt()).coerceIn(0, maxX)
                        params.y = (initialY + dy.roundToInt()).coerceIn(0, maxY)
                        if (overlayView === moveTarget) {
                            runCatching { host.windowManager.updateViewLayout(moveTarget, params) }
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

    // ---- SNTP clock & ticker ----

    private fun triggerSync() {
        if (syncJob?.isActive == true) return
        syncJob = host.scope.launch {
            try {
                host.ntpClient.sync()
            } finally {
                syncJob = null
            }
        }
    }

    private fun startClockTicker() {
        clockTickerJob?.cancel()
        clockTickerJob = host.scope.launch {
            while (isActive && overlayView != null) {
                val nowInternetMs = host.ntpClient.currentInternetTimeMs()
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
        val nowInternetMs = host.ntpClient.currentInternetTimeMs() ?: return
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
        if (!isLoadingPrefs) {
            persistTargetTimeFields()
        }
    }

    private fun updateTimezoneBadge() {
        val badge = timezoneBadge ?: return
        val referenceEpochMs = host.ntpClient.currentInternetTimeMs() ?: 0L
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

        val dotColor: Int
        val message: String
        val buttonEnabled: Boolean
        val buttonLabel: String

        when (state.status) {
            NtpSyncStatus.IDLE -> {
                dotColor = MaterialColors.getColor(dot, com.google.android.material.R.attr.colorOutline)
                message = getString(R.string.overlay_sync_status_idle)
                buttonEnabled = true
                buttonLabel = getString(R.string.overlay_sync_button)
            }

            NtpSyncStatus.SYNCING -> {
                dotColor = COLOR_AMBER
                message = getString(R.string.overlay_sync_status_syncing)
                buttonEnabled = false
                buttonLabel = getString(R.string.overlay_sync_syncing)
            }

            NtpSyncStatus.SYNCED -> {
                val offset = state.clockOffsetMs?.let { ClickSchedule.formatOffsetMs(it) } ?: "0 ms"
                val rtt = state.rttMs ?: 0L
                dotColor = COLOR_GREEN
                message = getString(R.string.overlay_sync_status_synced, offset, rtt)
                buttonEnabled = runPhase != RunPhase.RUNNING
                buttonLabel = getString(R.string.overlay_sync_button)
            }

            NtpSyncStatus.ERROR -> {
                dotColor = MaterialColors.getColor(dot, androidx.appcompat.R.attr.colorError)
                message = getString(R.string.overlay_sync_status_error)
                buttonEnabled = runPhase != RunPhase.RUNNING
                buttonLabel = getString(R.string.overlay_sync_button)
            }
        }

        ViewCompat.setBackgroundTintList(dot, ColorStateList.valueOf(dotColor))
        statusText.text = message
        button.isEnabled = buttonEnabled
        button.text = buttonLabel
    }

    private fun updateTargetTimeHelper(force: Boolean) {
        val helper = targetTimeHelperText ?: return
        val nowInternetMs = host.ntpClient.currentInternetTimeMs()
        val currentSecondBucket = nowInternetMs?.let { it / 1_000L } ?: Long.MIN_VALUE

        if (!force && currentSecondBucket == lastHelperRefreshSecond) {
            return
        }
        lastHelperRefreshSecond = currentSecondBucket

        val parsed = parseTargetTimeFromFields()
        if (parsed == null) {
            helper.text = getString(R.string.overlay_target_time_invalid)
            helper.setTextColor(errorColor(helper))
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

    // ---- Execution lifecycle ----

    private fun startRun() {
        if (runPhase != RunPhase.IDLE) return

        val nowInternetMs = host.ntpClient.currentInternetTimeMs()
        if (nowInternetMs == null) {
            showStatusError(getString(R.string.overlay_status_sync_required))
            return
        }

        val parsedTime = parseTargetTimeFromFields()
        if (parsedTime == null) {
            showStatusError(getString(R.string.overlay_status_invalid_time))
            return
        }

        val prepared = prepareRun() ?: return

        val resolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = parsedTime,
            nowInternetEpochMs = nowInternetMs,
            zoneId = ZoneId.systemDefault()
        )

        probeJob?.cancel()
        probeJob = null
        isProbing = false
        restoreExpandedAfterPlacement = false
        markers.resetPendingRestore()
        markers.setAllRunning(true)

        armedTarget = resolved
        val runToken = runGeneration.incrementAndGet()
        tapsDispatched.set(0)
        runPhase = RunPhase.ARMED
        lastStatusMessage = null
        lastStatusIsError = false

        // Auto-collapse panel into compact 1-line pill when Arm / Start is tapped.
        setCollapsed(true)
        updateRunUi()
        updateRunStatusLine(nowInternetMs)

        runJob?.cancel()
        runJob = host.scope.launch(Dispatchers.Default) {
            var outcome: RunOutcome? = null
            try {
                val leadMs = preSnapshotLeadMs(prepared)
                val minPreSnapRemainingMs = preSnapshotMinRemainingMs(prepared)
                val initialNowMs = host.ntpClient.currentInternetTimeMs() ?: return@launch
                val initialRemainingMs = resolved.targetEpochMs - initialNowMs
                var targetElapsedMs = SystemClock.elapsedRealtime() + initialRemainingMs
                armedTargetElapsedMs = targetElapsedMs

                // Pre-snapshot wakeup: when armed with > 300ms remaining, wake up ~250ms before
                // target time to capture initial Accessibility state off the T=0 critical path.
                if (leadMs > 0L && initialRemainingMs > minPreSnapRemainingMs) {
                    while (isActive) {
                        val nowMs = host.ntpClient.currentInternetTimeMs() ?: return@launch
                        targetElapsedMs = SystemClock.elapsedRealtime() + (resolved.targetEpochMs - nowMs)
                        val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                        if (remainingMs <= leadMs) break
                        delay(minOf(remainingMs - leadMs, WAIT_SLICE_MS))
                    }
                    if (!isActive) return@launch
                    armedTargetElapsedMs = targetElapsedMs
                    if (targetElapsedMs - SystemClock.elapsedRealtime() > ClickSchedule.BUSY_WAIT_WINDOW_MS) {
                        onBeforeTargetTime(runToken, resolved, prepared, targetElapsedMs)
                    }
                }

                // Phase 1: sleep coarsely with coroutine delay until ~25ms before target deadline.
                while (isActive) {
                    val nowMs = host.ntpClient.currentInternetTimeMs() ?: return@launch
                    targetElapsedMs = SystemClock.elapsedRealtime() + (resolved.targetEpochMs - nowMs)
                    val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                    if (remainingMs <= ClickSchedule.BUSY_WAIT_WINDOW_MS) break
                    delay(minOf(remainingMs - ClickSchedule.BUSY_WAIT_WINDOW_MS, WAIT_SLICE_MS))
                }

                // Phase 2: tight yield/spin check against monotonic elapsedRealtime() deadline
                // on this background dispatcher (never blocking the main UI thread).
                val finalNowMs = host.ntpClient.currentInternetTimeMs() ?: return@launch
                targetElapsedMs = SystemClock.elapsedRealtime() + (resolved.targetEpochMs - finalNowMs)
                armedTargetElapsedMs = targetElapsedMs
                while (isActive && SystemClock.elapsedRealtime() < targetElapsedMs) {
                    Thread.yield()
                }

                if (!isActive) return@launch

                if (autoPostRunningBeforeExecute(prepared)) {
                    notifyRunStarted(runToken)
                }

                outcome = executeModeRun(runToken, resolved, prepared)
            } catch (_: CancellationException) {
                // Stopped by user, service interrupt, or overlay switch/close.
            } finally {
                val finalOutcome = outcome
                if (finalOutcome != null) {
                    host.mainHandler.post {
                        if (runGeneration.get() == runToken && overlayView != null) {
                            finishRun(finalOutcome)
                        }
                    }
                }
            }
        }
    }

    private fun finishRun(outcome: RunOutcome) {
        runJob = null
        armedTarget = null
        armedTargetElapsedMs = 0L
        runPhase = RunPhase.IDLE
        markers.setAllRunning(false)
        onRunCompleted(outcome)
        updateRunUi()
        updateSyncUi(host.ntpClient.state.value)
        updateTargetUi()
    }

    protected fun updateRunUi() {
        val isIdle = runPhase == RunPhase.IDLE
        allInputs().forEach { it.isEnabled = isIdle }
        updateModeUi(isIdle)
        syncButton?.isEnabled = runPhase != RunPhase.RUNNING &&
            host.ntpClient.state.value.status != NtpSyncStatus.SYNCING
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
        updateRunStatusLine(host.ntpClient.currentInternetTimeMs())
    }

    // ---- Collapsible Tools drawer (Node Inspector + Network Probe) ----

    private fun setToolsExpanded(expanded: Boolean) {
        if (isToolsExpanded == expanded) return
        isToolsExpanded = expanded
        applyToolsExpandedState()
        requestClampToScreen()
    }

    private fun applyToolsExpandedState() {
        toolsDrawer?.visibility = if (isToolsExpanded) View.VISIBLE else View.GONE
        toolsToggleText?.setText(
            if (isToolsExpanded) R.string.overlay_tools_expanded else R.string.overlay_tools_collapsed
        )
    }

    protected fun refreshToolsUi() {
        if (overlayView != null) {
            updateToolsUi()
        }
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

        val showT1Log = hasT1LogTool()
        t1LogSection?.visibility = if (showT1Log) View.VISIBLE else View.GONE
        if (showT1Log) {
            val logText = getT1LogText()
            copyT1LogButton?.isEnabled = !logText.isNullOrEmpty()
            val summary = getT1LogSummary()
            t1LogSummaryText?.text = if (!summary.isNullOrEmpty()) {
                summary
            } else {
                getString(R.string.overlay_t1_log_placeholder)
            }
        }
    }

    private fun inspectTargetNode() {
        val readoutView = inspectorReadoutText ?: return
        val slot = resolveMarkerForInspector()
        val coords = slot?.let { markers.getCoordinates(it) }
        if (coords == null) {
            lastInspectorReadout = null
            readoutView.setText(R.string.overlay_inspector_no_target)
            readoutView.setTextColor(errorColor(readoutView))
            updateToolsUi()
            return
        }

        val currentWindows = host.getInteractiveWindows()
        if (currentWindows.isEmpty()) {
            lastInspectorReadout = null
            readoutView.setText(R.string.overlay_inspector_empty_windows)
            readoutView.setTextColor(errorColor(readoutView))
            updateToolsUi()
            return
        }

        val xInt = coords.rawX.roundToInt()
        val yInt = coords.rawY.roundToInt()
        val info = NodeInspector.inspectAt(
            windows = currentWindows,
            ownPackageName = host.ownPackageName,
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
        requestClampToScreen()
    }

    private fun copyInspectorReadout() {
        val text = lastInspectorReadout ?: return
        val clipboard = host.serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Node Info", text))

        copyFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyInspectorButton?.setText(R.string.overlay_inspector_copied)
        Toast.makeText(host.serviceContext, R.string.overlay_inspector_copied, Toast.LENGTH_SHORT).show()

        val reset = Runnable {
            copyFeedbackReset = null
            copyInspectorButton?.setText(R.string.overlay_inspector_copy)
        }
        copyFeedbackReset = reset
        host.mainHandler.postDelayed(reset, COPY_FEEDBACK_DURATION_MS)
    }

    private fun copyT1Log() {
        val text = getT1LogText() ?: return
        val clipboard = host.serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("T1 Debug Log", text))

        copyT1LogFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyT1LogButton?.setText(R.string.overlay_inspector_copied)
        Toast.makeText(host.serviceContext, R.string.overlay_inspector_copied, Toast.LENGTH_SHORT).show()

        val reset = Runnable {
            copyT1LogFeedbackReset = null
            copyT1LogButton?.setText(R.string.overlay_t1_log_copy)
        }
        copyT1LogFeedbackReset = reset
        host.mainHandler.postDelayed(reset, COPY_FEEDBACK_DURATION_MS)
    }

    private fun currentProbeBaseMs(): Long {
        val parsed = NetworkProbe.parseBaseLeadMs(probeBaseLeadInput?.text?.toString().orEmpty())
        if (parsed != null) return parsed
        return commonPrefs.getLong(KEY_PROBE_BASE_MS, NetworkProbe.DEFAULT_BASE_LEAD_MS)
            .coerceIn(NetworkProbe.MIN_BASE_LEAD_MS, NetworkProbe.MAX_BASE_LEAD_MS)
    }

    private fun triggerNetworkProbe() {
        if (isProbing || runPhase != RunPhase.IDLE) return

        val rawUrl = probeUrlInput?.text?.toString().orEmpty()
        val baseMs = currentProbeBaseMs()
        commonPrefs.edit().putLong(KEY_PROBE_BASE_MS, baseMs).apply()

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
        probeJob = host.scope.launch {
            try {
                val probeOutcome = host.networkProbe.probe(rawUrl = rawUrl, baseMs = baseMs)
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
                        readout.setTextColor(errorColor(readout))
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled by overlay close or run start.
            } finally {
                isProbing = false
                probeJob = null
                if (overlayView != null) {
                    updateToolsUi()
                    requestClampToScreen()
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
                it.setTextColor(errorColor(it))
                it.visibility = View.VISIBLE
            }
            requestClampToScreen()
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
        requestClampToScreen()
    }

    companion object {
        private const val COMMON_PREFS_NAME = "autoclick_prefs"
        private const val KEY_PROBE_BASE_MS = "probe_base_ms"
        private const val KEY_PROBE_URL = "probe_url"

        private const val KEY_TARGET_HOUR = "target_hour"
        private const val KEY_TARGET_MINUTE = "target_minute"
        private const val KEY_TARGET_SECOND = "target_second"
        private const val KEY_TARGET_MILLIS = "target_millis"

        private const val INITIAL_X_DP = 12
        private const val INITIAL_Y_DP = 72
        private const val OVERLAY_MAX_HEIGHT_RATIO = 0.40f
        private const val PANEL_CHROME_RESERVE_DP = 78
        private const val MIN_SCROLL_HEIGHT_DP = 110
        private const val CLOCK_TICK_INTERVAL_MS = 33L
        const val WAIT_SLICE_MS = 500L
        private const val COPY_FEEDBACK_DURATION_MS = 1_500L

        internal val COLOR_GREEN = Color.rgb(46, 125, 50)
        internal val COLOR_AMBER = Color.rgb(217, 119, 6)
        internal val COLOR_CYAN = Color.rgb(0, 151, 167)
    }
}
