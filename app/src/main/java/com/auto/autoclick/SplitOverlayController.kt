package com.auto.autoclick

import android.os.SystemClock
import android.view.View
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.textview.MaterialTextView
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Floating overlay controller for Split Voucher mode (T1 Claim -> T2 Enter -> T3 Order).
 *
 * Persists all configuration and pin coordinates under its own [modePrefsName] namespace.
 * T1 defaults to `Until claimed`, spamming T1 until a claimed keyword appears inside a
 * strict bounding box around T1 (±150px x ±100px) in `com.shopee.id`.
 */
class SplitOverlayController(host: OverlayHost) : BaseOverlayController(host) {

    private data class SplitRunConfig(
        val config: SplitConfig,
        val t1X: Float,
        val t1Y: Float,
        val t2X: Float,
        val t2Y: Float,
        val t3X: Float,
        val t3Y: Float
    ) : PreparedRun

    private sealed class SplitOutcome : RunOutcome {
        data class Completed(val totalTaps: Int) : SplitOutcome()
        data class T1Failed(val t1Taps: Int) : SplitOutcome()
        data class AbortedPriceTooHigh(val priceRp: Long) : SplitOutcome()
        data class TimedOut(val watchText: String, val waitingForPrice: Boolean) : SplitOutcome()
    }

    override val kind: OverlayKind = OverlayKind.SPLIT
    override val layoutResId: Int = R.layout.overlay_split
    override val panelTitleRes: Int = R.string.overlay_title_split
    override val modePrefsName: String = PREFS_NAME
    override val markerSlots: List<TargetSlot> = listOf(TargetSlot.T1, TargetSlot.T2, TargetSlot.T3)

    private var splitT1Mode = SplitConfig.DEFAULT_T1_MODE
    private var splitT2ToT3Mode = T2ToT3Mode.WAIT_TEXT
    private var activeSplitConfig: SplitConfig? = null
    private var splitStage = SplitStage.NONE
    private var splitT1TapCount = 0
    private var lastSplitInspectedSlot: TargetSlot = TargetSlot.T1

    // Split view references
    private var splitPinsToggleButton: MaterialButton? = null
    private var splitT1CoordText: MaterialTextView? = null
    private var splitT1SetButton: MaterialButton? = null
    private var splitT2CoordText: MaterialTextView? = null
    private var splitT2SetButton: MaterialButton? = null
    private var splitT3CoordText: MaterialTextView? = null
    private var splitT3SetButton: MaterialButton? = null

    private var splitT1ModeToggle: MaterialButtonToggleGroup? = null
    private var splitT1UntilClaimedButton: MaterialButton? = null
    private var splitT1FixedCountButton: MaterialButton? = null
    private var splitT1IntervalInput: EditText? = null
    private var splitHandoffInput: EditText? = null
    private var splitT1UntilClaimedGroup: View? = null
    private var splitT1MaxInput: EditText? = null
    private var splitT1T2OnTimeoutCheckbox: MaterialCheckBox? = null
    private var splitT1KeywordsInput: EditText? = null
    private var splitT1FixedCountGroup: View? = null
    private var splitT1CountInput: EditText? = null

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

    override fun bindModeViews(root: View) {
        splitPinsToggleButton = root.findViewById(R.id.splitPinsToggleButton)
        splitT1CoordText = root.findViewById(R.id.splitT1CoordText)
        splitT1SetButton = root.findViewById(R.id.splitT1SetButton)
        splitT2CoordText = root.findViewById(R.id.splitT2CoordText)
        splitT2SetButton = root.findViewById(R.id.splitT2SetButton)
        splitT3CoordText = root.findViewById(R.id.splitT3CoordText)
        splitT3SetButton = root.findViewById(R.id.splitT3SetButton)

        splitT1ModeToggle = root.findViewById(R.id.splitT1ModeToggle)
        splitT1UntilClaimedButton = root.findViewById(R.id.splitT1UntilClaimedButton)
        splitT1FixedCountButton = root.findViewById(R.id.splitT1FixedCountButton)
        splitT1IntervalInput = root.findViewById(R.id.splitT1IntervalInput)
        splitHandoffInput = root.findViewById(R.id.splitHandoffInput)
        splitT1UntilClaimedGroup = root.findViewById(R.id.splitT1UntilClaimedGroup)
        splitT1MaxInput = root.findViewById(R.id.splitT1MaxInput)
        splitT1T2OnTimeoutCheckbox = root.findViewById(R.id.splitT1T2OnTimeoutCheckbox)
        splitT1KeywordsInput = root.findViewById(R.id.splitT1KeywordsInput)
        splitT1FixedCountGroup = root.findViewById(R.id.splitT1FixedCountGroup)
        splitT1CountInput = root.findViewById(R.id.splitT1CountInput)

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
    }

    override fun clearModeViewRefs() {
        splitPinsToggleButton = null
        splitT1CoordText = null
        splitT1SetButton = null
        splitT2CoordText = null
        splitT2SetButton = null
        splitT3CoordText = null
        splitT3SetButton = null

        splitT1ModeToggle = null
        splitT1UntilClaimedButton = null
        splitT1FixedCountButton = null
        splitT1IntervalInput = null
        splitHandoffInput = null
        splitT1UntilClaimedGroup = null
        splitT1MaxInput = null
        splitT1T2OnTimeoutCheckbox = null
        splitT1KeywordsInput = null
        splitT1FixedCountGroup = null
        splitT1CountInput = null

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
    }

    override fun loadModeSettings() {
        splitStage = SplitStage.NONE
        splitT1TapCount = 0

        val pinsVisible = modePrefs.getBoolean(KEY_SPLIT_PINS_VISIBLE, true)
        markers.setPinsVisible(pinsVisible)

        val t1ModeName = modePrefs.getString(KEY_SPLIT_T1_MODE, SplitConfig.DEFAULT_T1_MODE.name)
        splitT1Mode = if (t1ModeName == T1Mode.FIXED_COUNT.name) {
            T1Mode.FIXED_COUNT
        } else {
            T1Mode.UNTIL_CLAIMED
        }

        val t1Count = modePrefs.getInt(KEY_SPLIT_T1_COUNT, SplitConfig.DEFAULT_T1_TAP_COUNT)
            .coerceIn(SplitConfig.MIN_T1_TAP_COUNT, SplitConfig.MAX_T1_TAP_COUNT)
        val t1Interval = modePrefs.getLong(KEY_SPLIT_T1_INTERVAL_MS, SplitConfig.DEFAULT_T1_INTERVAL_MS)
            .coerceIn(SplitConfig.MIN_T1_INTERVAL_MS, SplitConfig.MAX_T1_INTERVAL_MS)
        val t1MaxMs = modePrefs.getLong(KEY_SPLIT_T1_MAX_MS, SplitConfig.DEFAULT_T1_MAX_MS)
            .coerceIn(SplitConfig.MIN_T1_MAX_MS, SplitConfig.MAX_T1_MAX_MS)
        val t1Keywords = modePrefs.getString(KEY_SPLIT_T1_KEYWORDS, SplitConfig.DEFAULT_T1_CLAIMED_KEYWORDS)
            ?: SplitConfig.DEFAULT_T1_CLAIMED_KEYWORDS
        val t1T2OnTimeout = modePrefs.getBoolean(
            KEY_SPLIT_T1_T2_ON_TIMEOUT,
            SplitConfig.DEFAULT_T1_T2_ON_TIMEOUT
        )
        val handoffMs = modePrefs.getLong(KEY_SPLIT_HANDOFF_MS, SplitConfig.DEFAULT_HANDOFF_DELAY_MS)
            .coerceIn(SplitConfig.MIN_HANDOFF_DELAY_MS, SplitConfig.MAX_HANDOFF_DELAY_MS)

        val modeName = modePrefs.getString(KEY_SPLIT_T2_T3_MODE, T2ToT3Mode.WAIT_TEXT.name)
        splitT2ToT3Mode = if (modeName == T2ToT3Mode.FIXED_DELAY.name) {
            T2ToT3Mode.FIXED_DELAY
        } else {
            T2ToT3Mode.WAIT_TEXT
        }
        val waitText = modePrefs.getString(KEY_SPLIT_WAIT_TEXT, SplitConfig.DEFAULT_WAIT_TEXT)
            ?: SplitConfig.DEFAULT_WAIT_TEXT
        val waitPrice = modePrefs.getBoolean(KEY_SPLIT_WAIT_PRICE, SplitConfig.DEFAULT_WAIT_PRICE)
        val maxPriceText = if (modePrefs.contains(KEY_SPLIT_MAX_PRICE_RP)) {
            val savedMaxPrice = modePrefs.getLong(KEY_SPLIT_MAX_PRICE_RP, 0L)
            if (savedMaxPrice in SplitConfig.MIN_MAX_PRICE_RP..SplitConfig.MAX_MAX_PRICE_RP) {
                savedMaxPrice.toString()
            } else {
                ""
            }
        } else {
            ""
        }
        val postDetectMs = modePrefs.getLong(KEY_SPLIT_POST_DETECT_MS, SplitConfig.DEFAULT_POST_DETECT_DELAY_MS)
            .coerceIn(SplitConfig.MIN_POST_DETECT_DELAY_MS, SplitConfig.MAX_POST_DETECT_DELAY_MS)
        val timeoutMs = modePrefs.getLong(KEY_SPLIT_TIMEOUT_MS, SplitConfig.DEFAULT_WAIT_TIMEOUT_MS)
            .coerceIn(SplitConfig.MIN_WAIT_TIMEOUT_MS, SplitConfig.MAX_WAIT_TIMEOUT_MS)
        val fixedDelayMs = modePrefs.getLong(KEY_SPLIT_FIXED_DELAY_MS, SplitConfig.DEFAULT_FIXED_DELAY_MS)
            .coerceIn(SplitConfig.MIN_FIXED_DELAY_MS, SplitConfig.MAX_FIXED_DELAY_MS)

        splitT1CountInput?.setText(t1Count.toString())
        splitT1IntervalInput?.setText(t1Interval.toString())
        splitT1MaxInput?.setText(t1MaxMs.toString())
        splitT1KeywordsInput?.setText(t1Keywords)
        splitT1T2OnTimeoutCheckbox?.isChecked = t1T2OnTimeout
        splitHandoffInput?.setText(handoffMs.toString())
        splitWaitTextInput?.setText(waitText)
        splitWaitPriceCheckbox?.isChecked = waitPrice
        splitMaxPriceInput?.setText(maxPriceText)
        splitPostDetectInput?.setText(postDetectMs.toString())
        splitTimeoutInput?.setText(timeoutMs.toString())
        splitFixedDelayInput?.setText(fixedDelayMs.toString())

        applySplitT1ModeUi()
        applySplitT2T3ModeUi()
        updateWaitPriceInputState()
    }

    override fun installModeInteractions() {
        splitT1SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            markers.togglePlacement(TargetSlot.T1)
        }

        splitT2SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            markers.togglePlacement(TargetSlot.T2)
        }

        splitT3SetButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            if (runPhase != RunPhase.IDLE) return@setOnClickListener
            markers.togglePlacement(TargetSlot.T3)
        }

        splitPinsToggleButton?.setOnClickListener {
            clearInputFocusAndRestoreFlags()
            val nextVisible = !markers.arePinsVisible()
            markers.setPinsVisible(nextVisible)
            modePrefs.edit().putBoolean(KEY_SPLIT_PINS_VISIBLE, nextVisible).apply()
            updateTargetUi()
        }

        splitT1ModeToggle?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val selected = if (checkedId == R.id.splitT1FixedCountButton) {
                T1Mode.FIXED_COUNT
            } else {
                T1Mode.UNTIL_CLAIMED
            }
            if (selected != splitT1Mode) {
                clearInputFocusAndRestoreFlags()
                splitT1Mode = selected
                if (!isLoadingPrefs) {
                    modePrefs.edit().putString(KEY_SPLIT_T1_MODE, selected.name).apply()
                }
                applySplitT1ModeUi()
                requestClampToScreen()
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
                    modePrefs.edit().putString(KEY_SPLIT_T2_T3_MODE, selected.name).apply()
                }
                applySplitT2T3ModeUi()
                requestClampToScreen()
            }
        }

        splitT1CountInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val count = ClickSchedule.parseT1TapCount(editable?.toString().orEmpty()) ?: return@doAfterTextChanged
                modePrefs.edit().putInt(KEY_SPLIT_T1_COUNT, count).apply()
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
                modePrefs.edit().putLong(KEY_SPLIT_T1_INTERVAL_MS, ms).apply()
            }
        }

        splitT1MaxInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val ms = ClickSchedule.parseBoundedLong(
                    editable?.toString().orEmpty(),
                    SplitConfig.MIN_T1_MAX_MS,
                    SplitConfig.MAX_T1_MAX_MS
                ) ?: return@doAfterTextChanged
                modePrefs.edit().putLong(KEY_SPLIT_T1_MAX_MS, ms).apply()
            }
        }

        splitT1KeywordsInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty()
                if (ClickSchedule.parseClaimedKeywords(raw).isNotEmpty()) {
                    modePrefs.edit().putString(KEY_SPLIT_T1_KEYWORDS, raw.trim()).apply()
                }
            }
        }

        splitT1T2OnTimeoutCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                modePrefs.edit().putBoolean(KEY_SPLIT_T1_T2_ON_TIMEOUT, isChecked).apply()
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
                modePrefs.edit().putLong(KEY_SPLIT_HANDOFF_MS, ms).apply()
            }
        }

        splitWaitTextInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val text = editable?.toString().orEmpty().trim()
                if (text.isNotEmpty()) {
                    modePrefs.edit().putString(KEY_SPLIT_WAIT_TEXT, text).apply()
                }
            }
        }

        splitWaitPriceCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                if (!isChecked) {
                    clearInputFocusAndRestoreFlags()
                }
                modePrefs.edit().putBoolean(KEY_SPLIT_WAIT_PRICE, isChecked).apply()
            }
            updateWaitPriceInputState()
        }

        splitMaxPriceInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty().trim()
                if (raw.isEmpty()) {
                    modePrefs.edit().remove(KEY_SPLIT_MAX_PRICE_RP).apply()
                } else {
                    val value = ClickSchedule.parseBoundedLong(
                        raw,
                        SplitConfig.MIN_MAX_PRICE_RP,
                        SplitConfig.MAX_MAX_PRICE_RP
                    ) ?: return@doAfterTextChanged
                    modePrefs.edit().putLong(KEY_SPLIT_MAX_PRICE_RP, value).apply()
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
                modePrefs.edit().putLong(KEY_SPLIT_POST_DETECT_MS, ms).apply()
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
                modePrefs.edit().putLong(KEY_SPLIT_TIMEOUT_MS, ms).apply()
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
                modePrefs.edit().putLong(KEY_SPLIT_FIXED_DELAY_MS, ms).apply()
            }
        }
    }

    override fun modeInputs(): List<EditText> = listOfNotNull(
        splitT1IntervalInput,
        splitHandoffInput,
        splitT1MaxInput,
        splitT1KeywordsInput,
        splitT1CountInput,
        splitWaitTextInput,
        splitMaxPriceInput,
        splitPostDetectInput,
        splitTimeoutInput,
        splitFixedDelayInput
    )

    override fun onMarkerEditingStarted(slot: TargetSlot) {
        lastSplitInspectedSlot = slot
    }

    override fun resolveMarkerForInspector(): TargetSlot? {
        return lastSplitInspectedSlot.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T1.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T2.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T3.takeIf { markers.getCoordinates(it) != null }
    }

    override fun prepareRun(): PreparedRun? {
        val t1 = markers.getLockedCoordinates(TargetSlot.T1)
        val t2 = markers.getLockedCoordinates(TargetSlot.T2)
        val t3 = markers.getLockedCoordinates(TargetSlot.T3)
        if (t1 == null || t2 == null || t3 == null) {
            showStatusError(getString(R.string.overlay_status_split_targets_required))
            return null
        }

        val validated = parseSplitConfigOrReportError() ?: return null
        persistSplitConfig(validated)
        activeSplitConfig = validated
        splitStage = SplitStage.ARMED
        splitT1TapCount = 0

        return SplitRunConfig(
            config = validated,
            t1X = t1.rawX,
            t1Y = t1.rawY,
            t2X = t2.rawX,
            t2Y = t2.rawY,
            t3X = t3.rawX,
            t3Y = t3.rawY
        )
    }

    override suspend fun executeModeRun(
        runToken: Int,
        resolved: ResolvedTarget,
        prepared: PreparedRun
    ): RunOutcome? {
        val run = prepared as SplitRunConfig
        val config = run.config

        // Step 1: T1 (Claim) — either "Until claimed" (default) or "Fixed count" (1-15).
        val t1StrokeMs = ClickSchedule.computeSafeStrokeDurationMs(config.t1IntervalMs)
        var t1Taps = 0
        postSplitStage(runToken, SplitStage.T1, t1Taps)

        if (config.t1Mode == T1Mode.UNTIL_CLAIMED) {
            val t1StartElapsed = SystemClock.elapsedRealtime()
            val t1DeadlineElapsed = t1StartElapsed + config.t1MaxMs
            val keywords = ClickSchedule.parseClaimedKeywords(config.t1ClaimedKeywords)
            val t1CenterX = run.t1X.roundToInt()
            val t1CenterY = run.t1Y.roundToInt()
            var claimed = false
            var nextTapElapsed = t1StartElapsed

            while (currentCoroutineContext().isActive) {
                if (isT1Claimed(t1CenterX, t1CenterY, keywords)) {
                    claimed = true
                    break
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nowElapsed >= t1DeadlineElapsed) {
                    break
                }

                val waitUntilTapMs = nextTapElapsed - nowElapsed
                if (waitUntilTapMs > 0L) {
                    val remainingToDeadline = (t1DeadlineElapsed - nowElapsed).coerceAtLeast(1L)
                    delay(minOf(waitUntilTapMs, SPLIT_WAIT_POLL_MS, remainingToDeadline))
                    continue
                }

                host.awaitGestureIdle(t1StrokeMs + 120L)
                if (!currentCoroutineContext().isActive) return null
                if (isT1Claimed(t1CenterX, t1CenterY, keywords)) {
                    claimed = true
                    break
                }
                if (SystemClock.elapsedRealtime() >= t1DeadlineElapsed) {
                    break
                }

                val dispatchElapsed = SystemClock.elapsedRealtime()
                if (host.dispatchTap(run.t1X, run.t1Y, t1StrokeMs)) {
                    t1Taps++
                    tapsDispatched.incrementAndGet()
                    postSplitStage(runToken, SplitStage.T1, t1Taps)
                }
                host.awaitGestureIdle(t1StrokeMs + 120L)
                nextTapElapsed = dispatchElapsed + config.t1IntervalMs
            }

            if (!currentCoroutineContext().isActive) return null
            if (!claimed && !config.t1T2OnTimeout) {
                return SplitOutcome.T1Failed(t1Taps)
            }
        } else {
            val t1StartElapsed = SystemClock.elapsedRealtime()
            for (i in 0 until config.t1TapCount) {
                if (!currentCoroutineContext().isActive) return null
                if (i > 0) {
                    val nextTapElapsed = t1StartElapsed + (i * config.t1IntervalMs)
                    val waitMs = nextTapElapsed - SystemClock.elapsedRealtime()
                    if (waitMs > 0L) {
                        delay(waitMs)
                    }
                }
                host.awaitGestureIdle(t1StrokeMs + 120L)
                if (!currentCoroutineContext().isActive) return null
                if (host.dispatchTap(run.t1X, run.t1Y, t1StrokeMs)) {
                    t1Taps++
                    tapsDispatched.incrementAndGet()
                    postSplitStage(runToken, SplitStage.T1, t1Taps)
                }
                host.awaitGestureIdle(t1StrokeMs + 120L)
            }
        }

        // Step 2: T1 -> T2 Handoff Delay.
        if (config.handoffDelayMs > 0L) {
            postSplitStage(runToken, SplitStage.HANDOFF, t1Taps)
            delay(config.handoffDelayMs)
        }
        if (!currentCoroutineContext().isActive) return null

        // Step 3: T2 (Enter) - single tap.
        postSplitStage(runToken, SplitStage.T2, t1Taps)
        host.awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
        if (host.dispatchTap(run.t2X, run.t2Y, ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS)) {
            tapsDispatched.incrementAndGet()
        }
        host.awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)

        // Step 4: Wait condition between T2 and T3 (preserved unchanged).
        postSplitStage(runToken, SplitStage.WAITING_T3, t1Taps)
        if (config.t2ToT3Mode == T2ToT3Mode.WAIT_TEXT) {
            val deadlineElapsedMs = SystemClock.elapsedRealtime() + config.waitTimeoutMs
            val tracker = PriceWaitTracker(
                waitPrice = config.waitPrice,
                maxPriceRp = config.maxPriceRp
            )
            var currentWaitStage = SplitStage.WAITING_T3
            var ready = false

            while (currentCoroutineContext().isActive) {
                val currentWindows = host.getInteractiveWindows()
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
                            postSplitStage(runToken, SplitStage.WAITING_T3, t1Taps)
                        }
                    }

                    WaitTextDecision.WAIT_PRICE -> {
                        if (currentWaitStage != SplitStage.WAITING_PRICE) {
                            currentWaitStage = SplitStage.WAITING_PRICE
                            postSplitStage(runToken, SplitStage.WAITING_PRICE, t1Taps)
                        }
                    }

                    WaitTextDecision.ABORT_PRICE_TOO_HIGH -> {
                        return SplitOutcome.AbortedPriceTooHigh(evaluation.observedPrice ?: 0L)
                    }

                    WaitTextDecision.READY -> {
                        if (config.postDetectDelayMs > 0L) {
                            delay(config.postDetectDelayMs)
                            if (!currentCoroutineContext().isActive) return null
                            val postDelayWindows = host.getInteractiveWindows()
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
            if (!currentCoroutineContext().isActive) return null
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

        if (!currentCoroutineContext().isActive) return null

        // Step 5: T3 (Order) - single tap.
        host.awaitGestureIdle(ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS + 120L)
        if (host.dispatchTap(run.t3X, run.t3Y, ClickSchedule.SINGLE_TAP_STROKE_DURATION_MS)) {
            tapsDispatched.incrementAndGet()
        }
        return SplitOutcome.Completed(tapsDispatched.get())
    }

    private fun isT1Claimed(centerX: Int, centerY: Int, keywords: List<String>): Boolean {
        val currentWindows = host.getInteractiveWindows()
        return NodeInspector.hasClaimedKeywordInBox(
            windows = currentWindows,
            targetPackage = NodeInspector.SHOPEE_MAIN_PACKAGE,
            ownPackageName = host.ownPackageName,
            centerX = centerX,
            centerY = centerY,
            keywords = keywords,
            halfWidthPx = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
            halfHeightPx = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
        )
    }

    private fun postSplitStage(runToken: Int, stage: SplitStage, t1Count: Int) {
        postToMainIfActiveRun(runToken) {
            splitStage = stage
            splitT1TapCount = t1Count
            updateRunStatusLine()
            updatePillUi()
        }
    }

    override fun onRunCompleted(outcome: RunOutcome) {
        activeSplitConfig = null
        val splitOutcome = outcome as SplitOutcome
        when (splitOutcome) {
            is SplitOutcome.Completed -> {
                splitStage = SplitStage.DONE
                lastStatusMessage = getString(R.string.overlay_status_split_done, splitOutcome.totalTaps)
                lastStatusIsError = false
            }

            is SplitOutcome.T1Failed -> {
                splitStage = SplitStage.T1_FAIL
                splitT1TapCount = splitOutcome.t1Taps
                lastStatusMessage = getString(R.string.overlay_status_split_t1_fail, splitOutcome.t1Taps)
                lastStatusIsError = true
            }

            is SplitOutcome.AbortedPriceTooHigh -> {
                splitStage = SplitStage.ABORTED
                lastStatusMessage = getString(
                    R.string.overlay_status_split_abort_price,
                    NodeInspector.formatRupiah(splitOutcome.priceRp)
                )
                lastStatusIsError = true
            }

            is SplitOutcome.TimedOut -> {
                splitStage = SplitStage.TIMED_OUT
                lastStatusMessage = if (splitOutcome.waitingForPrice) {
                    getString(R.string.overlay_status_split_timeout_price)
                } else {
                    getString(R.string.overlay_status_split_timeout, splitOutcome.watchText)
                }
                lastStatusIsError = true
            }
        }
    }

    override fun onRunStopped() {
        activeSplitConfig = null
        splitStage = SplitStage.NONE
        splitT1TapCount = 0
    }

    override fun updateModeUi(isIdle: Boolean) {
        splitT1UntilClaimedButton?.isEnabled = isIdle
        splitT1FixedCountButton?.isEnabled = isIdle
        splitT1T2OnTimeoutCheckbox?.isEnabled = isIdle
        splitWaitPriceCheckbox?.isEnabled = isIdle
        updateWaitPriceInputState()
        splitModeWaitTextButton?.isEnabled = isIdle
        splitModeFixedDelayButton?.isEnabled = isIdle
        splitT1SetButton?.isEnabled = isIdle
        splitT2SetButton?.isEnabled = isIdle
        splitT3SetButton?.isEnabled = isIdle
    }

    override fun updateModeTargetUi(isIdle: Boolean) {
        updateSplitTargetRow(TargetSlot.T1, splitT1CoordText, splitT1SetButton, isIdle)
        updateSplitTargetRow(TargetSlot.T2, splitT2CoordText, splitT2SetButton, isIdle)
        updateSplitTargetRow(TargetSlot.T3, splitT3CoordText, splitT3SetButton, isIdle)
        splitPinsToggleButton?.setText(
            if (markers.arePinsVisible()) R.string.overlay_split_pins_hide else R.string.overlay_split_pins_show
        )
    }

    private fun updateSplitTargetRow(
        slot: TargetSlot,
        coordView: MaterialTextView?,
        button: MaterialButton?,
        isIdle: Boolean
    ) {
        formatAndStyleCoordView(
            slot = slot,
            coordView = coordView,
            button = button,
            isIdle = isIdle,
            unsetRes = R.string.overlay_split_coord_unset,
            editingRes = R.string.overlay_split_coord_editing,
            lockedRes = R.string.overlay_split_coord_locked,
            setRes = R.string.overlay_split_set,
            lockRes = R.string.overlay_split_lock
        )
    }

    override fun computeModePillState(): PillState? {
        if (runPhase == RunPhase.RUNNING) {
            return when (splitStage) {
                SplitStage.T1 -> PillState(
                    dotColor = COLOR_GREEN,
                    labelText = getString(R.string.overlay_pill_split_t1, splitT1TapCount),
                    labelColor = COLOR_GREEN
                )

                SplitStage.HANDOFF -> PillState(
                    dotColor = COLOR_AMBER,
                    labelText = getString(R.string.overlay_pill_split_handoff),
                    labelColor = COLOR_AMBER
                )

                SplitStage.T2 -> PillState(
                    dotColor = COLOR_GREEN,
                    labelText = getString(R.string.overlay_pill_split_t2),
                    labelColor = COLOR_GREEN
                )

                SplitStage.WAITING_T3 -> PillState(
                    dotColor = COLOR_AMBER,
                    labelText = getString(R.string.overlay_pill_split_wait),
                    labelColor = COLOR_AMBER
                )

                SplitStage.WAITING_PRICE -> PillState(
                    dotColor = COLOR_AMBER,
                    labelText = getString(R.string.overlay_pill_split_price),
                    labelColor = COLOR_AMBER
                )

                else -> PillState(
                    dotColor = COLOR_GREEN,
                    labelText = getString(R.string.overlay_pill_running),
                    labelColor = COLOR_GREEN
                )
            }
        }

        return when (splitStage) {
            SplitStage.DONE -> PillState(
                dotColor = COLOR_GREEN,
                labelText = getString(R.string.overlay_pill_split_done),
                labelColor = COLOR_GREEN
            )

            SplitStage.T1_FAIL -> {
                val err = errorColor()
                PillState(
                    dotColor = err,
                    labelText = getString(R.string.overlay_pill_split_t1_fail),
                    labelColor = err
                )
            }

            SplitStage.ABORTED -> {
                val err = errorColor()
                PillState(
                    dotColor = err,
                    labelText = getString(R.string.overlay_pill_split_abort),
                    labelColor = err
                )
            }

            SplitStage.TIMED_OUT -> {
                val err = errorColor()
                PillState(
                    dotColor = err,
                    labelText = getString(R.string.overlay_pill_split_timeout),
                    labelColor = err
                )
            }

            else -> null
        }
    }

    override fun formatArmedStatus(target: ResolvedTarget, remaining: String): String {
        return if (target.isNextDay) {
            getString(
                R.string.overlay_status_armed_split_tomorrow,
                target.formattedTarget,
                target.zoneLabel,
                remaining
            )
        } else {
            getString(
                R.string.overlay_status_armed_split_today,
                target.formattedTarget,
                target.zoneLabel,
                remaining
            )
        }
    }

    override fun formatRunningStatus(): String {
        val cfg = activeSplitConfig
        return when (splitStage) {
            SplitStage.T1 -> {
                if (cfg?.t1Mode == T1Mode.FIXED_COUNT) {
                    getString(R.string.overlay_status_split_t1_fixed, splitT1TapCount, cfg.t1TapCount)
                } else {
                    getString(R.string.overlay_status_split_t1, splitT1TapCount)
                }
            }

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
    }

    private fun applySplitT1ModeUi() {
        val checkedId = if (splitT1Mode == T1Mode.FIXED_COUNT) {
            R.id.splitT1FixedCountButton
        } else {
            R.id.splitT1UntilClaimedButton
        }
        splitT1ModeToggle?.let { toggle ->
            if (toggle.checkedButtonId != checkedId) {
                toggle.check(checkedId)
            }
        }
        splitT1UntilClaimedGroup?.visibility = if (splitT1Mode == T1Mode.UNTIL_CLAIMED) View.VISIBLE else View.GONE
        splitT1FixedCountGroup?.visibility = if (splitT1Mode == T1Mode.FIXED_COUNT) View.VISIBLE else View.GONE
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

    private fun parseSplitConfigOrReportError(): SplitConfig? {
        val t1IntervalMs = ClickSchedule.parseBoundedLong(
            splitT1IntervalInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_T1_INTERVAL_MS,
            SplitConfig.MAX_T1_INTERVAL_MS
        )
        if (t1IntervalMs == null) {
            showStatusError(getString(R.string.overlay_status_invalid_split_interval))
            return null
        }

        val t1Count = ClickSchedule.parseT1TapCount(splitT1CountInput?.text?.toString().orEmpty())
        val t1MaxMs = ClickSchedule.parseBoundedLong(
            splitT1MaxInput?.text?.toString().orEmpty(),
            SplitConfig.MIN_T1_MAX_MS,
            SplitConfig.MAX_T1_MAX_MS
        )
        val t1KeywordsRaw = splitT1KeywordsInput?.text?.toString().orEmpty().trim()
        val parsedKeywords = ClickSchedule.parseClaimedKeywords(t1KeywordsRaw)
        val t1T2OnTimeout = splitT1T2OnTimeoutCheckbox?.isChecked ?: SplitConfig.DEFAULT_T1_T2_ON_TIMEOUT

        if (splitT1Mode == T1Mode.UNTIL_CLAIMED) {
            if (t1MaxMs == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_t1_max))
                return null
            }
            if (parsedKeywords.isEmpty()) {
                showStatusError(getString(R.string.overlay_status_invalid_split_t1_keywords))
                return null
            }
        } else {
            if (t1Count == null) {
                showStatusError(getString(R.string.overlay_status_invalid_split_count))
                return null
            }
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
            t1Mode = splitT1Mode,
            t1TapCount = t1Count ?: SplitConfig.DEFAULT_T1_TAP_COUNT,
            t1IntervalMs = t1IntervalMs,
            t1MaxMs = t1MaxMs ?: SplitConfig.DEFAULT_T1_MAX_MS,
            t1ClaimedKeywords = t1KeywordsRaw.ifEmpty { SplitConfig.DEFAULT_T1_CLAIMED_KEYWORDS },
            t1T2OnTimeout = t1T2OnTimeout,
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
        val editor = modePrefs.edit()
            .putString(KEY_SPLIT_T1_MODE, config.t1Mode.name)
            .putInt(KEY_SPLIT_T1_COUNT, config.t1TapCount)
            .putLong(KEY_SPLIT_T1_INTERVAL_MS, config.t1IntervalMs)
            .putLong(KEY_SPLIT_T1_MAX_MS, config.t1MaxMs)
            .putString(KEY_SPLIT_T1_KEYWORDS, config.t1ClaimedKeywords)
            .putBoolean(KEY_SPLIT_T1_T2_ON_TIMEOUT, config.t1T2OnTimeout)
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

    companion object {
        const val PREFS_NAME = "autoclick_split_prefs"
        private const val KEY_SPLIT_PINS_VISIBLE = "split_pins_visible"
        private const val KEY_SPLIT_T1_MODE = "split_t1_mode"
        private const val KEY_SPLIT_T1_COUNT = "split_t1_count"
        private const val KEY_SPLIT_T1_INTERVAL_MS = "split_t1_interval_ms"
        private const val KEY_SPLIT_T1_MAX_MS = "split_t1_max_ms"
        private const val KEY_SPLIT_T1_KEYWORDS = "split_t1_keywords"
        private const val KEY_SPLIT_T1_T2_ON_TIMEOUT = "split_t1_t2_on_timeout"
        private const val KEY_SPLIT_HANDOFF_MS = "split_handoff_ms"
        private const val KEY_SPLIT_T2_T3_MODE = "split_t2_t3_mode"
        private const val KEY_SPLIT_WAIT_TEXT = "split_wait_text"
        private const val KEY_SPLIT_WAIT_PRICE = "split_wait_price"
        private const val KEY_SPLIT_MAX_PRICE_RP = "split_max_price_rp"
        private const val KEY_SPLIT_POST_DETECT_MS = "split_post_detect_ms"
        private const val KEY_SPLIT_TIMEOUT_MS = "split_timeout_ms"
        private const val KEY_SPLIT_FIXED_DELAY_MS = "split_fixed_delay_ms"

        private const val SPLIT_WAIT_POLL_MS = 25L
    }
}
