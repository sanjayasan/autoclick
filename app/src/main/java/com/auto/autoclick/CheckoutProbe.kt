package com.auto.autoclick

import java.time.ZoneId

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
    val abortReason: String? = null
) {
    val driftMs: Long
        get() = tClickSntpMs - scheduledSntpMs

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
    val firstSampleSlow: Boolean
) {
    fun formatSummary(): String {
        val jitterPart = if (successfulCount >= 2) " (±${jitterMs}ms)" else ""
        val line1 = "Shell: ${medianShellMs}ms | API: ${medianApiMs}ms | Total: ${medianTotalMs}ms$jitterPart"
        val line2 = "Price: ${NodeInspector.formatRupiah(priceRp)}"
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
 * Measures real Shopee checkout latency by tapping a user-chosen button ("Beli Sekarang"
 * or "Checkout") at a clock-aligned SNTP slot (`wholeSecond + offsetMs`), detecting `tShell`
 * ("Buat Pesanan") and `tPrice` (non-zero bottom-bar Rp with "memuat" absent), and safely
 * pressing Back between runs.
 */
object CheckoutProbe {
    const val MIN_OFFSET_MS = 0
    const val MAX_OFFSET_MS = 999
    const val DEFAULT_OFFSET_MS = 500
    const val MIN_RUNS = 1
    const val MAX_RUNS = 20
    const val DEFAULT_RUNS = 3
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

    fun parseOffsetMs(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_OFFSET_MS..MAX_OFFSET_MS }
    }

    fun parseRuns(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in MIN_RUNS..MAX_RUNS }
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
        footerIsError: Boolean = false
    ): ProbeTableContent {
        val clampedOffset = clampOffsetMs(offsetMs)
        val sb = StringBuilder()
        val spans = mutableListOf<ProbeTableSpan>()

        fun appendStyled(text: String, tone: ProbeCellTone? = null) {
            val start = sb.length
            sb.append(text)
            if (tone != null) {
                spans.add(ProbeTableSpan(start, sb.length, tone))
            }
        }

        // Top summary line
        if (result != null) {
            appendStyled(formatCompactSummaryLine(result), ProbeCellTone.SUMMARY)
        } else {
            val okCount = samples.count { it.isSuccess }
            val totalCount = requestedCount ?: samples.size
            appendStyled("Med Rp0:-- API:-- ($okCount/$totalCount ok)", ProbeCellTone.MUTED)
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

            val rp0Str = formatSecondMillis(shellSntp, zoneId)
            val isEarly = isShellEarly(sample, clampedOffset)
            val rp0Tone = when {
                clampedOffset <= 0 -> null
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
        requestedCount: Int
    ): CheckoutProbeResult? {
        val successful = samples.filter { it.isSuccess }
        if (successful.isEmpty()) return null

        val shells = successful.mapNotNull { it.shellMs }
        val apis = successful.mapNotNull { it.apiMs }
        val totals = successful.mapNotNull { it.totalMs }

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

        val firstSample = samples.firstOrNull { it.index == 1 && it.isSuccess }
        val warmTotals = if (firstSample != null) {
            successful.filter { it.index != 1 }.mapNotNull { it.totalMs }
        } else {
            emptyList()
        }
        val firstTotal = firstSample?.totalMs
        val warmMedian = if (warmTotals.isNotEmpty()) computeMedian(warmTotals) else null
        val firstSampleSlow = firstTotal != null &&
            warmMedian != null &&
            (firstTotal - warmMedian >= COLD_SAMPLE_MIN_DELTA_MS) &&
            (firstTotal >= (warmMedian * COLD_SAMPLE_RATIO_THRESHOLD).toLong() ||
                firstTotal - warmMedian >= COLD_SAMPLE_ABS_DELTA_MS)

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
            warmMedianTotalMs = warmMedian,
            firstSampleSlow = firstSampleSlow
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
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val clampedOffset = clampOffsetMs(offsetMs)
        val okCount = samples.count { it.isSuccess }
        val targetLabel = targetPackage ?: "none"
        return buildString {
            appendLine(
                "UI Checkout Probe · pin=($pinX,$pinY) · target=$targetLabel · offset=${clampedOffset}ms · $okCount/$requestedCount ok"
            )
            if (samples.isEmpty()) {
                append("No runs recorded.")
                return@buildString
            }
            for (sample in samples) {
                appendLine()
                appendLine("#${sample.index} (${sample.targetPackage})")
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
            appendLine("offsetMs: ${clampedOffset}ms")
            appendLine("runs: $okCount/$requestedCount ok")
            appendLine("target: $targetLabel")
            if (result != null) {
                appendLine("Median Shell: ${result.medianShellMs}ms")
                appendLine("Median API: ${result.medianApiMs}ms")
                appendLine("Median Total: ${result.medianTotalMs}ms")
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
