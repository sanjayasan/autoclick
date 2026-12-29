package com.auto.autoclick

import java.time.Instant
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
    fun parseHttpDateMs_parsesRfc1123Header() {
        val expected = Instant.parse("2026-12-29T12:00:05Z").toEpochMilli()
        assertEquals(expected, NetworkProbe.parseHttpDateMs("Tue, 29 Dec 2026 12:00:05 GMT"))
        assertNull(NetworkProbe.parseHttpDateMs(null))
        assertNull(NetworkProbe.parseHttpDateMs("not-a-date"))
    }

    @Test
    fun computeResult_dropsColdStartOutlierAndComputesLeadTime() {
        val baseSec = 1_767_000_000_000L
        // Sample 0 is cold-start handshake outlier (240ms).
        // Warm samples: 30, 40, 50, 60 -> median=45, min=30, max=60, jitter=30.
        // All samples share same whole second -> approx +-500ms.
        val samples = listOf(
            ProbeSample(rttMs = 240L, statusCode = 200, serverDateEpochMs = baseSec, ntpTimeAtMidMs = baseSec + 400L),
            ProbeSample(rttMs = 30L, statusCode = 200, serverDateEpochMs = baseSec, ntpTimeAtMidMs = baseSec + 410L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = baseSec, ntpTimeAtMidMs = baseSec + 420L),
            ProbeSample(rttMs = 50L, statusCode = 200, serverDateEpochMs = baseSec, ntpTimeAtMidMs = baseSec + 430L),
            ProbeSample(rttMs = 60L, statusCode = 200, serverDateEpochMs = baseSec, ntpTimeAtMidMs = baseSec + 440L)
        )

        val result = NetworkProbe.computeResult("https://shopee.co.id", samples, totalAttempts = 5)
        assertNotNull(result)
        result!!
        assertEquals(4, result.warmSampleCount)
        assertEquals(240L, result.coldOutlierRttMs)
        assertEquals(45L, result.medianRttMs)
        assertEquals(30L, result.jitterMs)
        assertTrue(result.isSkewApprox)
        assertEquals(500L, result.skewUncertaintyMs)
        // center diffs: (baseSec+500) - (baseSec+400..440) = 100, 90, 80, 70, 60 -> median = 80ms
        assertEquals(80L, result.skewMs)
        // lead = 50 + (45/2=22) + 80 + (30/2=15) = 167ms
        assertEquals(167L, result.leadTimeMs)
        assertTrue(result.formatSummary().contains("approx ±500ms"))
    }

    @Test
    fun computeResult_narrowsSkewAcrossSecondBoundary() {
        val sec0 = 1_767_000_000_000L
        val sec1 = sec0 + 1_000L
        // True server skew is +100ms ahead of NTP.
        val samples = listOf(
            ProbeSample(rttMs = 120L, statusCode = 200, serverDateEpochMs = sec0, ntpTimeAtMidMs = sec0 + 800L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = sec0, ntpTimeAtMidMs = sec0 + 860L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = sec1, ntpTimeAtMidMs = sec0 + 920L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = sec1, ntpTimeAtMidMs = sec0 + 980L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = sec1, ntpTimeAtMidMs = sec0 + 1_040L)
        )

        val result = NetworkProbe.computeResult("https://shopee.co.id", samples, totalAttempts = 5)
        assertNotNull(result)
        result!!
        assertFalse(result.isSkewApprox)
        // Intersection: low = max(1000 - 920 = 80), high = min(1000 - 860 = 140) -> mid 110, uncertainty 30
        assertEquals(110L, result.skewMs)
        assertEquals(30L, result.skewUncertaintyMs)
        // lead = 50 + 20 + 110 + 0 = 180
        assertEquals(180L, result.leadTimeMs)
    }

    @Test
    fun computeResult_clampsNegativeSkewAndHandlesMissingNtp() {
        val sec0 = 1_767_000_000_000L
        val negativeSkewSamples = listOf(
            ProbeSample(rttMs = 100L, statusCode = 200, serverDateEpochMs = sec0, ntpTimeAtMidMs = sec0 + 700L),
            ProbeSample(rttMs = 40L, statusCode = 200, serverDateEpochMs = sec0, ntpTimeAtMidMs = sec0 + 720L)
        )
        val negResult = NetworkProbe.computeResult("https://shopee.co.id", negativeSkewSamples, 2)!!
        assertTrue(negResult.skewMs!! < 0L)
        // Lead ignores negative skew: 50 + (40/2) + 0 + 0 = 70
        assertEquals(70L, negResult.leadTimeMs)

        val noNtpSamples = listOf(
            ProbeSample(rttMs = 50L, statusCode = 200, serverDateEpochMs = sec0, ntpTimeAtMidMs = null)
        )
        val noNtpResult = NetworkProbe.computeResult("https://shopee.co.id", noNtpSamples, 1)!!
        assertNull(noNtpResult.skewMs)
        assertNull(noNtpResult.coldOutlierRttMs)
        assertEquals(75L, noNtpResult.leadTimeMs)
        assertTrue(noNtpResult.formatSummary().contains("unavailable"))
    }

    @Test
    fun inspectedNodeInfo_formatIncludesAllRequiredFields() {
        val info = InspectedNodeInfo(
            packageName = "com.shopee.id",
            className = "android.widget.Button",
            viewIdResourceName = "com.shopee.id:id/btn_buy",
            text = "Beli Sekarang",
            contentDescription = null,
            isClickable = true,
            isEnabled = true,
            left = 100,
            top = 1800,
            right = 980,
            bottom = 1920
        )
        val formatted = info.format()
        assertTrue(formatted.contains("packageName: com.shopee.id"))
        assertTrue(formatted.contains("className: android.widget.Button"))
        assertTrue(formatted.contains("viewIdResourceName: com.shopee.id:id/btn_buy"))
        assertTrue(formatted.contains("text: \"Beli Sekarang\""))
        assertTrue(formatted.contains("contentDescription: null"))
        assertTrue(formatted.contains("isClickable: true"))
        assertTrue(formatted.contains("isEnabled: true"))
        assertTrue(formatted.contains("boundsInScreen: [100,1800][980,1920] (880x120)"))
    }
}
