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
}
