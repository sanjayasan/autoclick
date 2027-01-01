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
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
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
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    private var copyProbeLogFeedbackReset: Runnable? = null
    private var copyT1LogFeedbackReset: Runnable? = null

    private var lastInspectorReadout: String? = null
    private var lastProbeResult: CheckoutProbeResult? = null
    private var lastProbeLog: String? = null
    private var probeMode: ProbeMode = ProbeMode.LOOP
    private var activeProbeMode: ProbeMode = ProbeMode.LOOP
    private var probeOffsetMs: Int = CheckoutProbe.DEFAULT_OFFSET_MS
    private var probeRuns: Int = CheckoutProbe.DEFAULT_RUNS
    private var probeStepMs: Int = CheckoutProbe.DEFAULT_STEP_MS
    private var probeGapSeconds: Int = CheckoutProbe.DEFAULT_GAP_SECONDS
    private var probeDropTimeRaw: String = ""
    private var probeNormalPriceRaw: String = ""
    private var isProbing = false
    private var probeStage = ProbeStage.IDLE
    private var probeSampleIndex = 0
    private var probeSampleTotal = CheckoutProbe.DEFAULT_RUNS
    private var probeScheduledShortLabel: String? = null
    @Volatile
    private var isProbePollingActive = false
    @Volatile
    private var activeProbeTargetPackage: String? = null
    private val probeWakeupChannel = Channel<Unit>(capacity = Channel.CONFLATED)
    private val probeRunGeneration = AtomicInteger(0)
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
    private var probeModeToggle: MaterialButtonToggleGroup? = null
    private var probeLoopInputsContainer: View? = null
    private var probeDropInputsContainer: View? = null
    private var probeOffsetInput: EditText? = null
    private var probeRunsInput: EditText? = null
    private var probeStepInput: EditText? = null
    private var probeGapInput: EditText? = null
    private var probeDropTimeInput: EditText? = null
    private var probeNormalPriceInput: EditText? = null
    private var probePinText: MaterialTextView? = null
    private var probeClearPinButton: MaterialButton? = null
    private var probeSetPinButton: MaterialButton? = null
    private var probeButton: MaterialButton? = null
    private var copyProbeLogButton: MaterialButton? = null
    private var probeReadoutText: MaterialTextView? = null
    private var applyProbeButton: MaterialButton? = null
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
                updateToolsUi()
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
                updateToolsUi()
            }
        )

        val themedContext = ContextThemeWrapper(host.serviceContext, R.style.Theme_AutoClick)
        val view = LayoutInflater.from(themedContext).inflate(layoutResId, null, false)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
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
        lastProbeLog = null
        isProbing = false
        probeStage = ProbeStage.IDLE
        probeSampleIndex = 0
        probeSampleTotal = probeRuns
        probeScheduledShortLabel = null
        isProbePollingActive = false
        activeProbeTargetPackage = null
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
        probeRunGeneration.incrementAndGet()
        isProbing = false
        isProbePollingActive = false
        activeProbeTargetPackage = null
        probeStage = ProbeStage.IDLE
        probeScheduledShortLabel = null
        restoreExpandedAfterPlacement = false
        pendingFocusClear?.let { host.mainHandler.removeCallbacks(it) }
        pendingFocusClear = null
        copyFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyFeedbackReset = null
        copyProbeLogFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyProbeLogFeedbackReset = null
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
    protected abstract fun resolveProbeCoordinates(): TargetCoordinates?
    protected abstract fun formatProbePinStatus(): String
    protected abstract fun getProbeMissingPinErrorRes(): Int
    protected open fun hasProbeApplyTool(): Boolean = false
    protected open fun getProbeApplyButtonTextRes(): Int = 0
    protected open fun applyProbeResult(result: CheckoutProbeResult) {}
    protected open fun hasDedicatedProbePinTool(): Boolean = false
    protected open fun isDedicatedProbePinSet(): Boolean = false
    protected open fun isDedicatedProbePinEditing(): Boolean = false
    protected open fun onProbePinSetClicked() {}
    protected open fun onProbePinClearClicked() {}
    open fun onAccessibilityEvent(event: AccessibilityEvent) {}

    fun handleAccessibilityEvent(event: AccessibilityEvent) {
        if (isProbePollingActive) {
            val pkg = event.packageName?.toString()
            val targetPkg = activeProbeTargetPackage
            if (targetPkg == null || pkg == targetPkg) {
                probeWakeupChannel.trySend(Unit)
            }
        }
        onAccessibilityEvent(event)
    }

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
                        TargetSlot.PROBE -> R.string.overlay_pill_place_probe
                        TargetSlot.T1 -> R.string.overlay_pill_place_t1
                        TargetSlot.T2 -> R.string.overlay_pill_place_t2
                        TargetSlot.T3 -> R.string.overlay_pill_place_t3
                    }
                ),
                labelColor = COLOR_CYAN
            )

            isProbing -> if (activeProbeMode == ProbeMode.DROP) {
                when (probeStage) {
                    ProbeStage.WAITING_SCHEDULE, ProbeStage.WAIT_SHELL -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = probeScheduledShortLabel?.let {
                            getString(R.string.overlay_pill_probe_drop_sched, it)
                        } ?: getString(R.string.overlay_pill_probe_drop_wait),
                        labelColor = COLOR_AMBER
                    )

                    ProbeStage.WAIT_PRICE -> PillState(
                        dotColor = COLOR_CYAN,
                        labelText = getString(R.string.overlay_pill_probe_drop_shell),
                        labelColor = COLOR_CYAN
                    )

                    ProbeStage.DONE -> PillState(
                        dotColor = COLOR_GREEN,
                        labelText = getString(R.string.overlay_pill_probe_drop_price),
                        labelColor = COLOR_GREEN
                    )

                    ProbeStage.BACK -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = getString(R.string.overlay_pill_probe_drop_back),
                        labelColor = COLOR_AMBER
                    )

                    else -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = getString(R.string.overlay_pill_probe_drop_wait),
                        labelColor = COLOR_AMBER
                    )
                }
            } else {
                when (probeStage) {
                    ProbeStage.WAITING_SCHEDULE, ProbeStage.WAIT_SHELL -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = probeScheduledShortLabel?.let {
                            getString(R.string.overlay_pill_probe_sched, probeSampleIndex, probeSampleTotal, it)
                        } ?: getString(R.string.overlay_pill_probe_wait, probeSampleIndex, probeSampleTotal),
                        labelColor = COLOR_AMBER
                    )

                    ProbeStage.WAIT_PRICE -> PillState(
                        dotColor = COLOR_CYAN,
                        labelText = getString(R.string.overlay_pill_probe_shell, probeSampleIndex, probeSampleTotal),
                        labelColor = COLOR_CYAN
                    )

                    ProbeStage.DONE -> PillState(
                        dotColor = COLOR_GREEN,
                        labelText = getString(R.string.overlay_pill_probe_price, probeSampleIndex, probeSampleTotal),
                        labelColor = COLOR_GREEN
                    )

                    ProbeStage.BACK -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = getString(R.string.overlay_pill_probe_back, probeSampleIndex, probeSampleTotal),
                        labelColor = COLOR_AMBER
                    )

                    else -> PillState(
                        dotColor = COLOR_AMBER,
                        labelText = getString(R.string.overlay_pill_probe_wait, probeSampleIndex, probeSampleTotal),
                        labelColor = COLOR_AMBER
                    )
                }
            }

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
            if (isIdle && !isProbing) {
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
        probeModeToggle = root.findViewById(R.id.probeModeToggle)
        probeLoopInputsContainer = root.findViewById(R.id.probeLoopInputsContainer)
        probeDropInputsContainer = root.findViewById(R.id.probeDropInputsContainer)
        probeOffsetInput = root.findViewById(R.id.probeOffsetInput)
        probeRunsInput = root.findViewById(R.id.probeRunsInput)
        probeStepInput = root.findViewById(R.id.probeStepInput)
        probeGapInput = root.findViewById(R.id.probeGapInput)
        probeDropTimeInput = root.findViewById(R.id.probeDropTimeInput)
        probeNormalPriceInput = root.findViewById(R.id.probeNormalPriceInput)
        probePinText = root.findViewById(R.id.probePinText)
        probeClearPinButton = root.findViewById(R.id.probeClearPinButton)
        probeSetPinButton = root.findViewById(R.id.probeSetPinButton)
        probeButton = root.findViewById(R.id.probeButton)
        copyProbeLogButton = root.findViewById(R.id.copyProbeLogButton)
        probeReadoutText = root.findViewById(R.id.probeReadoutText)
        applyProbeButton = root.findViewById(R.id.applyProbeButton)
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
        probeModeToggle = null
        probeLoopInputsContainer = null
        probeDropInputsContainer = null
        probeOffsetInput = null
        probeRunsInput = null
        probeStepInput = null
        probeGapInput = null
        probeDropTimeInput = null
        probeNormalPriceInput = null
        probePinText = null
        probeClearPinButton = null
        probeSetPinButton = null
        probeButton = null
        copyProbeLogButton = null
        probeReadoutText = null
        applyProbeButton = null
        probeApplyStatusText = null
        t1LogSection = null
        copyT1LogButton = null
        t1LogSummaryText = null

        runStatusText = null
        startStopButton = null
    }

    private fun loadSharedSettings() {
        probeMode = ProbeMode.fromPref(commonPrefs.getString(KEY_PROBE_MODE, ProbeMode.LOOP.prefValue))
        activeProbeMode = probeMode

        val savedOffset = commonPrefs.getInt(KEY_PROBE_OFFSET_MS, CheckoutProbe.DEFAULT_OFFSET_MS)
        probeOffsetMs = CheckoutProbe.clampOffsetMs(savedOffset)

        val savedRuns = if (commonPrefs.contains(KEY_PROBE_RUNS)) {
            commonPrefs.getInt(KEY_PROBE_RUNS, CheckoutProbe.DEFAULT_RUNS)
        } else {
            commonPrefs.getInt(KEY_PROBE_SAMPLE_COUNT, CheckoutProbe.DEFAULT_RUNS)
        }
        probeRuns = CheckoutProbe.clampRuns(savedRuns)

        probeStepMs = CheckoutProbe.clampStepMs(
            commonPrefs.getInt(KEY_PROBE_STEP_MS, CheckoutProbe.DEFAULT_STEP_MS)
        )
        probeGapSeconds = CheckoutProbe.clampGapSeconds(
            commonPrefs.getInt(KEY_PROBE_GAP_SECONDS, CheckoutProbe.DEFAULT_GAP_SECONDS)
        )
        probeDropTimeRaw = commonPrefs.getString(KEY_PROBE_DROP_TIME, "").orEmpty()
        probeNormalPriceRaw = commonPrefs.getString(KEY_PROBE_NORMAL_PRICE, "").orEmpty()

        probeModeToggle?.check(
            if (probeMode == ProbeMode.DROP) R.id.probeModeDropButton else R.id.probeModeLoopButton
        )
        probeOffsetInput?.setText(probeOffsetMs.toString())
        probeRunsInput?.setText(probeRuns.toString())
        probeStepInput?.setText(probeStepMs.toString())
        probeGapInput?.setText(probeGapSeconds.toString())
        probeDropTimeInput?.setText(probeDropTimeRaw)
        probeNormalPriceInput?.setText(probeNormalPriceRaw)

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

    protected fun clearPersistedMarker(slot: TargetSlot) {
        val prefix = "pin_${slot.prefKey}_"
        modePrefs.edit()
            .remove("${prefix}has")
            .remove("${prefix}x")
            .remove("${prefix}y")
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
            } else if (isProbing) {
                stopUiProbe()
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

        probeModeToggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isLoadingPrefs || !isChecked) return@addOnButtonCheckedListener
            clearInputFocusAndRestoreFlags()
            probeMode = if (checkedId == R.id.probeModeDropButton) ProbeMode.DROP else ProbeMode.LOOP
            commonPrefs.edit().putString(KEY_PROBE_MODE, probeMode.prefValue).apply()
            updateToolsUi()
            requestClampToScreen()
        }

        probeOffsetInput?.let { input ->
            installInputFocusHandling(input, nextInput = probeRunsInput)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val value = CheckoutProbe.parseOffsetMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                probeOffsetMs = value
                commonPrefs.edit().putInt(KEY_PROBE_OFFSET_MS, value).apply()
            }
        }

        probeRunsInput?.let { input ->
            installInputFocusHandling(input, nextInput = probeStepInput)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val value = CheckoutProbe.parseRuns(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                probeRuns = value
                commonPrefs.edit().putInt(KEY_PROBE_RUNS, value).apply()
            }
        }

        probeStepInput?.let { input ->
            installInputFocusHandling(input, nextInput = probeGapInput)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val value = CheckoutProbe.parseStepMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                probeStepMs = value
                commonPrefs.edit().putInt(KEY_PROBE_STEP_MS, value).apply()
            }
        }

        probeGapInput?.let { input ->
            installInputFocusHandling(input, nextInput = null)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val value = CheckoutProbe.parseGapSeconds(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                probeGapSeconds = value
                commonPrefs.edit().putInt(KEY_PROBE_GAP_SECONDS, value).apply()
            }
        }

        probeDropTimeInput?.let { input ->
            installInputFocusHandling(input, nextInput = probeNormalPriceInput)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty().trim()
                probeDropTimeRaw = raw
                commonPrefs.edit().putString(KEY_PROBE_DROP_TIME, raw).apply()
            }
        }

        probeNormalPriceInput?.let { input ->
            installInputFocusHandling(input, nextInput = null)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty().trim()
                probeNormalPriceRaw = raw
                commonPrefs.edit().putString(KEY_PROBE_NORMAL_PRICE, raw).apply()
            }
        }

        probeSetPinButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE || isProbing) return@setOnClickListener
            onProbePinSetClicked()
        }

        probeClearPinButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE || isProbing) return@setOnClickListener
            onProbePinClearClicked()
            updateToolsUi()
        }

        probeButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (isProbing) {
                stopUiProbe()
            } else {
                triggerUiCheckoutProbe()
            }
        }

        copyProbeLogButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            copyProbeLog()
        }

        applyProbeButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            val result = lastProbeResult ?: return@setOnClickListener
            if (runPhase != RunPhase.IDLE || isProbing) return@setOnClickListener
            applyProbeResult(result)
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
    }

    private fun onTargetTimeFieldChanged() {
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
        addNotNull(probeOffsetInput)
        addNotNull(probeRunsInput)
        addNotNull(probeStepInput)
        addNotNull(probeGapInput)
        addNotNull(probeDropTimeInput)
        addNotNull(probeNormalPriceInput)
        addAll(modeInputs())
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
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            (params.flags or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) and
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
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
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
                        params.flags = params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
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
        probeRunGeneration.incrementAndGet()
        isProbing = false
        isProbePollingActive = false
        activeProbeTargetPackage = null
        probeStage = ProbeStage.IDLE
        probeScheduledShortLabel = null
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
        inspectTargetButton?.isEnabled = isIdle && !isProbing
        copyInspectorButton?.isEnabled = !lastInspectorReadout.isNullOrEmpty()

        val probeEditable = isIdle && !isProbing
        probeModeToggle?.isEnabled = probeEditable
        for (i in 0 until (probeModeToggle?.childCount ?: 0)) {
            probeModeToggle?.getChildAt(i)?.isEnabled = probeEditable
        }
        val isDropMode = probeMode == ProbeMode.DROP
        probeLoopInputsContainer?.visibility = if (isDropMode) View.GONE else View.VISIBLE
        probeDropInputsContainer?.visibility = if (isDropMode) View.VISIBLE else View.GONE

        probeOffsetInput?.isEnabled = probeEditable
        probeRunsInput?.isEnabled = probeEditable
        probeStepInput?.isEnabled = probeEditable
        probeGapInput?.isEnabled = probeEditable
        probeDropTimeInput?.isEnabled = probeEditable
        probeNormalPriceInput?.isEnabled = probeEditable
        probePinText?.text = formatProbePinStatus()
        val hasPinTool = hasDedicatedProbePinTool()
        probeSetPinButton?.visibility = if (hasPinTool) View.VISIBLE else View.GONE
        probeSetPinButton?.isEnabled = isIdle && !isProbing
        if (hasPinTool) {
            probeSetPinButton?.setText(
                if (isDedicatedProbePinEditing()) R.string.overlay_probe_pin_lock else R.string.overlay_probe_pin_set
            )
            probeClearPinButton?.visibility = if (isDedicatedProbePinSet()) View.VISIBLE else View.GONE
            probeClearPinButton?.isEnabled = isIdle && !isProbing
        } else {
            probeClearPinButton?.visibility = View.GONE
        }

        probeButton?.isEnabled = isIdle
        probeButton?.setText(
            if (isProbing) R.string.overlay_probe_stop else R.string.overlay_probe_start
        )
        copyProbeLogButton?.isEnabled = !lastProbeLog.isNullOrEmpty()
        val showApplyTool = hasProbeApplyTool()
        applyProbeButton?.visibility = if (showApplyTool) View.VISIBLE else View.GONE
        if (showApplyTool) {
            val applyTextRes = getProbeApplyButtonTextRes()
            if (applyTextRes != 0) {
                applyProbeButton?.setText(applyTextRes)
            }
            applyProbeButton?.isEnabled = isIdle && !isProbing && lastProbeResult != null
        } else {
            probeApplyStatusText?.visibility = View.GONE
        }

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

    private fun copyProbeLog() {
        val text = lastProbeLog ?: return
        val clipboard = host.serviceContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("UI Checkout Probe Log", text))

        copyProbeLogFeedbackReset?.let { host.mainHandler.removeCallbacks(it) }
        copyProbeLogButton?.setText(R.string.overlay_inspector_copied)
        Toast.makeText(host.serviceContext, R.string.overlay_inspector_copied, Toast.LENGTH_SHORT).show()

        val reset = Runnable {
            copyProbeLogFeedbackReset = null
            copyProbeLogButton?.setText(R.string.overlay_probe_copy_log)
        }
        copyProbeLogFeedbackReset = reset
        host.mainHandler.postDelayed(reset, COPY_FEEDBACK_DURATION_MS)
    }

    private fun drainProbeWakeups() {
        while (probeWakeupChannel.tryReceive().isSuccess) {
            // Drain stale signals before polling or waiting for fresh events.
        }
    }

    private fun postProbePillStage(
        stage: ProbeStage,
        sampleIndex: Int,
        scheduledShortLabel: String? = probeScheduledShortLabel
    ) {
        host.mainHandler.post {
            if (isProbing && overlayView != null) {
                probeStage = stage
                probeSampleIndex = sampleIndex
                probeScheduledShortLabel = scheduledShortLabel
                updatePillUi()
            }
        }
    }

    private fun stopUiProbe() {
        if (!isProbing && probeJob?.isActive != true) return
        probeJob?.cancel()
    }

    private fun toProbeSpannable(content: ProbeTableContent): SpannableString {
        val spannable = SpannableString(content.text)
        for (span in content.spans) {
            val color = when (span.tone) {
                ProbeCellTone.DEFAULT -> COLOR_PROBE_TEXT
                ProbeCellTone.MUTED -> COLOR_PROBE_MUTED
                ProbeCellTone.SUMMARY -> COLOR_PROBE_SUMMARY
                ProbeCellTone.OK_GREEN -> COLOR_PROBE_GREEN
                ProbeCellTone.EARLY_AMBER -> COLOR_PROBE_AMBER
                ProbeCellTone.ERROR_RED -> COLOR_PROBE_RED
            }
            spannable.setSpan(
                ForegroundColorSpan(color),
                span.start,
                span.end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }

    private fun renderProbeTable(
        samples: List<CheckoutProbeSample>,
        result: CheckoutProbeResult?,
        offsetMs: Int,
        requestedCount: Int,
        zoneId: ZoneId,
        mode: ProbeMode = ProbeMode.LOOP,
        stepMs: Int = 0,
        footerMessage: String? = null,
        footerIsError: Boolean = false
    ) {
        val readout = probeReadoutText ?: return
        val content = CheckoutProbe.buildInlineTable(
            samples = samples,
            result = result,
            offsetMs = offsetMs,
            requestedCount = requestedCount,
            zoneId = zoneId,
            footerMessage = footerMessage,
            footerIsError = footerIsError,
            mode = mode,
            stepMs = stepMs
        )
        readout.setTextColor(COLOR_PROBE_TEXT)
        readout.text = toProbeSpannable(content)
    }

    private fun postLiveProbeTableUpdate(
        probeToken: Int,
        pinX: Int,
        pinY: Int,
        targetPkg: String?,
        offsetMs: Int,
        requestedCount: Int,
        mode: ProbeMode,
        stepMs: Int,
        gapSeconds: Int,
        normalPriceRp: Long?,
        dropTimeText: String?,
        samplesSnapshot: List<CheckoutProbeSample>,
        zoneId: ZoneId
    ) {
        val partialResult = if (targetPkg != null) {
            CheckoutProbe.computeResult(
                samples = samplesSnapshot,
                targetPackage = targetPkg,
                pinX = pinX,
                pinY = pinY,
                offsetMs = offsetMs,
                requestedCount = requestedCount,
                mode = mode,
                stepMs = stepMs,
                gapSeconds = gapSeconds,
                normalPriceRp = normalPriceRp
            )
        } else {
            null
        }
        val partialLog = CheckoutProbe.formatLog(
            pinX = pinX,
            pinY = pinY,
            targetPackage = targetPkg,
            offsetMs = offsetMs,
            requestedCount = requestedCount,
            samples = samplesSnapshot,
            result = partialResult,
            zoneId = zoneId,
            mode = mode,
            stepMs = stepMs,
            gapSeconds = gapSeconds,
            normalPriceRp = normalPriceRp,
            dropTimeText = dropTimeText
        )
        host.mainHandler.post {
            if (probeRunGeneration.get() != probeToken || overlayView == null) return@post
            lastProbeLog = partialLog
            renderProbeTable(
                samples = samplesSnapshot,
                result = partialResult,
                offsetMs = offsetMs,
                requestedCount = requestedCount,
                zoneId = zoneId,
                mode = mode,
                stepMs = stepMs
            )
            copyProbeLogButton?.isEnabled = true
            requestClampToScreen()
        }
    }

    private fun triggerUiCheckoutProbe() {
        if (isProbing || runPhase != RunPhase.IDLE) return

        val probeCoords = resolveProbeCoordinates()
        if (probeCoords == null) {
            probeReadoutText?.let { readout ->
                readout.setText(getProbeMissingPinErrorRes())
                readout.setTextColor(COLOR_PROBE_RED)
            }
            requestClampToScreen()
            return
        }

        val initialNowSntpMs = host.ntpClient.currentInternetTimeMs()
        if (initialNowSntpMs == null) {
            probeReadoutText?.let { readout ->
                readout.setText(R.string.overlay_probe_sync_required)
                readout.setTextColor(COLOR_PROBE_RED)
            }
            requestClampToScreen()
            return
        }

        val mode = probeMode
        val zoneId = ZoneId.systemDefault()
        val offsetMs: Int
        val requestedCount: Int
        val stepMs: Int
        val gapSeconds: Int
        val normalPriceRp: Long?
        val dropTimeText: String?
        val firstScheduledSntpMs: Long
        val firstShortLabel: String

        if (mode == ProbeMode.DROP) {
            val rawAt = probeDropTimeInput?.text?.toString()?.trim() ?: probeDropTimeRaw.trim()
            val parsedDropTime = ClickSchedule.parseTargetTime(rawAt)
            if (parsedDropTime == null) {
                probeReadoutText?.let { readout ->
                    readout.setText(R.string.overlay_probe_invalid_drop_time)
                    readout.setTextColor(COLOR_PROBE_RED)
                }
                requestClampToScreen()
                return
            }

            val rawNormalRp = probeNormalPriceInput?.text?.toString()?.trim() ?: probeNormalPriceRaw.trim()
            val parsedNormalRp = if (rawNormalRp.isEmpty()) {
                null
            } else {
                val parsed = CheckoutProbe.parseNormalPriceRp(rawNormalRp)
                if (parsed == null) {
                    probeReadoutText?.let { readout ->
                        readout.setText(R.string.overlay_probe_invalid_normal_rp)
                        readout.setTextColor(COLOR_PROBE_RED)
                    }
                    requestClampToScreen()
                    return
                }
                parsed
            }

            val resolvedDrop = ClickSchedule.resolveTargetEpochMs(parsedDropTime, initialNowSntpMs, zoneId)
            probeDropTimeRaw = resolvedDrop.formattedTarget
            probeNormalPriceRaw = rawNormalRp
            commonPrefs.edit()
                .putString(KEY_PROBE_MODE, ProbeMode.DROP.prefValue)
                .putString(KEY_PROBE_DROP_TIME, probeDropTimeRaw)
                .putString(KEY_PROBE_NORMAL_PRICE, probeNormalPriceRaw)
                .apply()

            offsetMs = Math.floorMod(resolvedDrop.targetEpochMs, 1_000L).toInt()
            requestedCount = 1
            stepMs = 0
            gapSeconds = 0
            normalPriceRp = parsedNormalRp
            dropTimeText = if (resolvedDrop.isNextDay) {
                "${resolvedDrop.formattedTarget} (tmr)"
            } else {
                resolvedDrop.formattedTarget
            }
            firstScheduledSntpMs = resolvedDrop.targetEpochMs
            firstShortLabel = CheckoutProbe.formatSecondMillis(firstScheduledSntpMs, zoneId)
        } else {
            val offsetInput = probeOffsetInput
            val parsedOffset = if (offsetInput != null) {
                CheckoutProbe.parseOffsetMs(offsetInput.text?.toString().orEmpty())
            } else {
                probeOffsetMs
            }
            if (parsedOffset == null) {
                probeReadoutText?.let { readout ->
                    readout.setText(R.string.overlay_probe_invalid_offset)
                    readout.setTextColor(COLOR_PROBE_RED)
                }
                requestClampToScreen()
                return
            }

            val runsInput = probeRunsInput
            val parsedRuns = if (runsInput != null) {
                CheckoutProbe.parseRuns(runsInput.text?.toString().orEmpty())
            } else {
                probeRuns
            }
            if (parsedRuns == null) {
                probeReadoutText?.let { readout ->
                    readout.setText(R.string.overlay_probe_invalid_runs)
                    readout.setTextColor(COLOR_PROBE_RED)
                }
                requestClampToScreen()
                return
            }

            val stepInput = probeStepInput
            val parsedStep = if (stepInput != null) {
                CheckoutProbe.parseStepMs(stepInput.text?.toString().orEmpty())
            } else {
                probeStepMs
            }
            if (parsedStep == null) {
                probeReadoutText?.let { readout ->
                    readout.setText(R.string.overlay_probe_invalid_step)
                    readout.setTextColor(COLOR_PROBE_RED)
                }
                requestClampToScreen()
                return
            }

            val gapInput = probeGapInput
            val parsedGap = if (gapInput != null) {
                CheckoutProbe.parseGapSeconds(gapInput.text?.toString().orEmpty())
            } else {
                probeGapSeconds
            }
            if (parsedGap == null) {
                probeReadoutText?.let { readout ->
                    readout.setText(R.string.overlay_probe_invalid_gap)
                    readout.setTextColor(COLOR_PROBE_RED)
                }
                requestClampToScreen()
                return
            }

            probeOffsetMs = parsedOffset
            probeRuns = parsedRuns
            probeStepMs = parsedStep
            probeGapSeconds = parsedGap
            commonPrefs.edit()
                .putString(KEY_PROBE_MODE, ProbeMode.LOOP.prefValue)
                .putInt(KEY_PROBE_OFFSET_MS, parsedOffset)
                .putInt(KEY_PROBE_RUNS, parsedRuns)
                .putInt(KEY_PROBE_STEP_MS, parsedStep)
                .putInt(KEY_PROBE_GAP_SECONDS, parsedGap)
                .apply()

            offsetMs = parsedOffset
            requestedCount = parsedRuns
            stepMs = parsedStep
            gapSeconds = parsedGap
            normalPriceRp = null
            dropTimeText = null
            val firstRunOffsetMs = CheckoutProbe.computeRunOffsetMs(offsetMs, stepMs, 0)
            firstScheduledSntpMs = CheckoutProbe.computeNextScheduledSntpMs(initialNowSntpMs, firstRunOffsetMs)
            firstShortLabel = CheckoutProbe.formatShortSecond(firstScheduledSntpMs, zoneId)
        }

        val pinX = probeCoords.rawX.roundToInt()
        val pinY = probeCoords.rawY.roundToInt()
        val probeToken = probeRunGeneration.incrementAndGet()

        activeProbeMode = mode
        isProbing = true
        probeStage = ProbeStage.WAITING_SCHEDULE
        probeSampleIndex = 1
        probeSampleTotal = requestedCount
        probeScheduledShortLabel = firstShortLabel
        lastProbeResult = null
        lastProbeLog = null
        probeApplyStatusText?.visibility = View.GONE
        probeReadoutText?.let { readout ->
            readout.text = if (mode == ProbeMode.DROP) {
                getString(R.string.overlay_probe_drop_running, dropTimeText ?: firstShortLabel)
            } else {
                getString(R.string.overlay_probe_running, 1, requestedCount)
            }
            readout.setTextColor(COLOR_PROBE_MUTED)
        }

        setCollapsed(true)
        updateToolsUi()
        updatePillUi()

        probeJob?.cancel()
        probeJob = host.scope.launch(Dispatchers.Default) {
            val samples = mutableListOf<CheckoutProbeSample>()
            var lastTargetPackage: String? = null
            var abortMessage: String? = null
            var cancelledByUser = false

            try {
                for (sampleIdx in 1..requestedCount) {
                    if (!isActive) {
                        cancelledByUser = true
                        break
                    }

                    host.awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
                    if (!isActive) {
                        cancelledByUser = true
                        break
                    }

                    val nowSntpMs = host.ntpClient.currentInternetTimeMs()
                    if (nowSntpMs == null) {
                        abortMessage = getString(R.string.overlay_probe_sync_required)
                        break
                    }
                    val runOffsetMs = if (mode == ProbeMode.DROP) {
                        offsetMs
                    } else {
                        CheckoutProbe.computeRunOffsetMs(offsetMs, stepMs, sampleIdx - 1)
                    }
                    val scheduledSntpMs = if (mode == ProbeMode.DROP) {
                        firstScheduledSntpMs
                    } else if (sampleIdx == 1 && firstScheduledSntpMs >= nowSntpMs + CheckoutProbe.PRE_CHECK_LEAD_MS) {
                        firstScheduledSntpMs
                    } else {
                        CheckoutProbe.computeNextScheduledSntpMs(nowSntpMs, runOffsetMs)
                    }
                    val scheduledShortLabel = if (mode == ProbeMode.DROP) {
                        CheckoutProbe.formatSecondMillis(scheduledSntpMs, zoneId)
                    } else {
                        CheckoutProbe.formatShortSecond(scheduledSntpMs, zoneId)
                    }
                    postProbePillStage(ProbeStage.WAITING_SCHEDULE, sampleIdx, scheduledShortLabel)

                    // Fail fast if no Shopee window is visible or pin sits on "Buat Pesanan".
                    val preWindows = host.getInteractiveWindows()
                    val preTargetPkg = NodeInspector.detectShopeePackageAt(
                        windows = preWindows,
                        ownPackageName = host.ownPackageName,
                        targetX = pinX,
                        targetY = pinY
                    )
                    if (preTargetPkg == null) {
                        abortMessage = getString(R.string.overlay_probe_no_shopee)
                        break
                    }
                    val preNodeAtPin = NodeInspector.inspectAt(
                        windows = preWindows,
                        ownPackageName = host.ownPackageName,
                        targetX = pinX,
                        targetY = pinY
                    )
                    if (NodeInspector.isOrderButtonNode(preNodeAtPin)) {
                        abortMessage = getString(R.string.overlay_probe_unsafe_order_btn)
                        break
                    }

                    // Sleep coarsely until ~PRE_CHECK_LEAD_MS before target to re-verify window/safety off T=0 path.
                    while (isActive) {
                        val curSntpMs = host.ntpClient.currentInternetTimeMs()
                        if (curSntpMs == null) {
                            abortMessage = getString(R.string.overlay_probe_sync_required)
                            break
                        }
                        val remainingMs = scheduledSntpMs - curSntpMs
                        if (remainingMs <= CheckoutProbe.PRE_CHECK_LEAD_MS) break
                        delay(minOf(remainingMs - CheckoutProbe.PRE_CHECK_LEAD_MS, WAIT_SLICE_MS))
                    }
                    if (abortMessage != null) break
                    if (!isActive) {
                        cancelledByUser = true
                        break
                    }

                    val windowsBeforeTap = host.getInteractiveWindows()
                    val targetPkg = NodeInspector.detectShopeePackageAt(
                        windows = windowsBeforeTap,
                        ownPackageName = host.ownPackageName,
                        targetX = pinX,
                        targetY = pinY
                    )
                    if (targetPkg == null) {
                        abortMessage = getString(R.string.overlay_probe_no_shopee)
                        break
                    }
                    lastTargetPackage = targetPkg

                    // Safety guard: never tap "Buat Pesanan".
                    val nodeAtPin = NodeInspector.inspectAt(
                        windows = windowsBeforeTap,
                        ownPackageName = host.ownPackageName,
                        targetX = pinX,
                        targetY = pinY
                    )
                    if (NodeInspector.isOrderButtonNode(nodeAtPin)) {
                        abortMessage = getString(R.string.overlay_probe_unsafe_order_btn)
                        break
                    }

                    // Snapshot pre-tap starting-screen anchor text(s) for silent `tLeave` measurement.
                    val preTapBoxTexts = NodeInspector.captureProbeAnchorTexts(
                        windows = windowsBeforeTap,
                        targetPackage = targetPkg,
                        ownPackageName = host.ownPackageName,
                        centerX = pinX,
                        centerY = pinY
                    )
                    val leaveAnchorsLower = NodeInspector.selectProbeLeaveAnchors(
                        nodeAtPinText = nodeAtPin?.text,
                        nodeAtPinDesc = nodeAtPin?.contentDescription,
                        boxTexts = preTapBoxTexts
                    )

                    activeProbeTargetPackage = targetPkg
                    isProbePollingActive = true
                    drainProbeWakeups()

                    // Phase 1: sleep coarsely with coroutine delay until ~25ms before elapsedRealtime() deadline.
                    var targetElapsedMs = 0L
                    while (isActive) {
                        val curSntpMs = host.ntpClient.currentInternetTimeMs()
                        if (curSntpMs == null) {
                            abortMessage = getString(R.string.overlay_probe_sync_required)
                            break
                        }
                        targetElapsedMs = SystemClock.elapsedRealtime() + (scheduledSntpMs - curSntpMs)
                        val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                        if (remainingMs <= ClickSchedule.BUSY_WAIT_WINDOW_MS) break
                        delay(minOf(remainingMs - ClickSchedule.BUSY_WAIT_WINDOW_MS, WAIT_SLICE_MS))
                    }
                    if (abortMessage != null) {
                        isProbePollingActive = false
                        break
                    }

                    // Phase 2: tight yield/spin check against monotonic elapsedRealtime() deadline.
                    val finalNowSntpMs = host.ntpClient.currentInternetTimeMs()
                    if (finalNowSntpMs == null) {
                        isProbePollingActive = false
                        abortMessage = getString(R.string.overlay_probe_sync_required)
                        break
                    }
                    targetElapsedMs = SystemClock.elapsedRealtime() + (scheduledSntpMs - finalNowSntpMs)
                    while (isActive && SystemClock.elapsedRealtime() < targetElapsedMs) {
                        Thread.yield()
                    }
                    if (!isActive) {
                        isProbePollingActive = false
                        cancelledByUser = true
                        break
                    }

                    val tUpElapsedRef = AtomicLong(-1L)
                    val tUpCancelledRef = AtomicBoolean(false)
                    val tClick = SystemClock.elapsedRealtime()
                    val tClickSntpMs = host.ntpClient.currentInternetTimeMs()
                        ?: (scheduledSntpMs + (tClick - targetElapsedMs))
                    val dispatched = host.dispatchTap(
                        probeCoords.rawX,
                        probeCoords.rawY,
                        ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS
                    ) { elapsedMs, completed ->
                        if (completed) {
                            tUpElapsedRef.compareAndSet(-1L, elapsedMs)
                        } else {
                            tUpCancelledRef.set(true)
                        }
                    }
                    if (!dispatched) {
                        isProbePollingActive = false
                        samples.add(
                            CheckoutProbeSample(
                                index = sampleIdx,
                                targetPackage = targetPkg,
                                scheduledSntpMs = scheduledSntpMs,
                                tClickSntpMs = tClickSntpMs,
                                tClickElapsedMs = tClick,
                                tShellElapsedMs = null,
                                initialPriceState = null,
                                tPriceElapsedMs = null,
                                priceRp = null,
                                backPressed = false,
                                abortReason = "tap dispatch failed"
                            )
                        )
                        postLiveProbeTableUpdate(
                            probeToken = probeToken,
                            pinX = pinX,
                            pinY = pinY,
                            targetPkg = lastTargetPackage,
                            offsetMs = offsetMs,
                            requestedCount = requestedCount,
                            mode = mode,
                            stepMs = stepMs,
                            gapSeconds = gapSeconds,
                            normalPriceRp = normalPriceRp,
                            dropTimeText = dropTimeText,
                            samplesSnapshot = samples.toList(),
                            zoneId = zoneId
                        )
                        abortMessage = getString(R.string.overlay_probe_tap_failed, sampleIdx, requestedCount)
                        break
                    }

                    val deadline = tClick + CheckoutProbe.SAMPLE_TIMEOUT_MS
                    var tLeave: Long? = null
                    var tShell: Long? = null
                    var initialState: InitialPriceState? = null
                    var tPrice: Long? = null
                    var priceRp: Long? = null

                    while (isActive) {
                        drainProbeWakeups()
                        val activeAnchors = if (tLeave == null) leaveAnchorsLower else emptySet()
                        val snapshot = NodeInspector.scanCheckoutWindowsForProbe(
                            windows = host.getInteractiveWindows(),
                            targetPackage = targetPkg,
                            ownPackageName = host.ownPackageName,
                            targetText = SplitConfig.DEFAULT_WAIT_TEXT,
                            collectPrices = true,
                            anchorTextsLower = activeAnchors
                        )
                        val scanElapsed = SystemClock.elapsedRealtime()

                        if (tLeave == null && leaveAnchorsLower.isNotEmpty()) {
                            if (!snapshot.anyAnchorVisible || snapshot.hasWatchButton) {
                                tLeave = scanElapsed
                            }
                        }

                        if (tShell == null && snapshot.hasWatchButton) {
                            tShell = scanElapsed
                            initialState = CheckoutProbe.classifyInitialPriceState(snapshot)
                            postProbePillStage(ProbeStage.WAIT_PRICE, sampleIdx, scheduledShortLabel)
                        }

                        if (tShell != null && tPrice == null && CheckoutProbe.isPriceReady(snapshot)) {
                            tPrice = scanElapsed
                            priceRp = snapshot.selectedPrice?.amount
                            postProbePillStage(ProbeStage.DONE, sampleIdx, scheduledShortLabel)
                            break
                        }

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (nowElapsed >= deadline) {
                            break
                        }
                        val remaining = (deadline - nowElapsed).coerceAtLeast(1L)
                        withTimeoutOrNull(minOf(CheckoutProbe.POLL_INTERVAL_MS, remaining)) {
                            probeWakeupChannel.receive()
                        }
                    }

                    if (!isActive) {
                        cancelledByUser = true
                        break
                    }

                    if (tUpElapsedRef.get() < 0L && !tUpCancelledRef.get()) {
                        host.awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
                    }
                    val tUpElapsed = tUpElapsedRef.get().takeIf { it >= 0L }
                    val tUpCancelled = tUpCancelledRef.get()

                    if (tShell == null) {
                        // tShell timed out: abort cleanly WITHOUT pressing Back.
                        samples.add(
                            CheckoutProbeSample(
                                index = sampleIdx,
                                targetPackage = targetPkg,
                                scheduledSntpMs = scheduledSntpMs,
                                tClickSntpMs = tClickSntpMs,
                                tClickElapsedMs = tClick,
                                tShellElapsedMs = null,
                                initialPriceState = null,
                                tPriceElapsedMs = null,
                                priceRp = null,
                                backPressed = false,
                                abortReason = "tShell timeout (${CheckoutProbe.SAMPLE_TIMEOUT_MS}ms)",
                                tUpElapsedMs = tUpElapsed,
                                tUpCancelled = tUpCancelled,
                                tLeaveElapsedMs = tLeave
                            )
                        )
                        postLiveProbeTableUpdate(
                            probeToken = probeToken,
                            pinX = pinX,
                            pinY = pinY,
                            targetPkg = lastTargetPackage,
                            offsetMs = offsetMs,
                            requestedCount = requestedCount,
                            mode = mode,
                            stepMs = stepMs,
                            gapSeconds = gapSeconds,
                            normalPriceRp = normalPriceRp,
                            dropTimeText = dropTimeText,
                            samplesSnapshot = samples.toList(),
                            zoneId = zoneId
                        )
                        abortMessage = getString(R.string.overlay_probe_shell_timeout, sampleIdx, requestedCount)
                        isProbePollingActive = false
                        break
                    }

                    // Checkout confirmed open (tShell != null): wait 250ms, press Back, wait disappear + settle/gap.
                    delay(CheckoutProbe.BACK_PRE_DELAY_MS)
                    if (!isActive) {
                        cancelledByUser = true
                        break
                    }
                    postProbePillStage(ProbeStage.BACK, sampleIdx, scheduledShortLabel)
                    val backPressed = host.performGlobalBack()

                    val disappearDeadline = SystemClock.elapsedRealtime() + CheckoutProbe.BACK_DISAPPEAR_TIMEOUT_MS
                    while (isActive && SystemClock.elapsedRealtime() < disappearDeadline) {
                        drainProbeWakeups()
                        val checkSnap = NodeInspector.scanCheckoutWindowsForProbe(
                            windows = host.getInteractiveWindows(),
                            targetPackage = targetPkg,
                            ownPackageName = host.ownPackageName,
                            targetText = SplitConfig.DEFAULT_WAIT_TEXT,
                            collectPrices = false
                        )
                        if (!checkSnap.hasWatchButton) {
                            break
                        }
                        val rem = (disappearDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                        withTimeoutOrNull(minOf(CheckoutProbe.POLL_INTERVAL_MS, rem)) {
                            probeWakeupChannel.receive()
                        }
                    }

                    isProbePollingActive = false

                    val reason = if (tPrice == null) {
                        "tPrice timeout (${CheckoutProbe.SAMPLE_TIMEOUT_MS}ms)"
                    } else {
                        null
                    }
                    samples.add(
                        CheckoutProbeSample(
                            index = sampleIdx,
                            targetPackage = targetPkg,
                            scheduledSntpMs = scheduledSntpMs,
                            tClickSntpMs = tClickSntpMs,
                            tClickElapsedMs = tClick,
                            tShellElapsedMs = tShell,
                            initialPriceState = initialState,
                            tPriceElapsedMs = tPrice,
                            priceRp = priceRp,
                            backPressed = backPressed,
                            abortReason = reason,
                            tUpElapsedMs = tUpElapsed,
                            tUpCancelled = tUpCancelled,
                            tLeaveElapsedMs = tLeave
                        )
                    )
                    postLiveProbeTableUpdate(
                        probeToken = probeToken,
                        pinX = pinX,
                        pinY = pinY,
                        targetPkg = lastTargetPackage,
                        offsetMs = offsetMs,
                        requestedCount = requestedCount,
                        mode = mode,
                        stepMs = stepMs,
                        gapSeconds = gapSeconds,
                        normalPriceRp = normalPriceRp,
                        dropTimeText = dropTimeText,
                        samplesSnapshot = samples.toList(),
                        zoneId = zoneId
                    )

                    if (sampleIdx < requestedCount) {
                        delay(CheckoutProbe.computePostBackDelayMs(gapSeconds))
                    }
                }
            } catch (_: CancellationException) {
                cancelledByUser = true
            } finally {
                isProbePollingActive = false
                activeProbeTargetPackage = null
                val finalSamples = samples.toList()
                val finalPkg = lastTargetPackage
                val finalAbortMsg = abortMessage
                val wasCancelled = cancelledByUser
                val result = if (finalPkg != null) {
                    CheckoutProbe.computeResult(
                        samples = finalSamples,
                        targetPackage = finalPkg,
                        pinX = pinX,
                        pinY = pinY,
                        offsetMs = offsetMs,
                        requestedCount = requestedCount,
                        mode = mode,
                        stepMs = stepMs,
                        gapSeconds = gapSeconds,
                        normalPriceRp = normalPriceRp
                    )
                } else {
                    null
                }
                val logText = CheckoutProbe.formatLog(
                    pinX = pinX,
                    pinY = pinY,
                    targetPackage = finalPkg,
                    offsetMs = offsetMs,
                    requestedCount = requestedCount,
                    samples = finalSamples,
                    result = result,
                    zoneId = zoneId,
                    mode = mode,
                    stepMs = stepMs,
                    gapSeconds = gapSeconds,
                    normalPriceRp = normalPriceRp,
                    dropTimeText = dropTimeText
                )

                host.mainHandler.post {
                    if (probeRunGeneration.get() != probeToken) return@post
                    isProbing = false
                    probeJob = null
                    probeStage = ProbeStage.IDLE
                    probeScheduledShortLabel = null
                    lastProbeResult = result
                    lastProbeLog = logText

                    if (overlayView == null) return@post

                    if (finalSamples.isNotEmpty()) {
                        val footerMsg = when {
                            finalAbortMsg != null -> finalAbortMsg
                            wasCancelled && result == null -> getString(
                                R.string.overlay_probe_stopped,
                                finalSamples.count { it.isSuccess },
                                requestedCount
                            )
                            result == null -> getString(R.string.overlay_probe_price_timeout)
                            else -> null
                        }
                        val footerIsError = finalAbortMsg != null || (result == null && !wasCancelled)
                        renderProbeTable(
                            samples = finalSamples,
                            result = result,
                            offsetMs = offsetMs,
                            requestedCount = requestedCount,
                            zoneId = zoneId,
                            mode = mode,
                            stepMs = stepMs,
                            footerMessage = footerMsg,
                            footerIsError = footerIsError
                        )
                    } else {
                        probeReadoutText?.let { readout ->
                            when {
                                finalAbortMsg != null -> {
                                    readout.text = finalAbortMsg
                                    readout.setTextColor(COLOR_PROBE_RED)
                                }

                                wasCancelled -> {
                                    readout.text = getString(
                                        R.string.overlay_probe_stopped,
                                        0,
                                        requestedCount
                                    )
                                    readout.setTextColor(COLOR_PROBE_MUTED)
                                }

                                else -> {
                                    readout.setText(R.string.overlay_probe_price_timeout)
                                    readout.setTextColor(COLOR_PROBE_RED)
                                }
                            }
                        }
                    }

                    if (runPhase == RunPhase.IDLE) {
                        setCollapsed(false)
                    }
                    updateToolsUi()
                    updatePillUi()
                    requestClampToScreen()
                }
            }
        }
    }

    protected fun showProbeApplyStatus(message: String, isError: Boolean) {
        val statusView = probeApplyStatusText ?: return
        statusView.text = message
        statusView.setTextColor(if (isError) errorColor(statusView) else COLOR_GREEN)
        statusView.visibility = View.VISIBLE
        requestClampToScreen()
    }

    companion object {
        private const val COMMON_PREFS_NAME = "autoclick_prefs"
        private const val KEY_PROBE_SAMPLE_COUNT = "probe_sample_count"
        private const val KEY_PROBE_MODE = "probe_mode"
        private const val KEY_PROBE_OFFSET_MS = "probe_offset_ms"
        private const val KEY_PROBE_RUNS = "probe_runs"
        private const val KEY_PROBE_STEP_MS = "probe_step_ms"
        private const val KEY_PROBE_GAP_SECONDS = "probe_gap_seconds"
        private const val KEY_PROBE_DROP_TIME = "probe_drop_time"
        private const val KEY_PROBE_NORMAL_PRICE = "probe_normal_rp"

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

        private val COLOR_PROBE_TEXT = Color.rgb(230, 232, 236)
        private val COLOR_PROBE_MUTED = Color.rgb(154, 163, 178)
        private val COLOR_PROBE_SUMMARY = Color.rgb(240, 242, 245)
        private val COLOR_PROBE_GREEN = Color.rgb(129, 199, 132)
        private val COLOR_PROBE_AMBER = Color.rgb(255, 183, 77)
        private val COLOR_PROBE_RED = Color.rgb(239, 83, 80)
    }
}
