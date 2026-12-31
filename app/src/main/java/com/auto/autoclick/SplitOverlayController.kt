package com.auto.autoclick

import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.textview.MaterialTextView
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Floating overlay controller for Split Voucher mode (T1 Claim -> T2 Enter -> T3 Order).
 *
 * Persists all configuration and pin coordinates under its own [modePrefsName] namespace.
 * T1 defaults to `Until claimed`, spamming T1 until claimed via 3-way OR detection in
 * `com.shopee.id` (exact button-state keyword intersecting ±250px x ±120px around T1,
 * optional popup/toast substring match across all `com.shopee.id` windows and notifications,
 * OR optional page-change detection via activity class change / content swap).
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
        data class T1Failed(val t1Taps: Int, val failSnippet: String) : SplitOutcome()
        data class T1PermissionAborted(val t1Taps: Int) : SplitOutcome()
        data class AbortedPriceTooHigh(val priceRp: Long) : SplitOutcome()
        data class TimedOut(val watchText: String, val waitingForPrice: Boolean) : SplitOutcome()
    }

    private data class PageClassChange(
        val initialClassName: String,
        val newClassName: String,
        val elapsedMs: Long
    )

    private data class T1ClaimHit(
        val trigger: String,
        val detail: String
    )

    private data class PreRunSnapshot(
        val runToken: Int,
        val preCaptured: Boolean,
        val capturedAtElapsedMs: Long,
        val initialBoxTexts: List<String>,
        val initialAnchors: List<String>,
        val initialClassName: String?,
        val boxNodes: List<T1BoxNode>,
        val hasEnabledKlaimInBox: Boolean
    )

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

    @Volatile
    private var isT1PollingActive = false
    @Volatile
    private var isT1PageChangeEnabled = false
    @Volatile
    private var currentT1TapsDispatched = 0
    @Volatile
    private var t1RunStartElapsedMs = 0L
    @Volatile
    private var latestShopeeNonDialogClassName: String? = null
    @Volatile
    private var t1InitialClassName: String? = null
    private val pageClassChangeRef = AtomicReference<PageClassChange?>(null)
    private val preRunSnapshotRef = AtomicReference<PreRunSnapshot?>(null)
    private val lastPermissionEventElapsedMs = AtomicLong(Long.MIN_VALUE)
    private val t1WakeupChannel = Channel<Unit>(capacity = Channel.CONFLATED)
    private val recentToastLock = Any()
    private val recentToasts = ArrayDeque<Pair<String, Long>>()
    private val t1Logger = T1RunLogger()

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
    private var splitT1TriggerOnPageChangeCheckbox: MaterialCheckBox? = null
    private var splitT1PauseWhileClaimingCheckbox: MaterialCheckBox? = null
    private var splitT1KeywordsInput: EditText? = null
    private var splitT1PopupKeywordsInput: EditText? = null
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
        splitT1TriggerOnPageChangeCheckbox = root.findViewById(R.id.splitT1TriggerOnPageChangeCheckbox)
        splitT1PauseWhileClaimingCheckbox = root.findViewById(R.id.splitT1PauseWhileClaimingCheckbox)
        splitT1KeywordsInput = root.findViewById(R.id.splitT1KeywordsInput)
        splitT1PopupKeywordsInput = root.findViewById(R.id.splitT1PopupKeywordsInput)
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
        splitT1TriggerOnPageChangeCheckbox = null
        splitT1PauseWhileClaimingCheckbox = null
        splitT1KeywordsInput = null
        splitT1PopupKeywordsInput = null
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
        val t1PopupKeywords = modePrefs.getString(
            KEY_SPLIT_T1_POPUP_KEYWORDS,
            SplitConfig.DEFAULT_T1_POPUP_KEYWORDS
        ) ?: SplitConfig.DEFAULT_T1_POPUP_KEYWORDS
        val t1T2OnTimeout = modePrefs.getBoolean(
            KEY_SPLIT_T1_T2_ON_TIMEOUT,
            SplitConfig.DEFAULT_T1_T2_ON_TIMEOUT
        )
        val hasPageChangePref = modePrefs.contains(KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE)
        val t1TriggerOnPageChange = modePrefs.getBoolean(
            KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE,
            SplitConfig.DEFAULT_T1_TRIGGER_ON_PAGE_CHANGE
        )
        val t1PauseWhileClaiming = if (!hasPageChangePref && t1TriggerOnPageChange) {
            false
        } else {
            modePrefs.getBoolean(
                KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING,
                SplitConfig.DEFAULT_T1_PAUSE_WHILE_CLAIMING
            )
        }
        if (!hasPageChangePref) {
            modePrefs.edit()
                .putBoolean(KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE, t1TriggerOnPageChange)
                .putBoolean(KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING, t1PauseWhileClaiming)
                .apply()
        }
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
        splitT1PopupKeywordsInput?.setText(t1PopupKeywords)
        splitT1T2OnTimeoutCheckbox?.isChecked = t1T2OnTimeout
        splitT1TriggerOnPageChangeCheckbox?.isChecked = t1TriggerOnPageChange
        splitT1PauseWhileClaimingCheckbox?.isChecked = t1PauseWhileClaiming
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

        splitT1PopupKeywordsInput?.let { input ->
            installInputFocusHandling(input)
            input.doAfterTextChanged { editable ->
                if (isLoadingPrefs) return@doAfterTextChanged
                val raw = editable?.toString().orEmpty().trim()
                modePrefs.edit().putString(KEY_SPLIT_T1_POPUP_KEYWORDS, raw).apply()
            }
        }

        splitT1T2OnTimeoutCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                modePrefs.edit().putBoolean(KEY_SPLIT_T1_T2_ON_TIMEOUT, isChecked).apply()
            }
        }

        splitT1TriggerOnPageChangeCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                val editor = modePrefs.edit().putBoolean(KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE, isChecked)
                if (isChecked && splitT1PauseWhileClaimingCheckbox?.isChecked == true) {
                    splitT1PauseWhileClaimingCheckbox?.isChecked = false
                    editor.putBoolean(KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING, false)
                }
                editor.apply()
            }
        }

        splitT1PauseWhileClaimingCheckbox?.setOnCheckedChangeListener { _, isChecked ->
            if (!isLoadingPrefs) {
                modePrefs.edit().putBoolean(KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING, isChecked).apply()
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
        splitT1PopupKeywordsInput,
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

    override fun hasT1LogTool(): Boolean = true

    override fun getT1LogText(): String? = t1Logger.getLogText()

    override fun getT1LogSummary(): String? {
        val count = t1Logger.getLineCount()
        if (count <= 0) return null
        val exit = t1Logger.getExitSummary() ?: "running"
        return getString(R.string.overlay_t1_log_summary, count, exit)
    }

    override fun resolveMarkerForInspector(): TargetSlot? {
        return lastSplitInspectedSlot.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T1.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T2.takeIf { markers.getCoordinates(it) != null }
            ?: TargetSlot.T3.takeIf { markers.getCoordinates(it) != null }
    }

    override fun resolveProbeCoordinates(): TargetCoordinates? {
        return markers.getLockedCoordinates(TargetSlot.T2)
    }

    override fun formatProbePinStatus(): String {
        val t2Coords = markers.getLockedCoordinates(TargetSlot.T2)
        return if (t2Coords != null) {
            getString(
                R.string.overlay_probe_pin_t2_locked,
                t2Coords.rawX.roundToInt(),
                t2Coords.rawY.roundToInt()
            )
        } else {
            getString(R.string.overlay_probe_pin_t2_unset)
        }
    }

    override fun getProbeMissingPinErrorRes(): Int = R.string.overlay_probe_no_pin_t2

    override fun hasProbeApplyTool(): Boolean = true

    override fun getProbeApplyButtonTextRes(): Int = R.string.overlay_probe_apply_fixed_delay

    override fun applyProbeResult(result: CheckoutProbeResult) {
        val delayMs = result.recommendedFixedDelayMs
            .coerceIn(SplitConfig.MIN_FIXED_DELAY_MS, SplitConfig.MAX_FIXED_DELAY_MS)
        splitFixedDelayInput?.setText(delayMs.toString())
        modePrefs.edit().putLong(KEY_SPLIT_FIXED_DELAY_MS, delayMs).apply()
        showProbeApplyStatus(
            getString(
                R.string.overlay_probe_applied_fixed_delay,
                delayMs,
                result.medianTotalMs,
                result.jitterMs
            ),
            isError = false
        )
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
        preRunSnapshotRef.set(null)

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

    override fun preSnapshotLeadMs(prepared: PreparedRun): Long {
        val config = (prepared as SplitRunConfig).config
        return if (config.t1Mode == T1Mode.UNTIL_CLAIMED &&
            (config.t1TriggerOnPageChange || config.t1PauseWhileClaiming)
        ) {
            ClickSchedule.PRE_SNAPSHOT_LEAD_MS
        } else {
            0L
        }
    }

    override fun autoPostRunningBeforeExecute(prepared: PreparedRun): Boolean = false

    override suspend fun onBeforeTargetTime(
        runToken: Int,
        resolved: ResolvedTarget,
        prepared: PreparedRun,
        targetElapsedMs: Long
    ) {
        val run = prepared as SplitRunConfig
        val config = run.config
        if (config.t1Mode != T1Mode.UNTIL_CLAIMED) return

        val snapElapsed = SystemClock.elapsedRealtime()
        val snapshot = scanT1(
            centerX = run.t1X.roundToInt(),
            centerY = run.t1Y.roundToInt(),
            buttonKeywords = emptyList(),
            popupKeywords = emptyList(),
            collectVisibleTexts = config.t1TriggerOnPageChange
        )
        preRunSnapshotRef.set(
            PreRunSnapshot(
                runToken = runToken,
                preCaptured = true,
                capturedAtElapsedMs = snapElapsed,
                initialBoxTexts = snapshot.boxTexts,
                initialAnchors = snapshot.allVisibleTexts,
                initialClassName = latestShopeeNonDialogClassName,
                boxNodes = snapshot.boxNodes,
                hasEnabledKlaimInBox = snapshot.hasEnabledKlaimInBox
            )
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

        if (config.t1Mode == T1Mode.UNTIL_CLAIMED) {
            // Fire TAP #1 IMMEDIATELY at target time with zero getWindows()/node traversal IPC
            // and zero logger/UI allocations ahead of dispatchGesture().
            val targetElapsed = armedTargetElapsedMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
            val tap1DispatchElapsed = SystemClock.elapsedRealtime()
            val tap1Dispatched = host.dispatchTap(run.t1X, run.t1Y, t1StrokeMs)
            val tap1CallReturnElapsed = SystemClock.elapsedRealtime()

            notifyRunStarted(runToken)
            if (tap1Dispatched) {
                t1Taps = 1
                currentT1TapsDispatched = 1
                tapsDispatched.incrementAndGet()
            } else {
                currentT1TapsDispatched = 0
            }
            postSplitStage(runToken, SplitStage.T1, t1Taps)

            t1RunStartElapsedMs = targetElapsed
            val t1DeadlineElapsed = tap1DispatchElapsed + config.t1MaxMs
            val buttonKeywords = ClickSchedule.parseClaimedKeywords(config.t1ClaimedKeywords)
            val popupKeywords = ClickSchedule.parseClaimedKeywords(config.t1PopupKeywords)
            val t1CenterX = run.t1X.roundToInt()
            val t1CenterY = run.t1Y.roundToInt()
            val t1Box = NodeInspector.createCenteredBox(
                centerX = t1CenterX,
                centerY = t1CenterY,
                halfWidthPx = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
                halfHeightPx = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
            )
            t1Logger.start(
                t1X = t1CenterX,
                t1Y = t1CenterY,
                box = t1Box,
                intervalMs = config.t1IntervalMs,
                maxMs = config.t1MaxMs,
                pauseWhileClaiming = config.t1PauseWhileClaiming,
                triggerOnPageChange = config.t1TriggerOnPageChange,
                buttonKeywords = buttonKeywords,
                popupKeywords = popupKeywords
            )

            val tap1DriftMs = tap1DispatchElapsed - targetElapsed
            val tap1IpcMs = (tap1CallReturnElapsed - tap1DispatchElapsed).coerceAtLeast(0L)
            if (tap1Dispatched) {
                t1Logger.log(
                    relMs = tap1DriftMs,
                    message = "TAP #1 dispatch (${formatSignedMs(tap1DriftMs)} from target) ipc=${tap1IpcMs}ms"
                )
            } else {
                t1Logger.log(
                    relMs = tap1DriftMs,
                    message = "TAP #1 dispatch SKIPPED (${formatSignedMs(tap1DriftMs)} from target) ipc=${tap1IpcMs}ms"
                )
            }

            var claimed = false
            var permissionAborted = false
            var exitReason = "CANCELLED"
            var lastTapElapsed: Long? = if (tap1Dispatched) tap1DispatchElapsed else null
            var lastTapDispatchedThisIter = tap1Dispatched
            var lastTapDispatchElapsedThisIter = tap1DispatchElapsed
            var lastLoggedBoxSig: String? = null
            var lastSnapshot: T1WindowSnapshot? = null
            var sawKlaimBeforeTap = false
            var isHolding = false
            var holdStartElapsed = 0L
            var initialBoxTexts: List<String> = emptyList()
            var initialAnchors: List<String> = emptyList()
            var initialClassName: String? = null
            var hasInitialSnapshot = false

            val preSnap = preRunSnapshotRef.getAndSet(null)?.takeIf { it.runToken == runToken }
            if (preSnap != null) {
                initialBoxTexts = preSnap.initialBoxTexts
                initialAnchors = preSnap.initialAnchors
                initialClassName = preSnap.initialClassName
                sawKlaimBeforeTap = preSnap.hasEnabledKlaimInBox
                hasInitialSnapshot = config.t1TriggerOnPageChange
                if (preSnap.boxNodes.isNotEmpty()) {
                    t1Logger.recordBoxLabels(preSnap.boxNodes)
                }
                if (config.t1TriggerOnPageChange) {
                    t1Logger.setInitialPageSnapshot(
                        anchorCount = initialAnchors.size,
                        className = initialClassName,
                        sampleAnchors = initialAnchors,
                        preSnapshotBeforeTarget = true,
                        boxTextCount = initialBoxTexts.size,
                        snapshotRelMs = preSnap.capturedAtElapsedMs - targetElapsed
                    )
                }
                t1Logger.logBox(
                    relMs = preSnap.capturedAtElapsedMs - targetElapsed,
                    tag = "pre",
                    nodes = preSnap.boxNodes
                )
                lastLoggedBoxSig = boxSignature(preSnap.boxNodes)
            } else if (config.t1TriggerOnPageChange) {
                // Armed with <= 300ms remaining: capture baseline right after TAP #1 dispatch
                // (while the gesture stroke is already in flight) so TAP #1 is never delayed.
                val afterTapSnapElapsed = SystemClock.elapsedRealtime()
                val afterTapSnap = scanT1(
                    centerX = t1CenterX,
                    centerY = t1CenterY,
                    buttonKeywords = emptyList(),
                    popupKeywords = emptyList(),
                    collectVisibleTexts = true
                )
                lastSnapshot = afterTapSnap
                initialBoxTexts = afterTapSnap.boxTexts
                initialAnchors = afterTapSnap.allVisibleTexts
                initialClassName = latestShopeeNonDialogClassName
                sawKlaimBeforeTap = afterTapSnap.hasEnabledKlaimInBox
                hasInitialSnapshot = true
                t1Logger.recordBoxLabels(afterTapSnap.boxNodes)
                t1Logger.setInitialPageSnapshot(
                    anchorCount = initialAnchors.size,
                    className = initialClassName,
                    sampleAnchors = initialAnchors,
                    preSnapshotBeforeTarget = false,
                    boxTextCount = initialBoxTexts.size,
                    snapshotRelMs = afterTapSnapElapsed - targetElapsed
                )
                t1Logger.logBox(
                    relMs = afterTapSnapElapsed - targetElapsed,
                    tag = "post#1",
                    nodes = afterTapSnap.boxNodes
                )
                lastLoggedBoxSig = boxSignature(afterTapSnap.boxNodes)
            }

            drainT1Wakeups()
            t1InitialClassName = initialClassName
            pageClassChangeRef.set(null)
            isT1PageChangeEnabled = config.t1TriggerOnPageChange && hasInitialSnapshot
            isT1PollingActive = true
            try {
                host.awaitGestureIdle(t1StrokeMs + 120L)
                if (!currentCoroutineContext().isActive) {
                    exitReason = "CANCELLED"
                    return null
                }
                if (tap1Dispatched) {
                    val strokeDoneRel = SystemClock.elapsedRealtime() - targetElapsed
                    t1Logger.log(
                        relMs = strokeDoneRel,
                        message = "TAP #1 stroke complete (${formatSignedMs(strokeDoneRel)} from target)"
                    )
                }

                var skipTapDispatch = true
                while (currentCoroutineContext().isActive) {
                    if (!skipTapDispatch) {
                        host.awaitGestureIdle(t1StrokeMs + 120L)
                        if (!currentCoroutineContext().isActive) {
                            exitReason = "CANCELLED"
                            return null
                        }

                        val preDispatchElapsed = SystemClock.elapsedRealtime()
                        val pageChangeActive = config.t1TriggerOnPageChange && hasInitialSnapshot
                        if (config.t1PauseWhileClaiming) {
                            // Fresh pre-tap Accessibility scan ONLY when pauseWhileClaiming is enabled.
                            val activePopupKeywords = if (t1Taps >= 1) popupKeywords else emptyList()
                            val beforeTapSnap = scanT1(
                                centerX = t1CenterX,
                                centerY = t1CenterY,
                                buttonKeywords = buttonKeywords,
                                popupKeywords = activePopupKeywords,
                                collectVisibleTexts = config.t1TriggerOnPageChange
                            )
                            lastSnapshot = beforeTapSnap
                            t1Logger.recordBoxLabels(beforeTapSnap.boxNodes)

                            if (isPermissionDialogActive(beforeTapSnap, tap1DispatchElapsed)) {
                                permissionAborted = true
                                exitReason = formatExitWithAnchors(
                                    trigger = "T1:PERM",
                                    detail = "permission dialog",
                                    snapshot = beforeTapSnap,
                                    initialAnchors = initialAnchors,
                                    includeAnchors = pageChangeActive
                                )
                                break
                            }
                            if (t1Taps >= 1) {
                                val claimHit = findClaimedHit(
                                    snapshot = beforeTapSnap,
                                    popupKeywords = popupKeywords,
                                    t1StartElapsed = tap1DispatchElapsed,
                                    triggerOnPageChange = pageChangeActive,
                                    initialBoxTexts = initialBoxTexts,
                                    initialAnchors = initialAnchors
                                )
                                if (claimHit != null) {
                                    claimed = true
                                    exitReason = "${claimHit.trigger} (${claimHit.detail})"
                                    break
                                }
                            }
                            sawKlaimBeforeTap = beforeTapSnap.hasEnabledKlaimInBox
                            val beforeSig = boxSignature(beforeTapSnap.boxNodes)
                            if (beforeSig != lastLoggedBoxSig) {
                                t1Logger.logBox(
                                    relMs = preDispatchElapsed - targetElapsed,
                                    tag = "pre#${t1Taps + 1}",
                                    nodes = beforeTapSnap.boxNodes
                                )
                                lastLoggedBoxSig = beforeSig
                            }
                        } else {
                            // pauseWhileClaiming == false: skip pre-tap Accessibility IPC scan completely.
                            if (lastPermissionEventElapsedMs.get() >= tap1DispatchElapsed) {
                                permissionAborted = true
                                exitReason = formatExitWithAnchors(
                                    trigger = "T1:PERM",
                                    detail = "permission event",
                                    snapshot = lastSnapshot,
                                    initialAnchors = initialAnchors,
                                    includeAnchors = pageChangeActive
                                )
                                break
                            }
                            if (t1Taps >= 1) {
                                val memHit = findInMemoryClaimedHit(
                                    popupKeywords = popupKeywords,
                                    t1StartElapsed = tap1DispatchElapsed,
                                    triggerOnPageChange = pageChangeActive,
                                    snapshot = lastSnapshot,
                                    initialAnchors = initialAnchors
                                )
                                if (memHit != null) {
                                    claimed = true
                                    exitReason = "${memHit.trigger} (${memHit.detail})"
                                    break
                                }
                            }
                        }

                        if (SystemClock.elapsedRealtime() >= t1DeadlineElapsed) {
                            exitReason = formatExitWithAnchors(
                                trigger = "T1:FAIL",
                                detail = "TIMEOUT ${config.t1MaxMs}ms, taps=$t1Taps",
                                snapshot = lastSnapshot,
                                initialAnchors = initialAnchors,
                                includeAnchors = pageChangeActive
                            )
                            break
                        }

                        val dispatchElapsed = SystemClock.elapsedRealtime()
                        val gapMs = lastTapElapsed?.let { dispatchElapsed - it }
                        val dispatched = host.dispatchTap(run.t1X, run.t1Y, t1StrokeMs)
                        val callReturnElapsed = SystemClock.elapsedRealtime()
                        val dispatchRel = dispatchElapsed - targetElapsed
                        val ipcMs = (callReturnElapsed - dispatchElapsed).coerceAtLeast(0L)
                        lastTapDispatchedThisIter = dispatched
                        lastTapDispatchElapsedThisIter = dispatchElapsed
                        if (dispatched) {
                            t1Taps++
                            currentT1TapsDispatched = t1Taps
                            lastTapElapsed = dispatchElapsed
                            tapsDispatched.incrementAndGet()
                            postSplitStage(runToken, SplitStage.T1, t1Taps)
                            val gapLabel = gapMs?.let { "gap=${it}ms" } ?: "gap=first"
                            val sawPart = if (config.t1PauseWhileClaiming) " sawKlaim=$sawKlaimBeforeTap" else ""
                            t1Logger.log(
                                relMs = dispatchRel,
                                message = "TAP #$t1Taps dispatch (${formatSignedMs(dispatchRel)} from target) $gapLabel ipc=${ipcMs}ms$sawPart"
                            )
                        } else {
                            t1Logger.log(
                                relMs = dispatchRel,
                                message = "TAP_SKIPPED (${formatSignedMs(dispatchRel)} from target) ipc=${ipcMs}ms"
                            )
                        }

                        host.awaitGestureIdle(t1StrokeMs + 120L)
                        if (!currentCoroutineContext().isActive) {
                            exitReason = "CANCELLED"
                            return null
                        }
                        if (dispatched) {
                            val strokeDoneRel = SystemClock.elapsedRealtime() - targetElapsed
                            t1Logger.log(
                                relMs = strokeDoneRel,
                                message = "TAP #$t1Taps stroke complete (${formatSignedMs(strokeDoneRel)} from target)"
                            )
                        }
                    } else {
                        skipTapDispatch = false
                    }

                    // Immediately AFTER each tap finishes, poll every ~25ms (+ onAccessibilityEvent wakeup):
                    // 1) OR claim check (TOAST | BUTTON | PAGE_CLASS | BOX_SWAP | PAGE_SWAP)
                    // 2) Optional "Pause while claiming" hold guard when Klaim disappeared or became disabled
                    val nextTapElapsed = if (lastTapDispatchedThisIter) {
                        lastTapDispatchElapsedThisIter + config.t1IntervalMs
                    } else {
                        SystemClock.elapsedRealtime() + SPLIT_WAIT_POLL_MS
                    }
                    val pageChangeActive = config.t1TriggerOnPageChange && hasInitialSnapshot
                    while (currentCoroutineContext().isActive) {
                        drainT1Wakeups()
                        val pollElapsed = SystemClock.elapsedRealtime()
                        val pollPopupKeywords = if (t1Taps >= 1) popupKeywords else emptyList()
                        val snap = scanT1(
                            centerX = t1CenterX,
                            centerY = t1CenterY,
                            buttonKeywords = buttonKeywords,
                            popupKeywords = pollPopupKeywords,
                            collectVisibleTexts = config.t1TriggerOnPageChange
                        )
                        lastSnapshot = snap
                        t1Logger.recordBoxLabels(snap.boxNodes)

                        val sig = boxSignature(snap.boxNodes)
                        if (sig != lastLoggedBoxSig) {
                            t1Logger.logBox(
                                relMs = pollElapsed - targetElapsed,
                                tag = if (isHolding) "hold" else "poll",
                                nodes = snap.boxNodes
                            )
                            lastLoggedBoxSig = sig
                        }

                        if (isPermissionDialogActive(snap, tap1DispatchElapsed)) {
                            permissionAborted = true
                            exitReason = formatExitWithAnchors(
                                trigger = "T1:PERM",
                                detail = "permission dialog",
                                snapshot = snap,
                                initialAnchors = initialAnchors,
                                includeAnchors = pageChangeActive
                            )
                            break
                        }

                        if (t1Taps >= 1) {
                            val claimHit = findClaimedHit(
                                snapshot = snap,
                                popupKeywords = popupKeywords,
                                t1StartElapsed = tap1DispatchElapsed,
                                triggerOnPageChange = pageChangeActive,
                                initialBoxTexts = initialBoxTexts,
                                initialAnchors = initialAnchors
                            )
                            if (claimHit != null) {
                                claimed = true
                                exitReason = "${claimHit.trigger} (${claimHit.detail})"
                                break
                            }
                        }

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (nowElapsed >= t1DeadlineElapsed) {
                            val baseDetail = if (isHolding) {
                                "TIMEOUT_HOLD ${config.t1MaxMs}ms, taps=$t1Taps, held=${nowElapsed - holdStartElapsed}ms"
                            } else {
                                "TIMEOUT ${config.t1MaxMs}ms, taps=$t1Taps"
                            }
                            exitReason = formatExitWithAnchors(
                                trigger = "T1:FAIL",
                                detail = baseDetail,
                                snapshot = snap,
                                initialAnchors = initialAnchors,
                                includeAnchors = pageChangeActive
                            )
                            break
                        }

                        if (config.t1PauseWhileClaiming && sawKlaimBeforeTap) {
                            if (!snap.hasEnabledKlaimInBox) {
                                if (!isHolding) {
                                    isHolding = true
                                    holdStartElapsed = nowElapsed
                                    val state = if (snap.hasAnyKlaimInBox) "disabled" else "gone"
                                    t1Logger.log(
                                        relMs = nowElapsed - targetElapsed,
                                        message = "HOLD start (Klaim $state after tap #$t1Taps)"
                                    )
                                }
                                val remainingToDeadline = (t1DeadlineElapsed - nowElapsed).coerceAtLeast(1L)
                                withTimeoutOrNull(minOf(SPLIT_WAIT_POLL_MS, remainingToDeadline)) {
                                    t1WakeupChannel.receive()
                                }
                                continue
                            } else if (isHolding) {
                                val heldMs = nowElapsed - holdStartElapsed
                                isHolding = false
                                t1Logger.log(
                                    relMs = nowElapsed - targetElapsed,
                                    message = "HOLD end (Klaim re-enabled after ${heldMs}ms)"
                                )
                            }
                        }

                        val waitUntilTapMs = nextTapElapsed - nowElapsed
                        if (waitUntilTapMs <= 0L) {
                            break
                        }
                        val remainingToDeadline = (t1DeadlineElapsed - nowElapsed).coerceAtLeast(1L)
                        val sleepMs = minOf(waitUntilTapMs, SPLIT_WAIT_POLL_MS, remainingToDeadline)
                        withTimeoutOrNull(sleepMs) {
                            t1WakeupChannel.receive()
                        }
                    }
                    if (permissionAborted || claimed || SystemClock.elapsedRealtime() >= t1DeadlineElapsed) {
                        break
                    }
                }
            } finally {
                isT1PollingActive = false
                isT1PageChangeEnabled = false
                currentT1TapsDispatched = 0
                t1InitialClassName = null
                pageClassChangeRef.set(null)
                preRunSnapshotRef.set(null)
                val endElapsed = SystemClock.elapsedRealtime()
                val relEnd = endElapsed - targetElapsed
                lastSnapshot?.let { snap ->
                    t1Logger.logBox(relEnd, "final", snap.boxNodes)
                }
                val finalReason = if (!claimed && !permissionAborted && config.t1T2OnTimeout &&
                    exitReason.startsWith("T1:FAIL")
                ) {
                    "$exitReason -> T2_ON_TIMEOUT"
                } else {
                    exitReason
                }
                t1Logger.finish(relEnd, finalReason)
                host.mainHandler.post { refreshToolsUi() }
            }

            if (!currentCoroutineContext().isActive) return null
            if (permissionAborted) {
                return SplitOutcome.T1PermissionAborted(t1Taps)
            }
            if (!claimed && !config.t1T2OnTimeout) {
                return SplitOutcome.T1Failed(t1Taps, t1Logger.buildFailSnippet())
            }
        } else {
            notifyRunStarted(runToken)
            postSplitStage(runToken, SplitStage.T1, t1Taps)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val eventPkg = event.packageName?.toString() ?: return
        val nowElapsed = SystemClock.elapsedRealtime()

        if (NodeInspector.isPermissionControllerPackage(eventPkg)) {
            lastPermissionEventElapsedMs.set(nowElapsed)
            if (isT1PollingActive) {
                t1WakeupChannel.trySend(Unit)
            }
            return
        }

        if (eventPkg != NodeInspector.SHOPEE_MAIN_PACKAGE) {
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val className = event.className?.toString()?.trim()
            if (!NodeInspector.isIgnoredWindowClassName(className)) {
                latestShopeeNonDialogClassName = className
                if (isT1PollingActive && isT1PageChangeEnabled && currentT1TapsDispatched >= 1) {
                    val startClass = t1InitialClassName
                    if (NodeInspector.isPageClassChange(startClass, className)) {
                        pageClassChangeRef.compareAndSet(
                            null,
                            PageClassChange(
                                initialClassName = startClass!!,
                                newClassName = className!!,
                                elapsedMs = nowElapsed
                            )
                        )
                    }
                }
            }
            if (isT1PollingActive) {
                t1WakeupChannel.trySend(Unit)
            }
        } else if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val texts = event.text
            if (!texts.isNullOrEmpty()) {
                val relMs = nowElapsed - t1RunStartElapsedMs
                for (item in texts) {
                    val raw = item?.toString() ?: continue
                    if (raw.isNotBlank()) {
                        recordToast(raw, nowElapsed)
                        if (isT1PollingActive) {
                            t1Logger.logToast(relMs, raw)
                        }
                    }
                }
            }
            if (isT1PollingActive) {
                t1WakeupChannel.trySend(Unit)
            }
        } else if (isT1PollingActive) {
            t1WakeupChannel.trySend(Unit)
        }
    }

    private fun recordToast(text: String, elapsedMs: Long) {
        synchronized(recentToastLock) {
            recentToasts.addLast(text to elapsedMs)
            val cutoff = elapsedMs - TOAST_RETENTION_MS
            while (recentToasts.isNotEmpty() && recentToasts.first().second < cutoff) {
                recentToasts.removeFirst()
            }
            while (recentToasts.size > MAX_RECENT_TOASTS) {
                recentToasts.removeFirst()
            }
        }
    }

    private fun snapshotRecentToasts(minElapsedMs: Long): List<Pair<String, Long>> {
        synchronized(recentToastLock) {
            return recentToasts.filter { it.second >= minElapsedMs }
        }
    }

    private fun drainT1Wakeups() {
        while (t1WakeupChannel.tryReceive().isSuccess) {
            // Drain stale signals before waiting for fresh events.
        }
    }

    private fun scanT1(
        centerX: Int,
        centerY: Int,
        buttonKeywords: List<String>,
        popupKeywords: List<String>,
        collectVisibleTexts: Boolean
    ): T1WindowSnapshot {
        return NodeInspector.scanT1Windows(
            windows = host.getInteractiveWindows(),
            targetPackage = NodeInspector.SHOPEE_MAIN_PACKAGE,
            ownPackageName = host.ownPackageName,
            centerX = centerX,
            centerY = centerY,
            buttonKeywords = buttonKeywords,
            popupKeywords = popupKeywords,
            collectVisibleTexts = collectVisibleTexts,
            halfWidthPx = SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX,
            halfHeightPx = SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX
        )
    }

    private fun isPermissionDialogActive(snapshot: T1WindowSnapshot, t1StartElapsed: Long): Boolean {
        return lastPermissionEventElapsedMs.get() >= t1StartElapsed || snapshot.hasPermissionWindow
    }

    private fun findInMemoryClaimedHit(
        popupKeywords: List<String>,
        t1StartElapsed: Long,
        triggerOnPageChange: Boolean,
        snapshot: T1WindowSnapshot?,
        initialAnchors: List<String>
    ): T1ClaimHit? {
        if (popupKeywords.isNotEmpty()) {
            val toasts = snapshotRecentToasts(t1StartElapsed)
            val toastHit = NodeInspector.findMatchingClaimedToastSince(toasts, t1StartElapsed, popupKeywords)
            if (toastHit != null) {
                val baseDetail = "toast:\"${toastHit.first}\" in \"${toastHit.second}\""
                val metrics = formatAnchorMetrics(snapshot, initialAnchors, triggerOnPageChange)
                return T1ClaimHit("TOAST", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
            }
        }
        if (triggerOnPageChange) {
            val classChange = pageClassChangeRef.get()
            if (classChange != null) {
                val baseDetail = "${classChange.initialClassName} -> ${classChange.newClassName}"
                val metrics = formatAnchorMetrics(snapshot, initialAnchors, includeAnchors = true)
                return T1ClaimHit("PAGE_CLASS", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
            }
        }
        return null
    }

    private fun findClaimedHit(
        snapshot: T1WindowSnapshot,
        popupKeywords: List<String>,
        t1StartElapsed: Long,
        triggerOnPageChange: Boolean,
        initialBoxTexts: List<String>,
        initialAnchors: List<String>
    ): T1ClaimHit? {
        if (popupKeywords.isNotEmpty()) {
            val toasts = snapshotRecentToasts(t1StartElapsed)
            val toastHit = NodeInspector.findMatchingClaimedToastSince(toasts, t1StartElapsed, popupKeywords)
            if (toastHit != null) {
                val baseDetail = "toast:\"${toastHit.first}\" in \"${toastHit.second}\""
                val metrics = formatAnchorMetrics(snapshot, initialAnchors, triggerOnPageChange)
                return T1ClaimHit("TOAST", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
            }
        }

        val btnKeyword = snapshot.matchedButtonKeyword
        if (btnKeyword != null) {
            val node = snapshot.matchedButtonNode
            val baseDetail = "box:\"$btnKeyword\" ${node?.formatCompact() ?: btnKeyword}"
            val metrics = formatAnchorMetrics(snapshot, initialAnchors, triggerOnPageChange)
            return T1ClaimHit("BUTTON", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
        }

        val popupKeyword = snapshot.matchedPopupKeyword
        if (popupKeyword != null) {
            val label = snapshot.matchedPopupLabel ?: popupKeyword
            val baseDetail = "popup:\"$popupKeyword\" in \"$label\""
            val metrics = formatAnchorMetrics(snapshot, initialAnchors, triggerOnPageChange)
            return T1ClaimHit("TOAST", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
        }

        if (triggerOnPageChange) {
            val classChange = pageClassChangeRef.get()
            if (classChange != null) {
                val baseDetail = "${classChange.initialClassName} -> ${classChange.newClassName}"
                val metrics = formatAnchorMetrics(snapshot, initialAnchors, includeAnchors = true)
                return T1ClaimHit("PAGE_CLASS", if (metrics != null) "$baseDetail, $metrics" else baseDetail)
            }

            // Primary page-change trigger: BOX_SWAP (works inside same ReactActivity).
            val boxEval = NodeInspector.evaluateBoxSwap(initialBoxTexts, snapshot.boxTexts)
            if (boxEval.isSwap) {
                val boxSample = formatTextSample(boxEval.newTexts)
                val boxDetail = "boxRem=${boxEval.remainingCount}/${boxEval.initialBoxCount} boxNew=${boxEval.newTexts.size}: $boxSample"
                val metrics = formatAnchorMetrics(snapshot, initialAnchors, includeAnchors = true)
                return T1ClaimHit("BOX_SWAP", if (metrics != null) "$boxDetail, $metrics" else boxDetail)
            }

            // Full-screen fallback for stacked RN screens or empty initial box (e.g. image banners).
            val swapEval = NodeInspector.evaluatePageSwap(initialAnchors, snapshot.allVisibleTexts)
            if (swapEval.isSwap) {
                val rule = if (swapEval.triggeredByAbsoluteNew) "new>=4" else "rem<40%"
                val sample = formatTextSample(swapEval.newTexts)
                return T1ClaimHit(
                    "PAGE_SWAP",
                    "rule=$rule anchors=${swapEval.remainingCount}/${swapEval.initialAnchorCount} new=${swapEval.newTexts.size}: $sample"
                )
            }
        }
        return null
    }

    private fun formatAnchorMetrics(
        snapshot: T1WindowSnapshot?,
        initialAnchors: List<String>,
        includeAnchors: Boolean
    ): String? {
        if (!includeAnchors) return null
        val eval = NodeInspector.evaluatePageSwap(
            initialAnchors = initialAnchors,
            currentVisibleTexts = snapshot?.allVisibleTexts.orEmpty()
        )
        val sample = formatTextSample(eval.newTexts)
        return if (sample.isNotEmpty()) {
            "anchors=${eval.remainingCount}/${eval.initialAnchorCount} new=${eval.newTexts.size}: $sample"
        } else {
            "anchors=${eval.remainingCount}/${eval.initialAnchorCount} new=${eval.newTexts.size}"
        }
    }

    private fun formatExitWithAnchors(
        trigger: String,
        detail: String,
        snapshot: T1WindowSnapshot?,
        initialAnchors: List<String>,
        includeAnchors: Boolean
    ): String {
        val metrics = formatAnchorMetrics(snapshot, initialAnchors, includeAnchors)
        return if (metrics != null) "$trigger ($detail, $metrics)" else "$trigger ($detail)"
    }

    private fun formatTextSample(texts: List<String>): String {
        if (texts.isEmpty()) return ""
        return texts
            .take(PAGE_SWAP_SAMPLE_COUNT)
            .joinToString(", ") { text ->
                val clipped = if (text.length > PAGE_SWAP_SAMPLE_MAX_CHARS) {
                    text.take(PAGE_SWAP_SAMPLE_MAX_CHARS - 1).trimEnd() + "…"
                } else {
                    text
                }
                "\"$clipped\""
            }
    }

    private fun formatSignedMs(ms: Long): String {
        return if (ms >= 0L) "+${ms}ms" else "${ms}ms"
    }

    private fun boxSignature(nodes: List<T1BoxNode>): String {
        if (nodes.isEmpty()) return "(empty)"
        return nodes.joinToString("|") { node ->
            "${node.text.orEmpty()}~${node.contentDescription.orEmpty()}~${node.isEnabled}~${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"
        }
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
                lastStatusMessage = getString(
                    R.string.overlay_status_split_t1_fail_detail,
                    splitOutcome.failSnippet
                )
                lastStatusIsError = true
            }

            is SplitOutcome.T1PermissionAborted -> {
                splitStage = SplitStage.T1_PERM
                splitT1TapCount = splitOutcome.t1Taps
                lastStatusMessage = getString(R.string.overlay_status_split_t1_perm, splitOutcome.t1Taps)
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
        isT1PollingActive = false
        isT1PageChangeEnabled = false
        currentT1TapsDispatched = 0
        t1InitialClassName = null
        pageClassChangeRef.set(null)
        preRunSnapshotRef.set(null)
        activeSplitConfig = null
        splitStage = SplitStage.NONE
        splitT1TapCount = 0
    }

    override fun updateModeUi(isIdle: Boolean) {
        splitT1UntilClaimedButton?.isEnabled = isIdle
        splitT1FixedCountButton?.isEnabled = isIdle
        splitT1T2OnTimeoutCheckbox?.isEnabled = isIdle
        splitT1TriggerOnPageChangeCheckbox?.isEnabled = isIdle
        splitT1PauseWhileClaimingCheckbox?.isEnabled = isIdle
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

            SplitStage.T1_PERM -> {
                val err = errorColor()
                PillState(
                    dotColor = err,
                    labelText = getString(R.string.overlay_pill_split_t1_perm),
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
        val t1PopupKeywordsRaw = splitT1PopupKeywordsInput?.text?.toString().orEmpty().trim()
        val t1T2OnTimeout = splitT1T2OnTimeoutCheckbox?.isChecked ?: SplitConfig.DEFAULT_T1_T2_ON_TIMEOUT
        val t1TriggerOnPageChange = splitT1TriggerOnPageChangeCheckbox?.isChecked
            ?: SplitConfig.DEFAULT_T1_TRIGGER_ON_PAGE_CHANGE
        val t1PauseWhileClaiming = splitT1PauseWhileClaimingCheckbox?.isChecked
            ?: SplitConfig.DEFAULT_T1_PAUSE_WHILE_CLAIMING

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
            t1PopupKeywords = t1PopupKeywordsRaw,
            t1T2OnTimeout = t1T2OnTimeout,
            t1TriggerOnPageChange = t1TriggerOnPageChange,
            t1PauseWhileClaiming = t1PauseWhileClaiming,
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
            .putString(KEY_SPLIT_T1_POPUP_KEYWORDS, config.t1PopupKeywords)
            .putBoolean(KEY_SPLIT_T1_T2_ON_TIMEOUT, config.t1T2OnTimeout)
            .putBoolean(KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE, config.t1TriggerOnPageChange)
            .putBoolean(KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING, config.t1PauseWhileClaiming)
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
        private const val KEY_SPLIT_T1_POPUP_KEYWORDS = "split_t1_popup_keywords"
        private const val KEY_SPLIT_T1_T2_ON_TIMEOUT = "split_t1_t2_on_timeout"
        private const val KEY_SPLIT_T1_TRIGGER_ON_PAGE_CHANGE = "split_t1_trigger_on_page_change"
        private const val KEY_SPLIT_T1_PAUSE_WHILE_CLAIMING = "split_t1_pause_while_claiming"
        private const val KEY_SPLIT_HANDOFF_MS = "split_handoff_ms"
        private const val KEY_SPLIT_T2_T3_MODE = "split_t2_t3_mode"
        private const val KEY_SPLIT_WAIT_TEXT = "split_wait_text"
        private const val KEY_SPLIT_WAIT_PRICE = "split_wait_price"
        private const val KEY_SPLIT_MAX_PRICE_RP = "split_max_price_rp"
        private const val KEY_SPLIT_POST_DETECT_MS = "split_post_detect_ms"
        private const val KEY_SPLIT_TIMEOUT_MS = "split_timeout_ms"
        private const val KEY_SPLIT_FIXED_DELAY_MS = "split_fixed_delay_ms"

        private const val SPLIT_WAIT_POLL_MS = 25L
        private const val TOAST_RETENTION_MS = 15_000L
        private const val MAX_RECENT_TOASTS = 20
        private const val PAGE_SWAP_SAMPLE_COUNT = 5
        private const val PAGE_SWAP_SAMPLE_MAX_CHARS = 32
    }
}
