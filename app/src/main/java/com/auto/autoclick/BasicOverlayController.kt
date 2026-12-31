package com.auto.autoclick

import android.view.View
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textview.MaterialTextView
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Floating overlay controller for Basic AutoClick (`Single | Repeat` timer mode).
 * Persists all configuration under its own [modePrefsName] namespace.
 */
class BasicOverlayController(host: OverlayHost) : BaseOverlayController(host) {

    private data class BasicRunConfig(
        val mode: ClickMode,
        val targetX: Float,
        val targetY: Float,
        val intervalMs: Long,
        val durationMs: Long,
        val strokeDurationMs: Long
    ) : PreparedRun

    private data class BasicOutcome(
        val mode: ClickMode,
        val totalTaps: Int
    ) : RunOutcome

    override val kind: OverlayKind = OverlayKind.BASIC
    override val layoutResId: Int = R.layout.overlay_basic
    override val panelTitleRes: Int = R.string.overlay_title_basic
    override val modePrefsName: String = PREFS_NAME
    override val markerSlots: List<TargetSlot> = listOf(TargetSlot.SINGLE, TargetSlot.PROBE)

    private var clickMode = ClickMode.REPEAT
    private var activeRunMode = ClickMode.REPEAT

    private var clickModeToggle: MaterialButtonToggleGroup? = null
    private var modeSingleButton: MaterialButton? = null
    private var modeRepeatButton: MaterialButton? = null
    private var repeatOptionsRow: View? = null
    private var intervalInput: EditText? = null
    private var durationInput: EditText? = null
    private var targetCoordText: MaterialTextView? = null
    private var setTargetButton: MaterialButton? = null

    override fun bindModeViews(root: View) {
        clickModeToggle = root.findViewById(R.id.clickModeToggle)
        modeSingleButton = root.findViewById(R.id.modeSingleButton)
        modeRepeatButton = root.findViewById(R.id.modeRepeatButton)
        repeatOptionsRow = root.findViewById(R.id.repeatOptionsRow)
        intervalInput = root.findViewById(R.id.intervalInput)
        durationInput = root.findViewById(R.id.durationInput)
        targetCoordText = root.findViewById(R.id.targetCoordText)
        setTargetButton = root.findViewById(R.id.setTargetButton)
    }

    override fun clearModeViewRefs() {
        clickModeToggle = null
        modeSingleButton = null
        modeRepeatButton = null
        repeatOptionsRow = null
        intervalInput = null
        durationInput = null
        targetCoordText = null
        setTargetButton = null
    }

    override fun loadModeSettings() {
        val savedMode = modePrefs.getString(KEY_BASIC_MODE, ClickMode.REPEAT.name)
        clickMode = if (savedMode == ClickMode.SINGLE.name) ClickMode.SINGLE else ClickMode.REPEAT

        val intervalMs = modePrefs.getLong(KEY_INTERVAL_MS, ClickSchedule.DEFAULT_INTERVAL_MS)
            .coerceIn(ClickSchedule.MIN_INTERVAL_MS, ClickSchedule.MAX_INTERVAL_MS)
        val durationMs = modePrefs.getLong(KEY_DURATION_MS, ClickSchedule.DEFAULT_DURATION_MS)
            .coerceIn(ClickSchedule.MIN_DURATION_MS, ClickSchedule.MAX_DURATION_MS)

        intervalInput?.setText(intervalMs.toString())
        durationInput?.setText(durationMs.toString())
        applyClickModeUi()
    }

    override fun installModeInteractions() {
        setTargetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            markers.togglePlacement(TargetSlot.SINGLE)
        }

        clickModeToggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selected = if (checkedId == R.id.modeSingleButton) ClickMode.SINGLE else ClickMode.REPEAT
            if (selected != clickMode) {
                clearInputFocusAndRestoreFlags()
                markers.getActiveEditingSlot()?.let { markers.lock(it, restorePanel = false) }
                clickMode = selected
                if (!isLoadingPrefs) {
                    modePrefs.edit().putString(KEY_BASIC_MODE, selected.name).apply()
                }
                applyClickModeUi()
                updateTargetUi()
                updateRunUi()
                requestLayoutRefresh()
            }
        }

        intervalInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseIntervalMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                modePrefs.edit().putLong(KEY_INTERVAL_MS, ms).apply()
            }
        }

        durationInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseDurationMs(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                modePrefs.edit().putLong(KEY_DURATION_MS, ms).apply()
            }
        }
    }

    override fun modeInputs(): List<EditText> = listOfNotNull(intervalInput, durationInput)

    override fun resolveMarkerForInspector(): TargetSlot? {
        return TargetSlot.SINGLE.takeIf { markers.getCoordinates(it) != null }
    }

    override fun resolveProbeCoordinates(): TargetCoordinates? {
        return markers.getLockedCoordinates(TargetSlot.PROBE)
            ?: markers.getLockedCoordinates(TargetSlot.SINGLE)
    }

    override fun formatProbePinStatus(): String {
        if (markers.getState(TargetSlot.PROBE) == TargetState.EDITING) {
            return getString(R.string.overlay_probe_pin_editing)
        }
        val probeCoords = markers.getLockedCoordinates(TargetSlot.PROBE)
        if (probeCoords != null) {
            return getString(
                R.string.overlay_probe_pin_custom,
                probeCoords.rawX.roundToInt(),
                probeCoords.rawY.roundToInt()
            )
        }
        val singleCoords = markers.getLockedCoordinates(TargetSlot.SINGLE)
        if (singleCoords != null) {
            return getString(
                R.string.overlay_probe_pin_target,
                singleCoords.rawX.roundToInt(),
                singleCoords.rawY.roundToInt()
            )
        }
        return getString(R.string.overlay_probe_pin_unset)
    }

    override fun getProbeMissingPinErrorRes(): Int = R.string.overlay_probe_no_pin

    override fun getProbeApplyButtonTextRes(): Int = R.string.overlay_probe_apply_lead

    override fun applyProbeResult(result: CheckoutProbeResult) {
        applyLeadTimeMs(result.estLeadMs)
    }

    override fun hasDedicatedProbePinTool(): Boolean = true

    override fun isDedicatedProbePinSet(): Boolean = markers.getState(TargetSlot.PROBE) == TargetState.LOCKED

    override fun isDedicatedProbePinEditing(): Boolean = markers.getState(TargetSlot.PROBE) == TargetState.EDITING

    override fun onProbePinSetClicked() {
        markers.togglePlacement(TargetSlot.PROBE)
    }

    override fun onProbePinClearClicked() {
        markers.clearSlot(TargetSlot.PROBE)
        clearPersistedMarker(TargetSlot.PROBE)
    }

    override fun prepareRun(): PreparedRun? {
        val target = markers.getLockedCoordinates(TargetSlot.SINGLE)
        if (target == null) {
            showStatusError(getString(R.string.overlay_status_target_required))
            return null
        }

        val mode = clickMode
        var intervalMs = 0L
        var durationMs = 0L
        var strokeDurationMs = ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS

        if (mode == ClickMode.REPEAT) {
            val parsedInterval = ClickSchedule.parseIntervalMs(intervalInput?.text?.toString().orEmpty())
            if (parsedInterval == null) {
                showStatusError(getString(R.string.overlay_status_invalid_interval))
                return null
            }
            val parsedDuration = ClickSchedule.parseDurationMs(durationInput?.text?.toString().orEmpty())
            if (parsedDuration == null) {
                showStatusError(getString(R.string.overlay_status_invalid_duration))
                return null
            }
            intervalMs = parsedInterval
            durationMs = parsedDuration
            strokeDurationMs = ClickSchedule.computeSafeStrokeDurationMs(parsedInterval)
            modePrefs.edit()
                .putString(KEY_BASIC_MODE, mode.name)
                .putLong(KEY_INTERVAL_MS, parsedInterval)
                .putLong(KEY_DURATION_MS, parsedDuration)
                .apply()
        } else {
            modePrefs.edit().putString(KEY_BASIC_MODE, mode.name).apply()
        }

        activeRunMode = mode
        return BasicRunConfig(
            mode = mode,
            targetX = target.rawX,
            targetY = target.rawY,
            intervalMs = intervalMs,
            durationMs = durationMs,
            strokeDurationMs = strokeDurationMs
        )
    }

    override suspend fun executeModeRun(
        runToken: Int,
        resolved: ResolvedTarget,
        prepared: PreparedRun
    ): RunOutcome? {
        val cfg = prepared as BasicRunConfig
        val endEpochMs = resolved.targetEpochMs + cfg.durationMs

        return when (cfg.mode) {
            ClickMode.SINGLE -> {
                if (host.dispatchTap(cfg.targetX, cfg.targetY, cfg.strokeDurationMs)) {
                    tapsDispatched.incrementAndGet()
                }
                BasicOutcome(cfg.mode, tapsDispatched.get())
            }

            ClickMode.REPEAT -> {
                var nextTapMs = resolved.targetEpochMs
                var finishedNormally = false
                while (currentCoroutineContext().isActive) {
                    val nowMs = host.ntpClient.currentInternetTimeMs() ?: break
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

                    if (host.dispatchTap(cfg.targetX, cfg.targetY, cfg.strokeDurationMs)) {
                        tapsDispatched.incrementAndGet()
                    }

                    nextTapMs += cfg.intervalMs
                    val afterMs = host.ntpClient.currentInternetTimeMs() ?: break
                    if (nextTapMs < afterMs) {
                        val skipped = ((afterMs - nextTapMs) / cfg.intervalMs) + 1L
                        nextTapMs += skipped * cfg.intervalMs
                    }
                    if (nextTapMs >= endEpochMs) {
                        finishedNormally = true
                        break
                    }
                }
                if (finishedNormally) BasicOutcome(cfg.mode, tapsDispatched.get()) else null
            }
        }
    }

    override fun onRunCompleted(outcome: RunOutcome) {
        val basic = outcome as BasicOutcome
        lastStatusMessage = if (basic.mode == ClickMode.SINGLE && basic.totalTaps == 1) {
            getString(R.string.overlay_status_done_single)
        } else {
            getString(R.string.overlay_status_done, basic.totalTaps)
        }
        lastStatusIsError = false
    }

    override fun updateModeUi(isIdle: Boolean) {
        modeSingleButton?.isEnabled = isIdle
        modeRepeatButton?.isEnabled = isIdle
        setTargetButton?.isEnabled = isIdle
        applyClickModeUi()
    }

    override fun updateModeTargetUi(isIdle: Boolean) {
        formatAndStyleCoordView(
            slot = TargetSlot.SINGLE,
            coordView = targetCoordText,
            button = setTargetButton,
            isIdle = isIdle,
            unsetRes = R.string.overlay_target_unset,
            editingRes = R.string.overlay_target_editing,
            lockedRes = R.string.overlay_target_locked,
            setRes = R.string.overlay_set_target,
            lockRes = R.string.overlay_lock_target
        )
    }

    override fun computeModePillState(): PillState? {
        return if (runPhase == RunPhase.RUNNING) {
            PillState(
                dotColor = COLOR_GREEN,
                labelText = getString(R.string.overlay_pill_running),
                labelColor = COLOR_GREEN
            )
        } else {
            null
        }
    }

    override fun formatArmedStatus(target: ResolvedTarget, remaining: String): String {
        return when {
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
    }

    override fun formatRunningStatus(): String {
        return if (activeRunMode == ClickMode.SINGLE) {
            getString(R.string.overlay_status_running_single)
        } else {
            getString(R.string.overlay_status_running, tapsDispatched.get())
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
        repeatOptionsRow?.visibility = if (clickMode == ClickMode.REPEAT) View.VISIBLE else View.GONE
    }

    companion object {
        const val PREFS_NAME = "autoclick_basic_prefs"
        private const val KEY_BASIC_MODE = "basic_mode"
        private const val KEY_INTERVAL_MS = "basic_interval_ms"
        private const val KEY_DURATION_MS = "basic_duration_ms"
    }
}
