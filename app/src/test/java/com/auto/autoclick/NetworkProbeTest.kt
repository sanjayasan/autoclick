package com.auto.autoclick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProbeTest {

    @Test
    fun normalizeUrl_handlesSchemesAndRejectsInvalid() {
        assertEquals("https://shopee.co.id", NetworkProbe.normalizeUrl("https://shopee.co.id"))
        assertEquals("https://shopee.co.id", NetworkProbe.normalizeUrl("  shopee.co.id  "))
        assertEquals("http://example.com/path", NetworkProbe.normalizeUrl("http://example.com/path"))
        assertNull(NetworkProbe.normalizeUrl(""))
        assertNull(NetworkProbe.normalizeUrl("   "))
        assertNull(NetworkProbe.normalizeUrl("ftp://example.com"))
    }

    @Test
    fun parseBaseLeadMs_validatesBounds() {
        assertEquals(450L, NetworkProbe.parseBaseLeadMs("450"))
        assertEquals(0L, NetworkProbe.parseBaseLeadMs("0"))
        assertEquals(60_000L, NetworkProbe.parseBaseLeadMs("60000"))
        assertNull(NetworkProbe.parseBaseLeadMs("-1"))
        assertNull(NetworkProbe.parseBaseLeadMs("60001"))
        assertNull(NetworkProbe.parseBaseLeadMs(""))
        assertNull(NetworkProbe.parseBaseLeadMs("abc"))
    }

    @Test
    fun computeResult_discardsColdRequestAndUsesBasePlusHalfRttPlusHalfJitter() {
        // 6 sequential HEAD requests: sample 0 is cold TCP/TLS handshake (240ms), discarded.
        // Remaining 5 warm samples: 30, 40, 50, 60, 70 -> median=50, min=30, max=70, jitter=40.
        val samples = listOf(
            ProbeSample(rttMs = 240L, statusCode = 200),
            ProbeSample(rttMs = 30L, statusCode = 200),
            ProbeSample(rttMs = 40L, statusCode = 200),
            ProbeSample(rttMs = 50L, statusCode = 200),
            ProbeSample(rttMs = 60L, statusCode = 200),
            ProbeSample(rttMs = 70L, statusCode = 200)
        )

        val result = NetworkProbe.computeResult(
            url = "https://shopee.co.id",
            samples = samples,
            totalAttempts = 6,
            baseMs = 450L
        )
        assertNotNull(result)
        result!!
        assertEquals(5, result.warmSampleCount)
        assertEquals(240L, result.coldOutlierRttMs)
        assertEquals(50L, result.warmMedianRttMs)
        assertEquals(30L, result.minRttMs)
        assertEquals(70L, result.maxRttMs)
        assertEquals(40L, result.jitterMs)
        assertEquals(450L, result.baseMs)
        // suggestedLeadMs = 450 + (50 / 2 = 25) + (40 / 2 = 20) = 495 ms
        assertEquals(495L, result.suggestedLeadMs)

        val summary = result.formatSummary()
        assertTrue(summary.contains("Warm RTT: 50 ms med"))
        assertTrue(summary.contains("Jitter: 40 ms"))
        assertTrue(summary.contains("5 warm, cold 240ms"))
        assertTrue(summary.contains("Suggested: 495 ms (450 + 25 + 20)"))
        assertFalse(summary.contains("Skew"))
    }

    @Test
    fun withBaseMs_recomputesSuggestedLeadWithoutReprobing() {
        val samples = listOf(
            ProbeSample(rttMs = 180L, statusCode = 200),
            ProbeSample(rttMs = 40L, statusCode = 200),
            ProbeSample(rttMs = 60L, statusCode = 200)
        )
        val initial = NetworkProbe.computeResult("https://shopee.co.id", samples, 3, baseMs = 450L)!!
        // warm: 40, 60 -> median=50, jitter=20 -> 450 + 25 + 10 = 485
        assertEquals(485L, initial.suggestedLeadMs)

        val updated = initial.withBaseMs(500L)
        assertEquals(500L, updated.baseMs)
        assertEquals(535L, updated.suggestedLeadMs)
    }

    @Test
    fun computeResult_handlesSingleSuccessfulSample() {
        val samples = listOf(ProbeSample(rttMs = 60L, statusCode = 200))
        val result = NetworkProbe.computeResult("https://shopee.co.id", samples, totalAttempts = 6, baseMs = 450L)!!
        assertNull(result.coldOutlierRttMs)
        assertEquals(1, result.warmSampleCount)
        assertEquals(60L, result.warmMedianRttMs)
        assertEquals(0L, result.jitterMs)
        // 450 + 30 + 0 = 480
        assertEquals(480L, result.suggestedLeadMs)
    }

    @Test
    fun matchesWaitText_matchesCaseInsensitiveWithoutRequiringClickable() {
        assertTrue(
            NodeInspector.matchesWaitText(
                nodeText = "Buat Pesanan",
                targetText = "buat pesanan",
                isEnabled = true,
                isVisibleToUser = true
            )
        )
        assertTrue(
            NodeInspector.matchesWaitText(
                nodeText = "  BUAT PESANAN (1)  ",
                targetText = "Buat Pesanan",
                isEnabled = true,
                isVisibleToUser = true
            )
        )
        assertFalse(
            NodeInspector.matchesWaitText(
                nodeText = "Buat Pesanan",
                targetText = "Buat Pesanan",
                isEnabled = false,
                isVisibleToUser = true
            )
        )
        assertFalse(
            NodeInspector.matchesWaitText(
                nodeText = "Buat Pesanan",
                targetText = "Buat Pesanan",
                isEnabled = true,
                isVisibleToUser = false
            )
        )
        assertFalse(
            NodeInspector.matchesWaitText(
                nodeText = "Klaim Voucher",
                targetText = "Buat Pesanan",
                isEnabled = true,
                isVisibleToUser = true
            )
        )
        assertFalse(
            NodeInspector.matchesWaitText(
                nodeText = "Buat Pesanan",
                targetText = "   ",
                isEnabled = true,
                isVisibleToUser = true
            )
        )
    }

    @Test
    fun inspectedNodeInfo_formatIncludesAllRequiredFields() {
        val info = InspectedNodeInfo(
            packageName = "com.shopee.lite.id",
            className = "android.widget.TextView",
            viewIdResourceName = "com.shopee.lite.id:id/btn_order",
            text = "Buat Pesanan",
            contentDescription = null,
            isClickable = false,
            isEnabled = true,
            left = 100,
            top = 1800,
            right = 980,
            bottom = 1920
        )
        val formatted = info.format()
        assertTrue(formatted.contains("packageName: com.shopee.lite.id"))
        assertTrue(formatted.contains("className: android.widget.TextView"))
        assertTrue(formatted.contains("viewIdResourceName: com.shopee.lite.id:id/btn_order"))
        assertTrue(formatted.contains("text: \"Buat Pesanan\""))
        assertTrue(formatted.contains("contentDescription: null"))
        assertTrue(formatted.contains("isClickable: false"))
        assertTrue(formatted.contains("isEnabled: true"))
        assertTrue(formatted.contains("boundsInScreen: [100,1800][980,1920] (880x120)"))
    }

    @Test
    fun parseAndFormatRupiahPrice_handlesShopeeFormatsAndIgnoresDiscounts() {
        assertEquals(52_000L, NodeInspector.parseRupiahPrice("Rp52.000"))
        assertEquals(52_000L, NodeInspector.parseRupiahPrice("  rp 52.000  "))
        assertEquals(0L, NodeInspector.parseRupiahPrice("Rp0"))
        assertEquals(1_250_000L, NodeInspector.parseRupiahPrice("Rp1.250.000"))
        assertNull(NodeInspector.parseRupiahPrice("Hemat Rp10.000"))
        assertNull(NodeInspector.parseRupiahPrice("Total Rp52.000"))
        assertNull(NodeInspector.parseRupiahPrice("Rp..."))
        assertNull(NodeInspector.parseRupiahPrice("Rp"))
        assertNull(NodeInspector.parseRupiahPrice(null))

        assertEquals("Rp0", NodeInspector.formatRupiah(0L))
        assertEquals("Rp52.000", NodeInspector.formatRupiah(52_000L))
        assertEquals("Rp1.250.000", NodeInspector.formatRupiah(1_250_000L))
    }

    @Test
    fun selectBottomBarPrice_filtersByObservedShopeeBoundsAndPicksTallest() {
        val btnBounds = ScreenBounds(left = 845, top = 2602, right = 1145, bottom = 2667)
        val headerPrice = PriceCandidate("Rp99.000", 99_000L, ScreenBounds(504, 1800, 740, 1880))
        val rightSideLabel = PriceCandidate("Rp12.000", 12_000L, ScreenBounds(800, 2626, 950, 2690))
        val smallStrikethrough = PriceCandidate("Rp62.000", 62_000L, ScreenBounds(520, 2560, 700, 2600))
        val boldTotal = PriceCandidate("Rp52.000", 52_000L, ScreenBounds(504, 2626, 740, 2699))

        val selected = NodeInspector.selectBottomBarPrice(
            candidates = listOf(headerPrice, rightSideLabel, smallStrikethrough, boldTotal),
            buttonBounds = btnBounds
        )
        assertNotNull(selected)
        assertEquals(52_000L, selected!!.amount)
        assertEquals("Rp52.000", selected.rawText)
    }

    @Test
    fun containsLoadingKeyword_checksVisibleNodesCaseInsensitive() {
        assertTrue(NodeInspector.containsLoadingKeyword("Memuat...", null, isVisibleToUser = true))
        assertTrue(NodeInspector.containsLoadingKeyword(null, "Sedang memuat data", isVisibleToUser = true))
        assertFalse(NodeInspector.containsLoadingKeyword("Memuat...", null, isVisibleToUser = false))
        assertFalse(NodeInspector.containsLoadingKeyword("Buat Pesanan", null, isVisibleToUser = true))
    }

    @Test
    fun priceWaitTracker_handlesButtonLoadingPriceAndMaxRpAbort() {
        val btnBounds = ScreenBounds(845, 2602, 1145, 2667)
        val price0 = PriceCandidate("Rp0", 0L, ScreenBounds(504, 2626, 740, 2699))
        val price48k = PriceCandidate("Rp48.000", 48_000L, ScreenBounds(504, 2626, 740, 2699))
        val price65k = PriceCandidate("Rp65.000", 65_000L, ScreenBounds(504, 2626, 740, 2699))

        // Wait price ON with Max Rp 50.000
        val tracker = PriceWaitTracker(waitPrice = true, maxPriceRp = 50_000L)

        // 1. No button yet -> WAIT_BUTTON
        assertEquals(
            WaitTextDecision.WAIT_BUTTON,
            tracker.evaluate(CheckoutSnapshot(false, null, false, null), 0L).decision
        )
        // 2. Button visible, loading dialog visible -> WAIT_PRICE
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            tracker.evaluate(CheckoutSnapshot(true, btnBounds, true, price0), 25L).decision
        )
        // 3. Button visible, no loading, price is Rp0 -> WAIT_PRICE
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            tracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price0), 50L).decision
        )
        // 4. First high-price check (65k > 50k) -> WAIT_PRICE
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            tracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price65k), 100L).decision
        )
        // 5. Before 150ms elapses -> still WAIT_PRICE
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            tracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price65k), 220L).decision
        )
        // 6. Voucher finishes applying -> price drops to 48k -> READY (resets high-price count)
        assertEquals(
            WaitTextDecision.READY,
            tracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price48k), 230L).decision
        )

        // Now verify sustained high price aborts after 2 checks >= 150ms apart
        val abortTracker = PriceWaitTracker(waitPrice = true, maxPriceRp = 50_000L)
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            abortTracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price65k), 1_000L).decision
        )
        // Loading resets consecutive count
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            abortTracker.evaluate(CheckoutSnapshot(true, btnBounds, true, price65k), 1_100L).decision
        )
        assertEquals(
            WaitTextDecision.WAIT_PRICE,
            abortTracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price65k), 1_200L).decision
        )
        val aborted = abortTracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price65k), 1_350L)
        assertEquals(WaitTextDecision.ABORT_PRICE_TOO_HIGH, aborted.decision)
        assertEquals(65_000L, aborted.observedPrice)

        // Wait price OFF ignores Rp0 and only checks button + !loading
        val noPriceTracker = PriceWaitTracker(waitPrice = false, maxPriceRp = 50_000L)
        assertEquals(
            WaitTextDecision.WAIT_BUTTON,
            noPriceTracker.evaluate(CheckoutSnapshot(true, btnBounds, true, price0), 0L).decision
        )
        assertEquals(
            WaitTextDecision.READY,
            noPriceTracker.evaluate(CheckoutSnapshot(true, btnBounds, false, price0), 25L).decision
        )
    }

    @Test
    fun claimedTwoScopeDetection_matchesButtonExactAndPopupContains() {
        val box = NodeInspector.createCenteredBox(centerX = 900, centerY = 1200)
        assertEquals(ScreenBounds(720, 1100, 1080, 1300), box)

        val insideButton = ScreenBounds(830, 1160, 970, 1240)
        val intersectingEdgeButton = ScreenBounds(1070, 1160, 1200, 1240)
        val adjacentVoucherBelow = ScreenBounds(830, 1380, 970, 1460)
        val wideParentContainer = ScreenBounds(0, 1000, 1080, 1500)

        assertTrue(NodeInspector.boundsIntersects(insideButton, box))
        assertTrue(NodeInspector.boundsIntersects(intersectingEdgeButton, box))
        assertTrue(NodeInspector.boundsIntersects(wideParentContainer, box))
        assertFalse(NodeInspector.boundsIntersects(adjacentVoucherBelow, box))

        val buttonKeywords = ClickSchedule.parseClaimedKeywords(SplitConfig.DEFAULT_T1_CLAIMED_KEYWORDS)
        assertTrue(NodeInspector.matchesClaimedButtonKeyword("Pakai", null, isVisibleToUser = true, keywords = buttonKeywords))
        assertTrue(NodeInspector.matchesClaimedButtonKeyword("Pakai\nNanti", null, isVisibleToUser = true, keywords = buttonKeywords))
        assertTrue(NodeInspector.matchesClaimedButtonKeyword(null, "  sudah   diklaim ", isVisibleToUser = true, keywords = buttonKeywords))
        assertTrue(NodeInspector.matchesClaimedButtonKeyword("TERKLAIM", null, isVisibleToUser = true, keywords = buttonKeywords))
        assertFalse(NodeInspector.matchesClaimedButtonKeyword("Pakai Voucher Gratis Ongkir", null, isVisibleToUser = true, keywords = buttonKeywords))
        assertFalse(NodeInspector.matchesClaimedButtonKeyword("Klaim", null, isVisibleToUser = true, keywords = buttonKeywords))
        assertFalse(NodeInspector.matchesClaimedButtonKeyword("Pakai", null, isVisibleToUser = false, keywords = buttonKeywords))
        assertFalse(NodeInspector.matchesClaimedButtonKeyword("Pakai", null, isVisibleToUser = true, keywords = emptyList()))

        val popupKeywords = ClickSchedule.parseClaimedKeywords(SplitConfig.DEFAULT_T1_POPUP_KEYWORDS)
        assertTrue(NodeInspector.matchesClaimedPopupKeyword("Voucher Berhasil\nDiklaim!", null, isVisibleToUser = true, keywords = popupKeywords))
        assertTrue(NodeInspector.matchesClaimedPopupKeyword(null, "sudah diklaim", isVisibleToUser = true, keywords = popupKeywords))
        assertFalse(NodeInspector.matchesClaimedPopupKeyword("Pakai Voucher", null, isVisibleToUser = true, keywords = popupKeywords))
        assertFalse(NodeInspector.matchesClaimedPopupKeyword("Berhasil Diklaim", null, isVisibleToUser = false, keywords = popupKeywords))
        assertFalse(NodeInspector.matchesClaimedPopupKeyword("Berhasil Diklaim", null, isVisibleToUser = true, keywords = emptyList()))

        val toasts = listOf(
            "Berhasil Diklaim" to 999L,
            "Klaim gagal" to 1_050L
        )
        assertFalse(NodeInspector.matchesClaimedToastSince(toasts, minElapsedMs = 1_000L, keywords = popupKeywords))
        val freshToasts = toasts + ("Voucher Berhasil Diklaim" to 1_200L)
        assertTrue(NodeInspector.matchesClaimedToastSince(freshToasts, minElapsedMs = 1_000L, keywords = popupKeywords))

        assertTrue(NodeInspector.isPermissionControllerPackage("com.google.android.permissioncontroller"))
        assertTrue(NodeInspector.isPermissionControllerPackage("com.android.permissioncontroller"))
        assertFalse(NodeInspector.isPermissionControllerPackage("com.shopee.id"))
        assertFalse(NodeInspector.isPermissionControllerPackage(null))
    }
}
