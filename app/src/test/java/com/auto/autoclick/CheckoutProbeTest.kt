package com.auto.autoclick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckoutProbeTest {

    private val btnBounds = ScreenBounds(845, 2602, 1145, 2667)
    private val priceBounds = ScreenBounds(504, 2626, 740, 2699)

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
    fun computeResult_computesMediansJitterLeadAndFixedDelay() {
        // Sample 1: Shell=310, API=440, Total=750
        // Sample 2: Shell=300, API=410, Total=710
        // Sample 3: Shell=340, API=460, Total=800
        // Medians: Shell=310, API=440, Total=750, min=710, max=800, Jitter=(800-710)/2=45
        // Est. Lead = 310 + (440 * 0.40).toLong() = 310 + 176 = 486
        // Fixed Delay = 750 + 45 + 100 = 895
        val samples = listOf(
            CheckoutProbeSample(1, "com.shopee.lite.id", 1_000L, 1_310L, InitialPriceState.RP0, 1_750L, 55_000L, backPressed = true),
            CheckoutProbeSample(2, "com.shopee.lite.id", 3_000L, 3_300L, InitialPriceState.MEMUAT, 3_710L, 55_000L, backPressed = true),
            CheckoutProbeSample(3, "com.shopee.lite.id", 5_000L, 5_340L, InitialPriceState.BLANK, 5_800L, 55_000L, backPressed = true)
        )

        val result = CheckoutProbe.computeResult(
            samples = samples,
            targetPackage = "com.shopee.lite.id",
            pinX = 540,
            pinY = 1800,
            requestedCount = 3
        )
        assertNotNull(result)
        result!!
        assertEquals(3, result.successfulCount)
        assertEquals(310L, result.medianShellMs)
        assertEquals(440L, result.medianApiMs)
        assertEquals(750L, result.medianTotalMs)
        assertEquals(45L, result.jitterMs)
        assertEquals(486L, result.estLeadMs)
        assertEquals(895L, result.recommendedFixedDelayMs)
        assertEquals(55_000L, result.priceRp)
        assertFalse(result.firstSampleSlow)

        val summary = result.formatSummary()
        assertTrue(summary.contains("Shell: 310ms | API: 440ms | Total: 750ms (±45ms)"))
        assertTrue(summary.contains("Est. Lead: 486ms | Price: Rp55.000"))
        assertFalse(summary.contains("Note: #1 slower"))

        val log = CheckoutProbe.formatLog(540, 1800, "com.shopee.lite.id", 3, samples, result)
        assertTrue(log.contains("tShell=1310 (310ms, Rp0)"))
        assertTrue(log.contains("tPrice=1750 (API 440ms, Tot 750ms)"))
        assertTrue(log.contains("price=Rp55.000"))
        assertTrue(log.contains("memuat"))
        assertTrue(log.contains("blank"))
    }

    @Test
    fun computeResult_flagsSlowFirstSampleAndHandlesSingleRun() {
        val coldSamples = listOf(
            CheckoutProbeSample(1, "com.shopee.id", 1_000L, 1_550L, InitialPriceState.MEMUAT, 2_150L, 42_000L, true),
            CheckoutProbeSample(2, "com.shopee.id", 3_000L, 3_300L, InitialPriceState.RP0, 3_740L, 42_000L, true),
            CheckoutProbeSample(3, "com.shopee.id", 5_000L, 5_310L, InitialPriceState.RP0, 5_760L, 42_000L, true)
        )
        val coldResult = CheckoutProbe.computeResult(coldSamples, "com.shopee.id", 100, 200, 3)!!
        assertTrue(coldResult.firstSampleSlow)
        assertTrue(coldResult.formatSummary().contains("Note: #1 slower (1150ms vs 750ms warm)"))

        val single = listOf(
            CheckoutProbeSample(1, "com.shopee.id", 1_000L, 1_300L, InitialPriceState.ALREADY_PRICED, 1_300L, 30_000L, true)
        )
        val singleResult = CheckoutProbe.computeResult(single, "com.shopee.id", 100, 200, 1)!!
        assertEquals(0L, singleResult.medianApiMs)
        assertEquals(0L, singleResult.jitterMs)
        assertEquals(300L, singleResult.estLeadMs)
        assertEquals(400L, singleResult.recommendedFixedDelayMs)
        assertFalse(singleResult.formatSummary().contains("±"))
    }

    @Test
    fun computeResult_returnsNullWhenAllSamplesFailed() {
        val failed = listOf(
            CheckoutProbeSample(1, "com.shopee.id", 1_000L, null, null, null, null, backPressed = false, abortReason = "tShell timeout (5000ms)")
        )
        assertNull(CheckoutProbe.computeResult(failed, "com.shopee.id", 100, 200, 3))
        val log = CheckoutProbe.formatLog(100, 200, "com.shopee.id", 3, failed, null)
        assertTrue(log.contains("tShell=null initialState=null tPrice=null price=null back=no"))
        assertTrue(log.contains("tShell timeout"))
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
}
