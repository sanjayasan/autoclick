package com.auto.autoclick

import java.time.ZoneId

/**
 * Execution mode for the empirical UI Checkout Probe.
 */
enum class ProbeMode(val prefValue: String) {
    LOOP("LOOP"),
    DROP("DROP");

    companion object {
        fun fromPref(raw: String?): ProbeMode {
            return entries.firstOrNull { it.prefValue == raw } ?: LOOP
        }
    }
}

/**
 * Verdict for 1-shot Drop mode when optional `Normal Rp` reference price is configured.
 */
enum class DropVerdict(val label: String) {
    HIT("HIT"),
    EARLY("EARLY")
}

/**
 * Initial price state observed on the exact scan where `"Buat Pesanan"` (`tShell`) first appeared.
 */
enum class InitialPriceState(val label: String) {
    RP0("Rp0"),
    MEMUAT("memuat"),
    BLANK("blank"),
    ALREADY_PRICED("already_priced")
}

/**
 * Pill status progression while an empirical UI Checkout Probe run is active.
 */
enum class ProbeStage {
    IDLE,
    WAITING_SCHEDULE,
    WAIT_SHELL,
    WAIT_PRICE,
    BACK,
    DONE,
    FAIL,
    STOPPED
}

data class CheckoutProbeSample(
    val index: Int,
    val targetPackage: String,
    val scheduledSntpMs: Long,
    val tClickSntpMs: Long,
    val tClickElapsedMs: Long,
    val tShellElapsedMs: Long?,
    val initialPriceState: InitialPriceState?,
    val tPriceElapsedMs: Long?,
    val priceRp: Long?,
    val backPressed: Boolean,
    val abortReason: String? = null,
    val tUpElapsedMs: Long? = null,
    val tUpCancelled: Boolean = false,
    val tLeaveElapsedMs: Long? = null
) {
    val runOffsetMs: Int
        get() = Math.floorMod(scheduledSntpMs, 1_000L).toInt()

    val driftMs: Long
        get() = tClickSntpMs - scheduledSntpMs

    val upMs: Long?
        get() = if (tUpCancelled) null else tUpElapsedMs?.let { (it - tClickElapsedMs).coerceAtLeast(0L) }

    val leaveMs: Long?
        get() = tLeaveElapsedMs?.let { (it - tClickElapsedMs).coerceAtLeast(0L) }

    val shellMs: Long?
        get() = tShellElapsedMs?.let { (it - tClickElapsedMs).coerceAtLeast(0L) }

    val apiMs: Long?
        get() = if (tShellElapsedMs != null && tPriceElapsedMs != null) {
            (tPriceElapsedMs - tShellElapsedMs).coerceAtLeast(0L)
        } else {
            null
        }

    val totalMs: Long?
        get() = tPriceElapsedMs?.let { (it - tClickElapsedMs).coerceAtLeast(0L) }

    val tShellSntpMs: Long?
        get() = shellMs?.let { tClickSntpMs + it }

    val tPriceSntpMs: Long?
        get() = totalMs?.let { tClickSntpMs + it }

    val boundarySntpMs: Long
        get() = CheckoutProbe.computeBoundarySntpMs(scheduledSntpMs)

    val boundaryDeltaMs: Long?
        get() = tPriceSntpMs?.let { it - boundarySntpMs }

    val isSuccess: Boolean
        get() = tShellElapsedMs != null &&
            tPriceElapsedMs != null &&
            priceRp != null &&
            priceRp > 0L
}

enum class ProbeCellTone {
    DEFAULT,
    MUTED,
    SUMMARY,
    OK_GREEN,
    EARLY_AMBER,
    ERROR_RED
}

data class ProbeTableSpan(
    val start: Int,
    val end: Int,
    val tone: ProbeCellTone
)

data class ProbeTableContent(
    val text: String,
    val spans: List<ProbeTableSpan>
)

data class CheckoutProbeResult(
    val samples: List<CheckoutProbeSample>,
    val targetPackage: String,
    val pinX: Int,
    val pinY: Int,
    val offsetMs: Int,
    val requestedCount: Int,
    val successfulCount: Int,
    val medianShellMs: Long,
    val medianApiMs: Long,
    val medianTotalMs: Long,
    val minTotalMs: Long,
    val maxTotalMs: Long,
    val jitterMs: Long,
    val recommendedFixedDelayMs: Long,
    val priceRp: Long,
    val firstSampleTotalMs: Long?,
    val warmMedianTotalMs: Long?,
    val firstSampleSlow: Boolean,
    val mode: ProbeMode = ProbeMode.LOOP,
    val stepMs: Int = 0,
    val gapSeconds: Int = 0,
    val normalPriceRp: Long? = null,
    val dropVerdict: DropVerdict? = null,
    val coldShellMs: Long? = null,
    val coldApiMs: Long? = null,
    val coldTotalMs: Long? = null,
    val warmRangeLabel: String? = null,
    val warmCount: Int = 0,
    val warmMedianShellMs: Long? = null,
    val warmMedianApiMs: Long? = null,
    val warmJitterMs: Long? = null,
    val medianUpMs: Long? = null,
    val medianLeaveMs: Long? = null
) {
    fun formatSummary(): String {
        val jitterPart = if (successfulCount >= 2) " (±${jitterMs}ms)" else ""
        val line1 = "Shell: ${medianShellMs}ms | API: ${medianApiMs}ms | Total: ${medianTotalMs}ms$jitterPart"
        val verdictSuffix = dropVerdict?.let { " ${it.label}" }.orEmpty()
        val line2 = "Price: ${NodeInspector.formatRupiah(priceRp)}$verdictSuffix"
        return if (firstSampleSlow && firstSampleTotalMs != null && warmMedianTotalMs != null) {
            "$line1\n$line2\nNote: #1 slower (${firstSampleTotalMs}ms vs ${warmMedianTotalMs}ms warm)"
        } else {
            "$line1\n$line2"
        }
    }
}

/**
 * Pure math, scheduling, classification, and formatting helpers for the empirical UI Checkout Probe.
 *
 * Supports:
 * - Clock-aligned `Loop` mode (`wholeSecond + runOffsetMs`) with optional offset sweep (`Step ms`)
 *   and optional idle gap (`Gap s`) separating Cold (#1) from Warm (#2..N) stats.
 * - 1-shot scheduled `Drop` mode (`At HH:mm:ss.SSS`) with optional `Normal Rp` reference price
 *   flagging `HIT` (`price < normalRp`) vs `EARLY` (`price >= normalRp`).
 * - Gesture-up (`tUp`) and starting-screen exit (`tLeave`) micro-timestamps in verbose logs.
 */
object CheckoutProbe {
    const val MIN_OFFSET_MS = 0
    const val MAX_OFFSET_MS = 999
    const val DEFAULT_OFFSET_MS = 500
    const val MIN_RUNS = 1
    const val MAX_RUNS = 20
    const val DEFAULT_RUNS = 3
    const val MIN_STEP_MS = -500
    const val MAX_STEP_MS = 500
    const val DEFAULT_STEP_MS = 0
    const val MIN_GAP_SECONDS = 0
    const val MAX_GAP_SECONDS = 60
    const val DEFAULT_GAP_SECONDS = 0
    const val MIN_NORMAL_PRICE_RP = 1L
    const val MAX_NORMAL_PRICE_RP = 999_999_999_999L
    const val MIN_SCHEDULE_LEAD_MS = 1_200L
    const val PRE_CHECK_LEAD_MS = 150L
    const val SAMPLE_TIMEOUT_MS = 5_000L
    const val POLL_INTERVAL_MS = 20L
    const val BACK_PRE_DELAY_MS = 250L
    const val BACK_DISAPPEAR_TIMEOUT_MS = 3_000L
    const val SETTLE_AFTER_BACK_MS = 900L
    const val FIXED_DELAY_BUFFER_MS = 100L
    const val TABLE_HEADER = "#  Clk     Rp0     Price   ΔRp0"

    private const val COLD_SAMPLE_MIN_DELTA_MS = 100L
    private const val COLD_SAMPLE_ABS_DELTA_MS = 200L
    private const val COLD_SAMPLE_RATIO_THRESHOLD = 1.25

    fun clampOffsetMs(offsetMs: Int): Int = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)

    fun clampRuns(runs: Int): Int = runs.coerceIn(MIN_RUNS, MAX_RUNS)

    fun clampStepMs(stepMs: Int): Int = stepMs.coerceIn(MIN_STEP_MS, MAX_STEP_MS)

    fun clampGapSeconds(gapSeconds: Int): Int = gapSeconds.coerceIn(MIN_GAP_SECONDS, MAX_GAP_SECONDS)

    fun parseOffsetMs(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_OFFSET_MS..MAX_OFFSET_MS }
    }

    fun parseRuns(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_RUNS..MAX_RUNS }
    }

    fun parseStepMs(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_STEP_MS..MAX_STEP_MS }
    }

    fun parseGapSeconds(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_GAP_SECONDS..MAX_GAP_SECONDS }
    }

    fun parseNormalPriceRp(raw: String): Long? {
        val value = raw.trim().toLongOrNull() ?: return null
        return value.takeIf { it in MIN_NORMAL_PRICE_RP..MAX_NORMAL_PRICE_RP }
    }

    /**
     * Computes the clamped clock-aligned offset for a 0-indexed run in Offset Sweep mode.
     */
    fun computeRunOffsetMs(baseOffsetMs: Int, stepMs: Int, runIndexZeroBased: Int): Int {
        val raw = clampOffsetMs(baseOffsetMs) + runIndexZeroBased * clampStepMs(stepMs)
        return raw.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
    }

    /**
     * Returns the inter-run wait duration after `"Buat Pesanan"` disappears on Safety Back.
     * Uses ~900ms fast warm settle when `gapSeconds == 0`, or `gapSeconds * 1000ms` otherwise.
     */
    fun computePostBackDelayMs(gapSeconds: Int): Long {
        val clamped = clampGapSeconds(gapSeconds)
        return if (clamped > 0) clamped * 1_000L else SETTLE_AFTER_BACK_MS
    }

    /**
     * Evaluates a Drop probe price reading against the optional `Normal Rp` reference price.
     */
    fun evaluateDropVerdict(priceRp: Long?, normalPriceRp: Long?): DropVerdict? {
        if (normalPriceRp == null || normalPriceRp <= 0L) return null
        if (priceRp == null || priceRp <= 0L) return null
        return if (priceRp < normalPriceRp) DropVerdict.HIT else DropVerdict.EARLY
    }

    /**
     * Returns the earliest upcoming `wholeSecond + offsetMs` SNTP epoch timestamp that is at
     * least [minLeadMs] in the future relative to [nowSntpMs].
     */
    fun computeNextScheduledSntpMs(
        nowSntpMs: Long,
        offsetMs: Int,
        minLeadMs: Long = MIN_SCHEDULE_LEAD_MS
    ): Long {
        val clampedOffset = clampOffsetMs(offsetMs).toLong()
        val earliestTargetMs = nowSntpMs + minLeadMs.coerceAtLeast(0L)
        val wholeSecondMs = Math.floorDiv(earliestTargetMs, 1_000L) * 1_000L
        val candidateMs = wholeSecondMs + clampedOffset
        return if (candidateMs >= earliestTargetMs) candidateMs else candidateMs + 1_000L
    }

    /**
     * Returns the whole-second boundary used for reporting price render delta:
     * `ceil(sched / 1000) * 1000` when `offsetMs > 0`, or `sched` itself when `offsetMs == 0`.
     */
    fun computeBoundarySntpMs(scheduledSntpMs: Long): Long {
        val baseSecondMs = Math.floorDiv(scheduledSntpMs, 1_000L) * 1_000L
        return if (Math.floorMod(scheduledSntpMs, 1_000L) > 0L) {
            baseSecondMs + 1_000L
        } else {
            baseSecondMs
        }
    }

    fun formatShortSecond(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val full = ClickSchedule.formatClockTime(epochMs, zoneId)
        return ":${full.substring(6)}"
    }

    fun formatSecondMillis(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val full = ClickSchedule.formatClockTime(epochMs, zoneId)
        return full.substring(6)
    }

    fun isShellEarly(sample: CheckoutProbeSample, offsetMs: Int): Boolean {
        if (clampOffsetMs(offsetMs) <= 0) return false
        val shellSntp = sample.tShellSntpMs ?: return false
        return shellSntp < sample.boundarySntpMs
    }

    fun formatCompactSummaryLine(result: CheckoutProbeResult): String {
        val jitterPart = if (result.successfulCount >= 2) " ±${result.jitterMs}ms" else ""
        return "Med Rp0:${result.medianShellMs} API:${result.medianApiMs}$jitterPart ${NodeInspector.formatRupiah(result.priceRp)}"
    }

    fun formatSignedMs(deltaMs: Long): String {
        return if (deltaMs >= 0L) "+${deltaMs}ms" else "${deltaMs}ms"
    }

    /**
     * Classifies the checkout bottom-bar price state at the exact scan when `tShell` appears.
     */
    fun classifyInitialPriceState(snapshot: CheckoutSnapshot): InitialPriceState {
        if (snapshot.isLoading) return InitialPriceState.MEMUAT
        val amount = snapshot.selectedPrice?.amount
        return when {
            amount == null -> InitialPriceState.BLANK
            amount <= 0L -> InitialPriceState.RP0
            else -> InitialPriceState.ALREADY_PRICED
        }
    }

    /**
     * Returns true when checkout shell is visible, `"memuat"` is absent, and the bottom-bar
     * price anchored left of `"Buat Pesanan"` parses to a numeric value > 0.
     */
    fun isPriceReady(snapshot: CheckoutSnapshot): Boolean {
        return snapshot.hasWatchButton &&
            !snapshot.isLoading &&
            (snapshot.selectedPrice?.amount ?: 0L) > 0L
    }

    fun computeMedian(values: List<Long>): Long {
        require(values.isNotEmpty()) { "values must not be empty" }
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2L
        }
    }

    fun computeRecommendedFixedDelayMs(medianTotalMs: Long, jitterMs: Long): Long {
        return medianTotalMs.coerceAtLeast(0L) + jitterMs.coerceAtLeast(0L) + FIXED_DELAY_BUFFER_MS
    }

    fun buildInlineTable(
        samples: List<CheckoutProbeSample>,
        result: CheckoutProbeResult?,
        offsetMs: Int,
        requestedCount: Int? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        footerMessage: String? = null,
        footerIsError: Boolean = false,
        mode: ProbeMode = ProbeMode.LOOP,
        stepMs: Int = 0
    ): ProbeTableContent {
        val clampedOffset = clampOffsetMs(offsetMs)
        val clampedStep = clampStepMs(stepMs)
        val sb = StringBuilder()
        val spans = mutableListOf<ProbeTableSpan>()

        fun appendStyled(text: String, tone: ProbeCellTone? = null) {
            val start = sb.length
            sb.append(text)
            if (tone != null) {
                spans.add(ProbeTableSpan(start, sb.length, tone))
            }
        }

        val totalCount = requestedCount ?: samples.size
        // Top summary line(s): Cold vs Warm separation for multi-run Loop, or single Cold line.
        if (result != null) {
            if (result.mode == ProbeMode.DROP || result.requestedCount <= 1) {
                val rpStr = NodeInspector.formatRupiah(result.priceRp)
                appendStyled("Cold Rp0:${result.medianShellMs} API:${result.medianApiMs} $rpStr", ProbeCellTone.SUMMARY)
                val verdict = result.dropVerdict
                if (verdict != null) {
                    sb.append(' ')
                    appendStyled(
                        verdict.label,
                        if (verdict == DropVerdict.HIT) ProbeCellTone.OK_GREEN else ProbeCellTone.EARLY_AMBER
                    )
                }
            } else {
                val hasCold = result.coldShellMs != null && result.coldApiMs != null
                val hasWarm = result.warmCount > 0 && result.warmMedianShellMs != null && result.warmMedianApiMs != null
                if (hasCold) {
                    val priceTail = if (!hasWarm) " ${NodeInspector.formatRupiah(result.priceRp)}" else ""
                    appendStyled("Cold#1 Rp0:${result.coldShellMs} API:${result.coldApiMs}$priceTail", ProbeCellTone.SUMMARY)
                } else {
                    appendStyled("Cold#1 ", ProbeCellTone.SUMMARY)
                    appendStyled("FAIL", ProbeCellTone.ERROR_RED)
                }
                if (hasWarm) {
                    sb.append('\n')
                    val range = result.warmRangeLabel ?: "#2"
                    val jitterPart = if (result.warmCount >= 2 && result.warmJitterMs != null) {
                        " ±${result.warmJitterMs}ms"
                    } else {
                        ""
                    }
                    val rpStr = NodeInspector.formatRupiah(result.priceRp)
                    appendStyled(
                        "Warm$range Rp0:${result.warmMedianShellMs} API:${result.warmMedianApiMs}$jitterPart $rpStr",
                        ProbeCellTone.SUMMARY
                    )
                }
            }
        } else {
            val okCount = samples.count { it.isSuccess }
            val placeholder = if (mode == ProbeMode.DROP || totalCount <= 1) {
                "Cold Rp0:-- API:-- ($okCount/$totalCount ok)"
            } else {
                "Cold#1 -- | Warm -- ($okCount/$totalCount ok)"
            }
            appendStyled(placeholder, ProbeCellTone.MUTED)
        }

        // Header row
        sb.append('\n')
        appendStyled(TABLE_HEADER, ProbeCellTone.MUTED)

        // One compact line per completed run
        for (sample in samples) {
            sb.append('\n')
            val idxCol = sample.index.toString().padEnd(3)
            val clkStr = formatSecondMillis(sample.tClickSntpMs, zoneId)

            val shellSntp = sample.tShellSntpMs
            if (sample.tShellElapsedMs == null || shellSntp == null) {
                val statusLabel = if (sample.abortReason?.startsWith("tShell timeout") == true) {
                    "TIMEOUT"
                } else {
                    "FAIL"
                }
                appendStyled("$idxCol$clkStr  $statusLabel", ProbeCellTone.ERROR_RED)
                continue
            }

            sb.append(idxCol)
            sb.append(clkStr)
            sb.append("  ")

            val effectiveOffsetMs = if (mode == ProbeMode.DROP || clampedStep != 0) {
                sample.runOffsetMs
            } else {
                clampedOffset
            }
            val rp0Str = formatSecondMillis(shellSntp, zoneId)
            val isEarly = isShellEarly(sample, effectiveOffsetMs)
            val rp0Tone = when {
                effectiveOffsetMs <= 0 -> null
                isEarly -> ProbeCellTone.EARLY_AMBER
                else -> ProbeCellTone.OK_GREEN
            }
            val rp0Cell = if (isEarly) "$rp0Str!" else rp0Str
            appendStyled(rp0Cell, rp0Tone)
            sb.append(if (isEarly) " " else "  ")

            val priceSntp = sample.tPriceSntpMs
            if (priceSntp != null) {
                sb.append(formatSecondMillis(priceSntp, zoneId))
                sb.append("  ")
            } else {
                appendStyled("TIMEOUT", ProbeCellTone.ERROR_RED)
                sb.append(' ')
            }

            val deltaText = sample.shellMs?.toString() ?: "-"
            sb.append(deltaText)
        }

        if (!footerMessage.isNullOrBlank()) {
            sb.append('\n')
            appendStyled(
                footerMessage,
                if (footerIsError) ProbeCellTone.ERROR_RED else ProbeCellTone.MUTED
            )
        }

        return ProbeTableContent(text = sb.toString(), spans = spans)
    }

    fun computeResult(
        samples: List<CheckoutProbeSample>,
        targetPackage: String,
        pinX: Int,
        pinY: Int,
        offsetMs: Int,
        requestedCount: Int,
        mode: ProbeMode = ProbeMode.LOOP,
        stepMs: Int = 0,
        gapSeconds: Int = 0,
        normalPriceRp: Long? = null
    ): CheckoutProbeResult? {
        val successful = samples.filter { it.isSuccess }
        if (successful.isEmpty()) return null

        val shells = successful.mapNotNull { it.shellMs }
        val apis = successful.mapNotNull { it.apiMs }
        val totals = successful.mapNotNull { it.totalMs }
        val ups = successful.mapNotNull { it.upMs }
        val leaves = successful.mapNotNull { it.leaveMs }

        val medianShellMs = computeMedian(shells)
        val medianApiMs = computeMedian(apis)
        val medianTotalMs = computeMedian(totals)
        val minTotalMs = totals.minOrNull() ?: medianTotalMs
        val maxTotalMs = totals.maxOrNull() ?: medianTotalMs
        val jitterMs = if (successful.size >= 2) {
            (maxTotalMs - minTotalMs) / 2L
        } else {
            0L
        }
        val recommendedFixedDelayMs = computeRecommendedFixedDelayMs(medianTotalMs, jitterMs)
        val priceRp = successful.last().priceRp ?: 0L
        val dropVerdict = if (mode == ProbeMode.DROP) {
            evaluateDropVerdict(priceRp, normalPriceRp)
        } else {
            null
        }

        val firstSample = samples.firstOrNull { it.index == 1 && it.isSuccess }
        val warmSamples = successful.filter { it.index != 1 }
        val warmShells = warmSamples.mapNotNull { it.shellMs }
        val warmApis = warmSamples.mapNotNull { it.apiMs }
        val warmTotals = warmSamples.mapNotNull { it.totalMs }

        val warmRangeLabel = when {
            warmSamples.isEmpty() -> null
            warmSamples.size == 1 -> "#${warmSamples[0].index}"
            else -> "#${warmSamples.first().index}-${warmSamples.last().index}"
        }
        val warmMedianShell = if (warmShells.isNotEmpty()) computeMedian(warmShells) else null
        val warmMedianApi = if (warmApis.isNotEmpty()) computeMedian(warmApis) else null
        val warmMedianTotal = if (warmTotals.isNotEmpty()) computeMedian(warmTotals) else null
        val warmJitter = if (warmTotals.size >= 2) {
            ((warmTotals.maxOrNull() ?: 0L) - (warmTotals.minOrNull() ?: 0L)) / 2L
        } else {
            null
        }

        val firstTotal = firstSample?.totalMs
        val firstSampleSlow = firstTotal != null &&
            warmMedianTotal != null &&
            (firstTotal - warmMedianTotal >= COLD_SAMPLE_MIN_DELTA_MS) &&
            (firstTotal >= (warmMedianTotal * COLD_SAMPLE_RATIO_THRESHOLD).toLong() ||
                firstTotal - warmMedianTotal >= COLD_SAMPLE_ABS_DELTA_MS)

        return CheckoutProbeResult(
            samples = samples,
            targetPackage = targetPackage,
            pinX = pinX,
            pinY = pinY,
            offsetMs = clampOffsetMs(offsetMs),
            requestedCount = requestedCount,
            successfulCount = successful.size,
            medianShellMs = medianShellMs,
            medianApiMs = medianApiMs,
            medianTotalMs = medianTotalMs,
            minTotalMs = minTotalMs,
            maxTotalMs = maxTotalMs,
            jitterMs = jitterMs,
            recommendedFixedDelayMs = recommendedFixedDelayMs,
            priceRp = priceRp,
            firstSampleTotalMs = firstTotal,
            warmMedianTotalMs = warmMedianTotal,
            firstSampleSlow = firstSampleSlow,
            mode = mode,
            stepMs = clampStepMs(stepMs),
            gapSeconds = clampGapSeconds(gapSeconds),
            normalPriceRp = normalPriceRp,
            dropVerdict = dropVerdict,
            coldShellMs = firstSample?.shellMs,
            coldApiMs = firstSample?.apiMs,
            coldTotalMs = firstSample?.totalMs,
            warmRangeLabel = warmRangeLabel,
            warmCount = warmSamples.size,
            warmMedianShellMs = warmMedianShell,
            warmMedianApiMs = warmMedianApi,
            warmJitterMs = warmJitter,
            medianUpMs = if (ups.isNotEmpty()) computeMedian(ups) else null,
            medianLeaveMs = if (leaves.isNotEmpty()) computeMedian(leaves) else null
        )
    }

    fun formatLog(
        pinX: Int,
        pinY: Int,
        targetPackage: String?,
        offsetMs: Int,
        requestedCount: Int,
        samples: List<CheckoutProbeSample>,
        result: CheckoutProbeResult?,
        zoneId: ZoneId = ZoneId.systemDefault(),
        mode: ProbeMode = ProbeMode.LOOP,
        stepMs: Int = 0,
        gapSeconds: Int = 0,
        normalPriceRp: Long? = null,
        dropTimeText: String? = null
    ): String {
        val clampedOffset = clampOffsetMs(offsetMs)
        val clampedStep = clampStepMs(stepMs)
        val clampedGap = clampGapSeconds(gapSeconds)
        val okCount = samples.count { it.isSuccess }
        val targetLabel = targetPackage ?: "none"
        return buildString {
            if (mode == ProbeMode.DROP) {
                val normalPart = normalPriceRp?.let { " · normal=${NodeInspector.formatRupiah(it)}" }.orEmpty()
                appendLine(
                    "UI Checkout Probe · mode=DROP · pin=($pinX,$pinY) · target=$targetLabel · at=${dropTimeText ?: "unset"}$normalPart · $okCount/$requestedCount ok"
                )
            } else {
                val stepPart = if (clampedStep != 0) " · step=${clampedStep}ms" else ""
                val gapPart = if (clampedGap > 0) " · gap=${clampedGap}s" else ""
                appendLine(
                    "UI Checkout Probe · mode=LOOP · pin=($pinX,$pinY) · target=$targetLabel · offset=${clampedOffset}ms$stepPart$gapPart · $okCount/$requestedCount ok"
                )
            }
            if (samples.isEmpty()) {
                append("No runs recorded.")
                return@buildString
            }
            for (sample in samples) {
                appendLine()
                val offsetTag = if (mode == ProbeMode.LOOP && clampedStep != 0) {
                    " [offset=${sample.runOffsetMs}ms]"
                } else {
                    ""
                }
                val sampleVerdict = if (mode == ProbeMode.DROP) {
                    evaluateDropVerdict(sample.priceRp, normalPriceRp)
                } else {
                    null
                }
                val verdictTag = sampleVerdict?.let { " [${it.label}]" }.orEmpty()
                appendLine("#${sample.index} (${sample.targetPackage})$offsetTag$verdictTag")
                val schedText = ClickSchedule.formatClockTime(sample.scheduledSntpMs, zoneId)
                val clickText = ClickSchedule.formatClockTime(sample.tClickSntpMs, zoneId)
                val driftText = formatSignedMs(sample.driftMs)
                appendLine("  sched: $schedText")
                val clickFailSuffix = if (sample.tShellElapsedMs == null && sample.abortReason != null && !sample.abortReason.startsWith("tShell timeout")) {
                    " [FAILED: ${sample.abortReason}]"
                } else {
                    ""
                }
                appendLine("  click: $clickText (drift $driftText)$clickFailSuffix")

                val upLabel = when {
                    sample.tUpCancelled -> "cancel"
                    sample.upMs != null -> formatSignedMs(sample.upMs!!)
                    else -> "n/a"
                }
                val leaveLabel = sample.leaveMs?.let { formatSignedMs(it) } ?: "n/a"
                val shellShort = when {
                    sample.shellMs != null -> formatSignedMs(sample.shellMs!!)
                    sample.abortReason?.startsWith("tShell timeout") == true -> "TIMEOUT"
                    else -> "-"
                }
                val apiShort = when {
                    sample.apiMs != null -> formatSignedMs(sample.apiMs!!)
                    sample.abortReason?.startsWith("tPrice timeout") == true -> "TIMEOUT"
                    else -> "-"
                }
                appendLine("  up: $upLabel | leave: $leaveLabel | shell: $shellShort | api: $apiShort")

                val shellSntp = sample.tShellSntpMs
                val shellDelta = sample.shellMs
                if (shellSntp != null && shellDelta != null) {
                    val shellText = ClickSchedule.formatClockTime(shellSntp, zoneId)
                    val stateLabel = sample.initialPriceState?.label ?: "unknown"
                    appendLine("  shell: $shellText (${formatSignedMs(shellDelta)}, $stateLabel)")
                } else if (sample.abortReason?.startsWith("tShell timeout") == true) {
                    appendLine("  shell: TIMEOUT (${SAMPLE_TIMEOUT_MS}ms)")
                } else {
                    appendLine("  shell: -")
                }

                val priceSntp = sample.tPriceSntpMs
                val apiDelta = sample.apiMs
                val totalDelta = sample.totalMs
                val boundaryDelta = sample.boundaryDeltaMs
                if (priceSntp != null && apiDelta != null && totalDelta != null && boundaryDelta != null) {
                    val priceText = ClickSchedule.formatClockTime(priceSntp, zoneId)
                    val rpLabel = sample.priceRp?.let { NodeInspector.formatRupiah(it) } ?: "null"
                    val boundaryShort = formatShortSecond(sample.boundarySntpMs, zoneId)
                    appendLine(
                        "  price: $priceText (api=${formatSignedMs(apiDelta)}, total=${formatSignedMs(totalDelta)}, $rpLabel, ${formatSignedMs(boundaryDelta)} vs $boundaryShort)"
                    )
                } else if (sample.abortReason?.startsWith("tPrice timeout") == true) {
                    appendLine("  price: TIMEOUT (${SAMPLE_TIMEOUT_MS}ms)")
                } else {
                    appendLine("  price: -")
                }
                appendLine("  back:  ${if (sample.backPressed) "yes" else "no"}")
            }

            appendLine()
            appendLine("=== Summary ===")
            appendLine("mode: ${mode.prefValue}")
            if (mode == ProbeMode.DROP) {
                appendLine("at: ${dropTimeText ?: "unset"}")
                if (normalPriceRp != null) {
                    appendLine("Normal Rp: ${NodeInspector.formatRupiah(normalPriceRp)}")
                    appendLine("Verdict: ${result?.dropVerdict?.label ?: "n/a"}")
                }
            } else {
                appendLine("offsetMs: ${clampedOffset}ms")
                appendLine("stepMs: ${clampedStep}ms")
                appendLine("gapSeconds: ${clampedGap}s")
            }
            appendLine("runs: $okCount/$requestedCount ok")
            appendLine("target: $targetLabel")
            if (result != null) {
                appendLine("Median Shell: ${result.medianShellMs}ms")
                appendLine("Median API: ${result.medianApiMs}ms")
                appendLine("Median Total: ${result.medianTotalMs}ms")
                appendLine("Median Up: ${result.medianUpMs?.let { "${it}ms" } ?: "n/a"}")
                appendLine("Median Leave: ${result.medianLeaveMs?.let { "${it}ms" } ?: "n/a"}")
                if (result.coldShellMs != null && result.coldApiMs != null && result.coldTotalMs != null) {
                    appendLine("Cold (#1): shell=${result.coldShellMs}ms, api=${result.coldApiMs}ms, total=${result.coldTotalMs}ms")
                } else {
                    appendLine("Cold (#1): failed")
                }
                if (requestedCount >= 2) {
                    if (result.warmCount > 0 && result.warmMedianShellMs != null && result.warmMedianApiMs != null && result.warmMedianTotalMs != null) {
                        val wJitter = if (result.warmCount >= 2 && result.warmJitterMs != null) {
                            ", jitter=${result.warmJitterMs}ms"
                        } else {
                            ""
                        }
                        appendLine(
                            "Warm Median (#2..N, n=${result.warmCount}): shell=${result.warmMedianShellMs}ms, api=${result.warmMedianApiMs}ms, total=${result.warmMedianTotalMs}ms$wJitter"
                        )
                    } else {
                        appendLine("Warm Median (#2..N): unavailable")
                    }
                }
                appendLine("Jitter: ${result.jitterMs}ms")
                appendLine("Fixed Delay: ${result.recommendedFixedDelayMs}ms")
                append("Price: ${NodeInspector.formatRupiah(result.priceRp)}")
                if (result.firstSampleSlow && result.firstSampleTotalMs != null && result.warmMedianTotalMs != null) {
                    appendLine()
                    append("Note: #1 slower (${result.firstSampleTotalMs}ms vs ${result.warmMedianTotalMs}ms warm)")
                }
            } else {
                append("Medians: unavailable (0 successful runs)")
            }
        }.trimEnd()
    }
}
