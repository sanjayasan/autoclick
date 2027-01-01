package com.auto.autoclick

import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckoutProbeTest {

    private val btnBounds = ScreenBounds(845, 2602, 1145, 2667)
    private val priceBounds = ScreenBounds(504, 2626, 740, 2699)
    private val utc = ZoneOffset.UTC

    private fun utcMs(hour: Int, minute: Int, second: Int, millis: Int): Long {
        return LocalDateTime.of(2026, 12, 31, hour, minute, second, millis * 1_000_000)
            .toInstant(utc)
            .toEpochMilli()
    }

    @Test
    fun parseOffsetAndRuns_enforcesBounds() {
        assertEquals(0, CheckoutProbe.parseOffsetMs("0"))
        assertEquals(500, CheckoutProbe.parseOffsetMs("500"))
        assertEquals(999, CheckoutProbe.parseOffsetMs("999"))
        assertNull(CheckoutProbe.parseOffsetMs("-1"))
        assertNull(CheckoutProbe.parseOffsetMs("1000"))
        assertNull(CheckoutProbe.parseOffsetMs(""))
        assertNull(CheckoutProbe.parseOffsetMs("abc"))

        assertEquals(1, CheckoutProbe.parseRuns("1"))
        assertEquals(3, CheckoutProbe.parseRuns("3"))
        assertEquals(20, CheckoutProbe.parseRuns("20"))
        assertNull(CheckoutProbe.parseRuns("0"))
        assertNull(CheckoutProbe.parseRuns("21"))
        assertNull(CheckoutProbe.parseRuns(""))
    }

    @Test
    fun computeNextScheduledSntpMs_enforcesMinLeadAndOffsetSlot() {
        // 11:11:03.000 + 1200ms = 11:11:04.200 -> earliest .500 is 11:11:04.500
        assertEquals(
            utcMs(11, 11, 4, 500),
            CheckoutProbe.computeNextScheduledSntpMs(utcMs(11, 11, 3, 0), offsetMs = 500)
        )
        // Exact 1200ms boundary: 11:11:03.300 + 1200ms = 11:11:04.500 -> stays at :04.500
        assertEquals(
            utcMs(11, 11, 4, 500),
            CheckoutProbe.computeNextScheduledSntpMs(utcMs(11, 11, 3, 300), offsetMs = 500)
        )
        // 1ms past boundary: 11:11:03.301 + 1200ms = 11:11:04.501 -> jumps to :05.500
        assertEquals(
            utcMs(11, 11, 5, 500),
            CheckoutProbe.computeNextScheduledSntpMs(utcMs(11, 11, 3, 301), offsetMs = 500)
        )
        // Offset 0: 11:11:03.800 + 1200ms = 11:11:05.000 -> exact :05.000
        assertEquals(
            utcMs(11, 11, 5, 0),
            CheckoutProbe.computeNextScheduledSntpMs(utcMs(11, 11, 3, 800), offsetMs = 0)
        )
        // Offset 0 past boundary: 11:11:03.801 + 1200ms = 11:11:05.001 -> jumps to :06.000
        assertEquals(
            utcMs(11, 11, 6, 0),
            CheckoutProbe.computeNextScheduledSntpMs(utcMs(11, 11, 3, 801), offsetMs = 0)
        )
    }

    @Test
    fun computeBoundarySntpMs_handlesPositiveAndZeroOffsets() {
        assertEquals(
            utcMs(11, 11, 5, 0),
            CheckoutProbe.computeBoundarySntpMs(utcMs(11, 11, 4, 500))
        )
        assertEquals(
            utcMs(11, 11, 5, 0),
            CheckoutProbe.computeBoundarySntpMs(utcMs(11, 11, 4, 1))
        )
        assertEquals(
            utcMs(11, 11, 5, 0),
            CheckoutProbe.computeBoundarySntpMs(utcMs(11, 11, 5, 0))
        )
        assertEquals(":04.500", CheckoutProbe.formatShortSecond(utcMs(11, 11, 4, 500), utc))
    }

    @Test
    fun classifyInitialPriceState_distinguishesAllFourStates() {
        assertEquals(
            InitialPriceState.MEMUAT,
            CheckoutProbe.classifyInitialPriceState(
                CheckoutSnapshot(true, btnBounds, isLoading = true, selectedPrice = PriceCandidate("Rp0", 0L, priceBounds))
            )
        )
        assertEquals(
            InitialPriceState.RP0,
            CheckoutProbe.classifyInitialPriceState(
                CheckoutSnapshot(true, btnBounds, isLoading = false, selectedPrice = PriceCandidate("Rp0", 0L, priceBounds))
            )
        )
        assertEquals(
            InitialPriceState.BLANK,
            CheckoutProbe.classifyInitialPriceState(
                CheckoutSnapshot(true, btnBounds, isLoading = false, selectedPrice = null)
            )
        )
        assertEquals(
            InitialPriceState.ALREADY_PRICED,
            CheckoutProbe.classifyInitialPriceState(
                CheckoutSnapshot(true, btnBounds, isLoading = false, selectedPrice = PriceCandidate("Rp55.000", 55_000L, priceBounds))
            )
        )
    }

    @Test
    fun isPriceReady_requiresButtonNoLoadingAndPositivePrice() {
        val price0 = PriceCandidate("Rp0", 0L, priceBounds)
        val price55k = PriceCandidate("Rp55.000", 55_000L, priceBounds)
        assertFalse(CheckoutProbe.isPriceReady(CheckoutSnapshot(false, null, false, price55k)))
        assertFalse(CheckoutProbe.isPriceReady(CheckoutSnapshot(true, btnBounds, true, price55k)))
        assertFalse(CheckoutProbe.isPriceReady(CheckoutSnapshot(true, btnBounds, false, price0)))
        assertFalse(CheckoutProbe.isPriceReady(CheckoutSnapshot(true, btnBounds, false, null)))
        assertTrue(CheckoutProbe.isPriceReady(CheckoutSnapshot(true, btnBounds, false, price55k)))
    }

    @Test
    fun computeResult_andFormatLog_emitWallClockDeltasAndBoundary() {
        // Sample 1: sched :04.500, click :04.502 (+2ms drift), shell +310ms (:04.812), api +328ms -> price :05.140 (+140ms vs :05.000)
        // Sample 2: sched :07.500, click :07.501 (+1ms drift), shell +294ms (:07.795), api +145ms -> price :07.940 (-60ms vs :08.000)
        // Sample 3: sched :10.500, click :10.503 (+3ms drift), shell +340ms (:10.843), api +460ms -> price :11.303 (+303ms vs :11.000)
        val samples = listOf(
            CheckoutProbeSample(
                index = 1,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 4, 500),
                tClickSntpMs = utcMs(11, 11, 4, 502),
                tClickElapsedMs = 1_000L,
                tShellElapsedMs = 1_310L,
                initialPriceState = InitialPriceState.RP0,
                tPriceElapsedMs = 1_638L,
                priceRp = 55_000L,
                backPressed = true
            ),
            CheckoutProbeSample(
                index = 2,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 7, 500),
                tClickSntpMs = utcMs(11, 11, 7, 501),
                tClickElapsedMs = 3_000L,
                tShellElapsedMs = 3_294L,
                initialPriceState = InitialPriceState.MEMUAT,
                tPriceElapsedMs = 3_439L,
                priceRp = 55_000L,
                backPressed = true
            ),
            CheckoutProbeSample(
                index = 3,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 10, 500),
                tClickSntpMs = utcMs(11, 11, 10, 503),
                tClickElapsedMs = 5_000L,
                tShellElapsedMs = 5_340L,
                initialPriceState = InitialPriceState.BLANK,
                tPriceElapsedMs = 5_800L,
                priceRp = 55_000L,
                backPressed = true
            )
        )

        val result = CheckoutProbe.computeResult(
            samples = samples,
            targetPackage = "com.shopee.lite.id",
            pinX = 540,
            pinY = 1800,
            offsetMs = 500,
            requestedCount = 3
        )
        assertNotNull(result)
        result!!
        assertEquals(3, result.successfulCount)
        assertEquals(500, result.offsetMs)
        assertEquals(310L, result.medianShellMs)
        assertEquals(328L, result.medianApiMs)
        assertEquals(638L, result.medianTotalMs)
        // min=439, max=800 -> jitter=(800-439)/2=180
        assertEquals(180L, result.jitterMs)
        // fixedDelay = 638 + 180 + 100 = 918
        assertEquals(918L, result.recommendedFixedDelayMs)
        assertEquals(55_000L, result.priceRp)

        val summary = result.formatSummary()
        assertTrue(summary.contains("Shell: 310ms | API: 328ms | Total: 638ms (±180ms)"))
        assertTrue(summary.contains("Price: Rp55.000"))
        assertFalse(summary.contains("Est. Lead"))

        val log = CheckoutProbe.formatLog(540, 1800, "com.shopee.lite.id", 500, 3, samples, result, utc)
        assertTrue(log.contains("offset=500ms · 3/3 ok"))
        assertTrue(log.contains("sched: 11:11:04.500"))
        assertTrue(log.contains("click: 11:11:04.502 (drift +2ms)"))
        assertTrue(log.contains("shell: 11:11:04.812 (+310ms, Rp0)"))
        assertTrue(log.contains("price: 11:11:05.140 (api=+328ms, total=+638ms, Rp55.000, +140ms vs :05.000)"))
        assertTrue(log.contains("shell: 11:11:07.795 (+294ms, memuat)"))
        assertTrue(log.contains("price: 11:11:07.940 (api=+145ms, total=+439ms, Rp55.000, -60ms vs :08.000)"))
        assertTrue(log.contains("shell: 11:11:10.843 (+340ms, blank)"))
        assertTrue(log.contains("=== Summary ==="))
        assertTrue(log.contains("offsetMs: 500ms"))
        assertTrue(log.contains("runs: 3/3 ok"))
        assertTrue(log.contains("target: com.shopee.lite.id"))
        assertTrue(log.contains("Median Shell: 310ms"))
        assertTrue(log.contains("Median API: 328ms"))
        assertTrue(log.contains("Median Total: 638ms"))
        assertTrue(log.contains("Jitter: 180ms"))
        assertFalse(log.contains("Est. Lead"))
    }

    @Test
    fun buildInlineTable_formatsCompactRowsAndColorSpans() {
        val samples = listOf(
            // On-time/after whole second (:05.000): shell :05.117 -> green
            CheckoutProbeSample(
                index = 1,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 4, 500),
                tClickSntpMs = utcMs(11, 11, 4, 500),
                tClickElapsedMs = 1_000L,
                tShellElapsedMs = 1_617L,
                initialPriceState = InitialPriceState.RP0,
                tPriceElapsedMs = 2_169L,
                priceRp = 19_000L,
                backPressed = true
            ),
            // Early before next whole second (:08.000): shell :07.950 -> amber + "!"
            CheckoutProbeSample(
                index = 2,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 7, 500),
                tClickSntpMs = utcMs(11, 11, 7, 500),
                tClickElapsedMs = 3_000L,
                tShellElapsedMs = 3_450L,
                initialPriceState = InitialPriceState.RP0,
                tPriceElapsedMs = 3_920L,
                priceRp = 19_000L,
                backPressed = true
            ),
            // tShell timeout -> red "<#>  <ss.SSS>  TIMEOUT"
            CheckoutProbeSample(
                index = 3,
                targetPackage = "com.shopee.lite.id",
                scheduledSntpMs = utcMs(11, 11, 10, 500),
                tClickSntpMs = utcMs(11, 11, 10, 502),
                tClickElapsedMs = 5_000L,
                tShellElapsedMs = null,
                initialPriceState = null,
                tPriceElapsedMs = null,
                priceRp = null,
                backPressed = false,
                abortReason = "tShell timeout (5000ms)"
            )
        )
        val result = CheckoutProbe.computeResult(samples, "com.shopee.lite.id", 540, 1800, 500, 3)!!
        val table = CheckoutProbe.buildInlineTable(samples, result, offsetMs = 500, requestedCount = 3, zoneId = utc)
        val lines = table.text.lines()

        assertEquals("Cold#1 Rp0:617 API:552", lines[0])
        assertEquals("Warm#2 Rp0:450 API:470 Rp19.000", lines[1])
        assertEquals("#  Clk     Rp0     Price   ΔRp0", lines[2])
        assertEquals("1  04.500  05.117  05.669  617", lines[3])
        assertEquals("2  07.500  07.950! 08.420  450", lines[4])
        assertEquals("3  10.502  TIMEOUT", lines[5])

        assertTrue(table.spans.any { table.text.substring(it.start, it.end) == "05.117" && it.tone == ProbeCellTone.OK_GREEN })
        assertTrue(table.spans.any { table.text.substring(it.start, it.end) == "07.950!" && it.tone == ProbeCellTone.EARLY_AMBER })
        assertTrue(table.spans.any { table.text.substring(it.start, it.end) == "3  10.502  TIMEOUT" && it.tone == ProbeCellTone.ERROR_RED })

        // offsetMs == 0: no early "!" and no green/amber tint on Rp0
        val zeroSamples = listOf(
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 5, 0), utcMs(11, 11, 5, 0), 1_000L, 1_300L, InitialPriceState.RP0, 1_500L, 19_000L, true)
        )
        val zeroResult = CheckoutProbe.computeResult(zeroSamples, "com.shopee.id", 100, 200, 0, 1)!!
        val zeroTable = CheckoutProbe.buildInlineTable(zeroSamples, zeroResult, offsetMs = 0, requestedCount = 1, zoneId = utc)
        assertEquals("Cold Rp0:300 API:200 Rp19.000", zeroTable.text.lines()[0])
        assertEquals("1  05.000  05.300  05.500  300", zeroTable.text.lines()[2])
        assertFalse(zeroTable.spans.any { it.tone == ProbeCellTone.EARLY_AMBER || it.tone == ProbeCellTone.OK_GREEN })

        // tPrice timeout (shell present, price null): TIMEOUT cell tinted red
        val priceTimeoutSamples = listOf(
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 5, 500), utcMs(11, 11, 5, 500), 1_000L, 1_600L, InitialPriceState.MEMUAT, null, null, true, "tPrice timeout (5000ms)")
        )
        val ptTable = CheckoutProbe.buildInlineTable(priceTimeoutSamples, null, offsetMs = 500, requestedCount = 1, zoneId = utc)
        assertEquals("Cold Rp0:-- API:-- (0/1 ok)", ptTable.text.lines()[0])
        assertEquals("1  05.500  06.100  TIMEOUT 600", ptTable.text.lines()[2])
        assertTrue(ptTable.spans.any { tableText -> tableText.tone == ProbeCellTone.ERROR_RED && ptTable.text.substring(tableText.start, tableText.end) == "TIMEOUT" })
        assertTrue(ptTable.spans.any { tableText -> tableText.tone == ProbeCellTone.OK_GREEN && ptTable.text.substring(tableText.start, tableText.end) == "06.100" })
    }

    @Test
    fun computeResult_flagsSlowFirstSampleAndHandlesSingleRun() {
        val coldSamples = listOf(
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 4, 500), utcMs(11, 11, 4, 501), 1_000L, 1_550L, InitialPriceState.MEMUAT, 2_150L, 42_000L, true),
            CheckoutProbeSample(2, "com.shopee.id", utcMs(11, 11, 7, 500), utcMs(11, 11, 7, 501), 3_000L, 3_300L, InitialPriceState.RP0, 3_740L, 42_000L, true),
            CheckoutProbeSample(3, "com.shopee.id", utcMs(11, 11, 10, 500), utcMs(11, 11, 10, 501), 5_000L, 5_310L, InitialPriceState.RP0, 5_760L, 42_000L, true)
        )
        val coldResult = CheckoutProbe.computeResult(coldSamples, "com.shopee.id", 100, 200, 500, 3)!!
        assertTrue(coldResult.firstSampleSlow)
        assertTrue(coldResult.formatSummary().contains("Note: #1 slower (1150ms vs 750ms warm)"))

        val single = listOf(
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 5, 0), utcMs(11, 11, 5, 2), 1_000L, 1_300L, InitialPriceState.ALREADY_PRICED, 1_300L, 30_000L, true)
        )
        val singleResult = CheckoutProbe.computeResult(single, "com.shopee.id", 100, 200, 0, 1)!!
        assertEquals(0L, singleResult.medianApiMs)
        assertEquals(0L, singleResult.jitterMs)
        assertEquals(400L, singleResult.recommendedFixedDelayMs)
        assertFalse(singleResult.formatSummary().contains("±"))
    }

    @Test
    fun computeResult_returnsNullWhenAllSamplesFailed_andLogsTimeout() {
        val failed = listOf(
            CheckoutProbeSample(
                index = 1,
                targetPackage = "com.shopee.id",
                scheduledSntpMs = utcMs(11, 11, 4, 500),
                tClickSntpMs = utcMs(11, 11, 4, 503),
                tClickElapsedMs = 1_000L,
                tShellElapsedMs = null,
                initialPriceState = null,
                tPriceElapsedMs = null,
                priceRp = null,
                backPressed = false,
                abortReason = "tShell timeout (5000ms)"
            )
        )
        assertNull(CheckoutProbe.computeResult(failed, "com.shopee.id", 100, 200, 500, 3))
        val log = CheckoutProbe.formatLog(100, 200, "com.shopee.id", 500, 3, failed, null, utc)
        assertTrue(log.contains("sched: 11:11:04.500"))
        assertTrue(log.contains("click: 11:11:04.503 (drift +3ms)"))
        assertTrue(log.contains("shell: TIMEOUT (5000ms)"))
        assertTrue(log.contains("price: -"))
        assertTrue(log.contains("back:  no"))
        assertTrue(log.contains("runs: 0/3 ok"))
    }

    @Test
    fun selectShopeePackageForProbe_andOrderButtonGuard() {
        assertEquals(
            "com.shopee.lite.id",
            NodeInspector.selectShopeePackageForProbe(
                windowsAtPoint = listOf("com.android.systemui", "com.shopee.lite.id"),
                allVisibleShopeePackages = listOf("com.shopee.id", "com.shopee.lite.id")
            )
        )
        assertEquals(
            "com.shopee.id",
            NodeInspector.selectShopeePackageForProbe(
                windowsAtPoint = listOf("com.android.launcher"),
                allVisibleShopeePackages = listOf("com.shopee.id")
            )
        )
        assertNull(
            NodeInspector.selectShopeePackageForProbe(
                windowsAtPoint = listOf("com.example.other"),
                allVisibleShopeePackages = emptyList()
            )
        )

        val orderNode = InspectedNodeInfo("com.shopee.lite.id", "android.widget.TextView", null, "Buat Pesanan", null, false, true, 0, 0, 100, 50)
        val buyNode = InspectedNodeInfo("com.shopee.id", "android.widget.TextView", null, "Beli Sekarang", null, true, true, 0, 0, 100, 50)
        assertTrue(NodeInspector.isOrderButtonNode(orderNode))
        assertFalse(NodeInspector.isOrderButtonNode(buyNode))
        assertFalse(NodeInspector.isOrderButtonNode(null))
    }

    @Test
    fun parseSweepGapAndNormalPrice_enforcesBounds() {
        assertEquals(-500, CheckoutProbe.parseStepMs("-500"))
        assertEquals(0, CheckoutProbe.parseStepMs("0"))
        assertEquals(500, CheckoutProbe.parseStepMs("500"))
        assertNull(CheckoutProbe.parseStepMs("-501"))
        assertNull(CheckoutProbe.parseStepMs("501"))
        assertNull(CheckoutProbe.parseStepMs("-"))
        assertNull(CheckoutProbe.parseStepMs(""))

        assertEquals(0, CheckoutProbe.parseGapSeconds("0"))
        assertEquals(60, CheckoutProbe.parseGapSeconds("60"))
        assertNull(CheckoutProbe.parseGapSeconds("-1"))
        assertNull(CheckoutProbe.parseGapSeconds("61"))

        assertEquals(1L, CheckoutProbe.parseNormalPriceRp("1"))
        assertEquals(50_000L, CheckoutProbe.parseNormalPriceRp("50000"))
        assertNull(CheckoutProbe.parseNormalPriceRp("0"))
        assertNull(CheckoutProbe.parseNormalPriceRp(""))

        assertEquals(500, CheckoutProbe.computeRunOffsetMs(500, 0, 3))
        assertEquals(500, CheckoutProbe.computeRunOffsetMs(500, -250, 0))
        assertEquals(250, CheckoutProbe.computeRunOffsetMs(500, -250, 1))
        assertEquals(0, CheckoutProbe.computeRunOffsetMs(500, -250, 2))
        assertEquals(0, CheckoutProbe.computeRunOffsetMs(500, -250, 3))
        assertEquals(999, CheckoutProbe.computeRunOffsetMs(800, 150, 2))

        assertEquals(900L, CheckoutProbe.computePostBackDelayMs(0))
        assertEquals(5_000L, CheckoutProbe.computePostBackDelayMs(5))
    }

    @Test
    fun offsetSweep_tintsEachRowByItsOwnRunOffset() {
        val samples = listOf(
            // offset 500: shell :05.100 >= :05.000 -> green
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 4, 500), utcMs(11, 11, 4, 500), 1_000L, 1_600L, InitialPriceState.RP0, 2_000L, 19_000L, true),
            // offset 250: shell :06.950 < :07.000 -> amber + "!"
            CheckoutProbeSample(2, "com.shopee.id", utcMs(11, 11, 6, 250), utcMs(11, 11, 6, 250), 3_000L, 3_700L, InitialPriceState.RP0, 4_100L, 19_000L, true),
            // offset 0: no tint
            CheckoutProbeSample(3, "com.shopee.id", utcMs(11, 11, 9, 0), utcMs(11, 11, 9, 0), 5_000L, 5_600L, InitialPriceState.RP0, 6_000L, 19_000L, true)
        )
        val result = CheckoutProbe.computeResult(samples, "com.shopee.id", 540, 1800, 500, 3, stepMs = -250)!!
        val table = CheckoutProbe.buildInlineTable(samples, result, offsetMs = 500, requestedCount = 3, zoneId = utc, stepMs = -250)
        assertTrue(table.spans.any { table.text.substring(it.start, it.end) == "05.100" && it.tone == ProbeCellTone.OK_GREEN })
        assertTrue(table.spans.any { table.text.substring(it.start, it.end) == "06.950!" && it.tone == ProbeCellTone.EARLY_AMBER })
        assertFalse(table.spans.any { table.text.substring(it.start, it.end).startsWith("09.600") })

        val log = CheckoutProbe.formatLog(540, 1800, "com.shopee.id", 500, 3, samples, result, utc, stepMs = -250)
        assertTrue(log.contains("step=-250ms"))
        assertTrue(log.contains("[offset=250ms]"))
        assertTrue(log.contains("[offset=0ms]"))
    }

    @Test
    fun dropMode_flagsHitAndEarly_andFormatsShortDropClock() {
        assertEquals("59.450", CheckoutProbe.formatSecondMillis(utcMs(12, 0, 59, 450), utc))
        assertEquals(DropVerdict.HIT, CheckoutProbe.evaluateDropVerdict(19_000L, 50_000L))
        assertEquals(DropVerdict.EARLY, CheckoutProbe.evaluateDropVerdict(50_000L, 50_000L))
        assertEquals(DropVerdict.EARLY, CheckoutProbe.evaluateDropVerdict(55_000L, 50_000L))
        assertNull(CheckoutProbe.evaluateDropVerdict(19_000L, null))
        assertNull(CheckoutProbe.evaluateDropVerdict(null, 50_000L))

        val hitSample = listOf(
            CheckoutProbeSample(1, "com.shopee.lite.id", utcMs(12, 0, 59, 450), utcMs(12, 0, 59, 451), 1_000L, 1_617L, InitialPriceState.RP0, 2_272L, 19_000L, true)
        )
        val hitRes = CheckoutProbe.computeResult(hitSample, "com.shopee.lite.id", 540, 1800, 450, 1, mode = ProbeMode.DROP, normalPriceRp = 50_000L)!!
        assertEquals(DropVerdict.HIT, hitRes.dropVerdict)
        val hitTable = CheckoutProbe.buildInlineTable(hitSample, hitRes, offsetMs = 450, requestedCount = 1, zoneId = utc, mode = ProbeMode.DROP)
        assertEquals("Cold Rp0:617 API:655 Rp19.000 HIT", hitTable.text.lines()[0])
        assertTrue(hitTable.spans.any { hitTable.text.substring(it.start, it.end) == "HIT" && it.tone == ProbeCellTone.OK_GREEN })

        val earlySample = listOf(
            CheckoutProbeSample(1, "com.shopee.lite.id", utcMs(12, 0, 59, 450), utcMs(12, 0, 59, 451), 1_000L, 1_617L, InitialPriceState.RP0, 2_272L, 50_000L, true)
        )
        val earlyRes = CheckoutProbe.computeResult(earlySample, "com.shopee.lite.id", 540, 1800, 450, 1, mode = ProbeMode.DROP, normalPriceRp = 50_000L)!!
        assertEquals(DropVerdict.EARLY, earlyRes.dropVerdict)
        val earlyTable = CheckoutProbe.buildInlineTable(earlySample, earlyRes, offsetMs = 450, requestedCount = 1, zoneId = utc, mode = ProbeMode.DROP)
        assertEquals("Cold Rp0:617 API:655 Rp50.000 EARLY", earlyTable.text.lines()[0])
        assertTrue(earlyTable.spans.any { earlyTable.text.substring(it.start, it.end) == "EARLY" && it.tone == ProbeCellTone.EARLY_AMBER })

        val log = CheckoutProbe.formatLog(
            540, 1800, "com.shopee.lite.id", 450, 1, hitSample, hitRes, utc,
            mode = ProbeMode.DROP, normalPriceRp = 50_000L, dropTimeText = "12:00:59.450"
        )
        assertTrue(log.contains("mode=DROP"))
        assertTrue(log.contains("at=12:00:59.450"))
        assertTrue(log.contains("[HIT]"))
        assertTrue(log.contains("Verdict: HIT"))
    }

    @Test
    fun coldWarmSeparation_andMicroTimestamps_inTableAndLog() {
        val samples = listOf(
            CheckoutProbeSample(1, "com.shopee.id", utcMs(11, 11, 4, 500), utcMs(11, 11, 4, 501), 1_000L, 1_617L, InitialPriceState.RP0, 2_272L, 19_000L, true, tUpElapsedMs = 1_018L, tLeaveElapsedMs = 1_210L),
            CheckoutProbeSample(2, "com.shopee.id", utcMs(11, 11, 14, 500), utcMs(11, 11, 14, 501), 10_000L, 10_600L, InitialPriceState.RP0, 11_100L, 19_000L, true, tUpElapsedMs = 10_020L, tLeaveElapsedMs = 10_200L),
            CheckoutProbeSample(3, "com.shopee.id", utcMs(11, 11, 24, 500), utcMs(11, 11, 24, 501), 20_000L, 20_606L, InitialPriceState.RP0, 21_141L, 19_000L, true, tUpCancelled = true, tLeaveElapsedMs = null),
            CheckoutProbeSample(4, "com.shopee.id", utcMs(11, 11, 34, 500), utcMs(11, 11, 34, 501), 30_000L, 30_620L, InitialPriceState.RP0, 31_268L, 19_000L, true, tUpElapsedMs = 30_022L, tLeaveElapsedMs = 30_220L)
        )
        val result = CheckoutProbe.computeResult(samples, "com.shopee.id", 540, 1800, 500, 4, gapSeconds = 10)!!
        assertEquals(617L, result.coldShellMs)
        assertEquals(655L, result.coldApiMs)
        assertEquals("#2-4", result.warmRangeLabel)
        assertEquals(606L, result.warmMedianShellMs)
        assertEquals(535L, result.warmMedianApiMs)
        assertEquals(20L, result.medianUpMs)
        assertEquals(210L, result.medianLeaveMs)

        val table = CheckoutProbe.buildInlineTable(samples, result, offsetMs = 500, requestedCount = 4, zoneId = utc)
        assertEquals("Cold#1 Rp0:617 API:655", table.text.lines()[0])
        assertEquals("Warm#2-4 Rp0:606 API:535 ±84ms Rp19.000", table.text.lines()[1])

        val log = CheckoutProbe.formatLog(540, 1800, "com.shopee.id", 500, 4, samples, result, utc, gapSeconds = 10)
        assertTrue(log.contains("gap=10s"))
        assertTrue(log.contains("up: +18ms | leave: +210ms | shell: +617ms | api: +655ms"))
        assertTrue(log.contains("up: cancel | leave: n/a | shell: +606ms | api: +535ms"))
        assertTrue(log.contains("Median Up: 20ms"))
        assertTrue(log.contains("Median Leave: 210ms"))
        assertTrue(log.contains("Cold (#1): shell=617ms, api=655ms, total=1272ms"))
        assertTrue(log.contains("Warm Median (#2..N, n=3): shell=606ms, api=535ms, total=1141ms, jitter=84ms"))

        assertEquals(
            setOf("beli sekarang"),
            NodeInspector.selectProbeLeaveAnchors("Beli\nSekarang", null, listOf("Rp50.000", "Keranjang"))
        )
        assertEquals(
            setOf("checkout", "rp50.000"),
            NodeInspector.selectProbeLeaveAnchors(null, null, listOf("Checkout", "Rp50.000"))
        )
    }
}
