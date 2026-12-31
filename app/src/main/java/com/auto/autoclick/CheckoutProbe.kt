package com.auto.autoclick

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
    val tClickElapsedMs: Long,
    val tShellElapsedMs: Long?,
    val initialPriceState: InitialPriceState?,
    val tPriceElapsedMs: Long?,
    val priceRp: Long?,
    val backPressed: Boolean,
    val abortReason: String? = null
) {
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

    val isSuccess: Boolean
        get() = tShellElapsedMs != null &&
            tPriceElapsedMs != null &&
            priceRp != null &&
            priceRp > 0L
}

data class CheckoutProbeResult(
    val samples: List<CheckoutProbeSample>,
    val targetPackage: String,
    val pinX: Int,
    val pinY: Int,
    val requestedCount: Int,
    val successfulCount: Int,
    val medianShellMs: Long,
    val medianApiMs: Long,
    val medianTotalMs: Long,
    val minTotalMs: Long,
    val maxTotalMs: Long,
    val jitterMs: Long,
    val estLeadMs: Long,
    val recommendedFixedDelayMs: Long,
    val priceRp: Long,
    val firstSampleTotalMs: Long?,
    val warmMedianTotalMs: Long?,
    val firstSampleSlow: Boolean
) {
    fun formatSummary(): String {
        val jitterPart = if (successfulCount >= 2) " (±${jitterMs}ms)" else ""
        val line1 = "Shell: ${medianShellMs}ms | API: ${medianApiMs}ms | Total: ${medianTotalMs}ms$jitterPart"
        val line2 = "Est. Lead: ${estLeadMs}ms | Price: ${NodeInspector.formatRupiah(priceRp)}"
        return if (firstSampleSlow && firstSampleTotalMs != null && warmMedianTotalMs != null) {
            "$line1\n$line2\nNote: #1 slower (${firstSampleTotalMs}ms vs ${warmMedianTotalMs}ms warm)"
        } else {
            "$line1\n$line2"
        }
    }
}

/**
 * Pure math, classification, and formatting helpers for the empirical UI Checkout Probe.
 *
 * Measures real Shopee checkout latency by tapping a user-chosen button ("Beli Sekarang"
 * or "Checkout"), detecting `tShell` ("Buat Pesanan") and `tPrice` (non-zero bottom-bar Rp
 * with "memuat" absent), and safely pressing Back between samples.
 */
object CheckoutProbe {
    const val DEFAULT_SAMPLE_COUNT = 3
    const val ALT_SAMPLE_COUNT = 1
    const val SAMPLE_TIMEOUT_MS = 5_000L
    const val POLL_INTERVAL_MS = 20L
    const val BACK_PRE_DELAY_MS = 250L
    const val BACK_DISAPPEAR_TIMEOUT_MS = 3_000L
    const val SETTLE_AFTER_BACK_MS = 900L
    const val FIXED_DELAY_BUFFER_MS = 100L
    const val API_LEAD_WEIGHT = 0.40

    private const val COLD_SAMPLE_MIN_DELTA_MS = 100L
    private const val COLD_SAMPLE_ABS_DELTA_MS = 200L
    private const val COLD_SAMPLE_RATIO_THRESHOLD = 1.25

    fun normalizeSampleCount(count: Int): Int {
        return if (count == ALT_SAMPLE_COUNT) ALT_SAMPLE_COUNT else DEFAULT_SAMPLE_COUNT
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

    fun computeEstLeadMs(medianShellMs: Long, medianApiMs: Long): Long {
        return medianShellMs.coerceAtLeast(0L) +
            (medianApiMs.coerceAtLeast(0L) * API_LEAD_WEIGHT).toLong()
    }

    fun computeRecommendedFixedDelayMs(medianTotalMs: Long, jitterMs: Long): Long {
        return medianTotalMs.coerceAtLeast(0L) + jitterMs.coerceAtLeast(0L) + FIXED_DELAY_BUFFER_MS
    }

    fun computeResult(
        samples: List<CheckoutProbeSample>,
        targetPackage: String,
        pinX: Int,
        pinY: Int,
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
        val estLeadMs = computeEstLeadMs(medianShellMs, medianApiMs)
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
            requestedCount = requestedCount,
            successfulCount = successful.size,
            medianShellMs = medianShellMs,
            medianApiMs = medianApiMs,
            medianTotalMs = medianTotalMs,
            minTotalMs = minTotalMs,
            maxTotalMs = maxTotalMs,
            jitterMs = jitterMs,
            estLeadMs = estLeadMs,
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
        requestedCount: Int,
        samples: List<CheckoutProbeSample>,
        result: CheckoutProbeResult?
    ): String {
        val okCount = samples.count { it.isSuccess }
        return buildString {
            appendLine(
                "UI Checkout Probe · pin=($pinX,$pinY) · target=${targetPackage ?: "none"} · $okCount/$requestedCount ok"
            )
            if (samples.isEmpty()) {
                append("No samples recorded.")
                return@buildString
            }
            for (sample in samples) {
                append("#${sample.index} tClick=${sample.tClickElapsedMs} ")
                if (sample.tShellElapsedMs != null) {
                    val stateLabel = sample.initialPriceState?.label ?: "unknown"
                    append("tShell=${sample.tShellElapsedMs} (${sample.shellMs}ms, $stateLabel) ")
                } else {
                    append("tShell=null initialState=null ")
                }
                if (sample.tPriceElapsedMs != null) {
                    append("tPrice=${sample.tPriceElapsedMs} (API ${sample.apiMs}ms, Tot ${sample.totalMs}ms) ")
                } else {
                    append("tPrice=null ")
                }
                val rpLabel = sample.priceRp?.let { NodeInspector.formatRupiah(it) } ?: "null"
                append("price=$rpLabel back=${if (sample.backPressed) "yes" else "no"}")
                if (!sample.abortReason.isNullOrBlank()) {
                    append(" reason=${sample.abortReason}")
                }
                appendLine()
            }
            if (result != null) {
                append(
                    "Median: Shell=${result.medianShellMs}ms API=${result.medianApiMs}ms " +
                        "Total=${result.medianTotalMs}ms Jitter=${result.jitterMs}ms " +
                        "EstLead=${result.estLeadMs}ms FixedDelay=${result.recommendedFixedDelayMs}ms " +
                        "Price=${NodeInspector.formatRupiah(result.priceRp)}"
                )
                if (result.firstSampleSlow && result.firstSampleTotalMs != null && result.warmMedianTotalMs != null) {
                    appendLine()
                    append("Note: #1 slower (${result.firstSampleTotalMs}ms vs ${result.warmMedianTotalMs}ms warm)")
                }
            } else {
                append("Median: unavailable (0 successful samples)")
            }
        }.trimEnd()
    }
}
