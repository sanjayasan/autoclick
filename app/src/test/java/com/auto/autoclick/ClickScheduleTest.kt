package com.auto.autoclick

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClickScheduleTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    @Test
    fun parseTargetTime_acceptsSupportedFormats() {
        assertEquals(
            LocalTime.of(9, 5, 3, 250_000_000),
            ClickSchedule.parseTargetTime("09:05:03.250")
        )
        assertEquals(
            LocalTime.of(9, 5, 3, 500_000_000),
            ClickSchedule.parseTargetTime("9:05:03.5")
        )
        assertEquals(
            LocalTime.of(9, 5, 3, 50_000_000),
            ClickSchedule.parseTargetTime("09:05:03.05")
        )
        assertEquals(
            LocalTime.of(23, 59, 59, 0),
            ClickSchedule.parseTargetTime("  23:59:59  ")
        )
        assertEquals(
            LocalTime.of(0, 0, 0, 0),
            ClickSchedule.parseTargetTime("00:00")
        )
    }

    @Test
    fun parseTargetTime_rejectsInvalidFormats() {
        assertNull(ClickSchedule.parseTargetTime(""))
        assertNull(ClickSchedule.parseTargetTime("24:00:00.000"))
        assertNull(ClickSchedule.parseTargetTime("12:60:00.000"))
        assertNull(ClickSchedule.parseTargetTime("12:00:60.000"))
        assertNull(ClickSchedule.parseTargetTime("12:00:00.1234"))
        assertNull(ClickSchedule.parseTargetTime("abc"))
    }

    @Test
    fun resolveTargetEpochMs_keepsTodayWhenInFuture() {
        val nowMs = Instant.parse("2026-12-29T10:00:00.000Z").toEpochMilli()
        val resolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = LocalTime.of(10, 0, 0, 1_000_000),
            nowInternetEpochMs = nowMs,
            zoneId = utc
        )
        assertFalse(resolved.isNextDay)
        assertEquals(nowMs + 1L, resolved.targetEpochMs)
        assertEquals("10:00:00.001", resolved.formattedTarget)
        assertTrue(resolved.zoneLabel.isNotBlank())
    }

    @Test
    fun resolveTargetEpochMs_rollsToNextDayWhenPassedOrEqual() {
        val nowMs = Instant.parse("2026-12-29T10:00:00.000Z").toEpochMilli()

        val equalResolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = LocalTime.of(10, 0, 0, 0),
            nowInternetEpochMs = nowMs,
            zoneId = utc
        )
        assertTrue(equalResolved.isNextDay)
        assertEquals(Instant.parse("2026-12-30T10:00:00.000Z").toEpochMilli(), equalResolved.targetEpochMs)

        val passedResolved = ClickSchedule.resolveTargetEpochMs(
            targetTime = LocalTime.of(9, 59, 59, 999_000_000),
            nowInternetEpochMs = nowMs,
            zoneId = utc
        )
        assertTrue(passedResolved.isNextDay)
        assertEquals(Instant.parse("2026-12-30T09:59:59.999Z").toEpochMilli(), passedResolved.targetEpochMs)
    }

    @Test
    fun computeSafeStrokeDurationMs_capsBelowInterval() {
        assertEquals(5L, ClickSchedule.computeSafeStrokeDurationMs(10L))
        assertEquals(15L, ClickSchedule.computeSafeStrokeDurationMs(30L))
        assertEquals(25L, ClickSchedule.computeSafeStrokeDurationMs(50L))
        assertEquals(35L, ClickSchedule.computeSafeStrokeDurationMs(100L))
        assertEquals(35L, ClickSchedule.computeSafeStrokeDurationMs(1_000L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeSafeStrokeDurationMs_rejectsTooSmallInterval() {
        ClickSchedule.computeSafeStrokeDurationMs(5L)
    }

    @Test
    fun parseIntervalAndDuration_validateBounds() {
        assertNull(ClickSchedule.parseIntervalMs("0"))
        assertNull(ClickSchedule.parseIntervalMs("9"))
        assertEquals(10L, ClickSchedule.parseIntervalMs("10"))
        assertEquals(250L, ClickSchedule.parseIntervalMs("250"))

        assertNull(ClickSchedule.parseDurationMs("0"))
        assertNull(ClickSchedule.parseDurationMs("-5"))
        assertEquals(1L, ClickSchedule.parseDurationMs("1"))
        assertEquals(5_000L, ClickSchedule.parseDurationMs("5000"))
    }

    @Test
    fun suggestDefaultTargetTime_formatsNextMinute() {
        val nowMs = Instant.parse("2026-12-29T10:15:42.345Z").toEpochMilli()
        val suggested = ClickSchedule.suggestDefaultTargetTime(nowMs, utc)
        assertEquals("10:16:00.000", suggested)
        assertNotNull(ClickSchedule.parseTargetTime(suggested))

        val parts = ClickSchedule.suggestDefaultTargetTimeParts(nowMs, utc)
        assertEquals(TargetTimeParts("10", "16", "00", "000"), parts)
    }

    @Test
    fun parseTargetTimeParts_parsesSeparateNumericFields() {
        assertEquals(
            LocalTime.of(9, 5, 3, 250_000_000),
            ClickSchedule.parseTargetTimeParts("09", "05", "03", "250")
        )
        assertEquals(
            LocalTime.of(9, 5, 0, 5_000_000),
            ClickSchedule.parseTargetTimeParts("9", "5", "", "5")
        )
        assertEquals(
            LocalTime.of(14, 30, 0, 0),
            ClickSchedule.parseTargetTimeParts("14", "30", "", "")
        )
        assertNull(ClickSchedule.parseTargetTimeParts("", "30", "00", "000"))
        assertNull(ClickSchedule.parseTargetTimeParts("14", "", "00", "000"))
        assertNull(ClickSchedule.parseTargetTimeParts("24", "00", "00", "000"))
        assertNull(ClickSchedule.parseTargetTimeParts("12", "60", "00", "000"))
        assertNull(ClickSchedule.parseTargetTimeParts("12", "00", "60", "000"))
        assertNull(ClickSchedule.parseTargetTimeParts("12", "00", "00", "1000"))
        assertNull(ClickSchedule.parseTargetTimeParts("ab", "00", "00", "000"))
    }

    @Test
    fun formatClockAndOffset_matchExpectedDisplay() {
        val epochMs = Instant.parse("2026-12-29T03:04:05.067Z").toEpochMilli()
        assertEquals("03:04:05.067", ClickSchedule.formatClockTime(epochMs, utc))
        assertEquals("+42 ms", ClickSchedule.formatOffsetMs(42L))
        assertEquals("-15 ms", ClickSchedule.formatOffsetMs(-15L))
        assertEquals("00:05.3", ClickSchedule.formatCountdown(5_320L))
        assertEquals("01:02:03", ClickSchedule.formatCountdown(3_723_000L))
    }

    @Test
    fun subtractLeadTime_andToTargetTimeParts_wrapAcrossMidnight() {
        val normal = ClickSchedule.subtractLeadTime(LocalTime.of(12, 0, 0, 0), 195L)
        assertEquals(TargetTimeParts("11", "59", "59", "805"), ClickSchedule.toTargetTimeParts(normal))
        assertEquals("11:59:59.805", ClickSchedule.formatLocalTime(normal))

        val wrapped = ClickSchedule.subtractLeadTime(LocalTime.of(0, 0, 0, 100_000_000), 250L)
        assertEquals(TargetTimeParts("23", "59", "59", "850"), ClickSchedule.toTargetTimeParts(wrapped))
    }

    @Test
    fun parseSplitBounds_validateTapCountAndDelays() {
        assertEquals(1, ClickSchedule.parseT1TapCount("1"))
        assertEquals(5, ClickSchedule.parseT1TapCount("5"))
        assertEquals(15, ClickSchedule.parseT1TapCount("15"))
        assertNull(ClickSchedule.parseT1TapCount("0"))
        assertNull(ClickSchedule.parseT1TapCount("16"))
        assertNull(ClickSchedule.parseT1TapCount("x"))

        assertEquals(100L, ClickSchedule.parseBoundedLong("100", 0L, 30_000L))
        assertEquals(350L, ClickSchedule.parseBoundedLong("350", 0L, 30_000L))
        assertEquals(0L, ClickSchedule.parseBoundedLong("0", 0L, 30_000L))
        assertNull(ClickSchedule.parseBoundedLong("-5", 0L, 30_000L))
        assertNull(ClickSchedule.parseBoundedLong("30001", 0L, 30_000L))

        val defaults = SplitConfig()
        assertEquals(T1Mode.UNTIL_CLAIMED, defaults.t1Mode)
        assertEquals(5, defaults.t1TapCount)
        assertEquals(180L, defaults.t1IntervalMs)
        assertEquals(100L, SplitConfig.MIN_T1_INTERVAL_MS)
        assertEquals(5_000L, defaults.t1MaxMs)
        assertEquals("Pakai,Pakai Nanti,Diklaim,Sudah Diklaim,Terklaim", defaults.t1ClaimedKeywords)
        assertEquals("Berhasil Diklaim,Sudah Diklaim,Terklaim", defaults.t1PopupKeywords)
        assertFalse(defaults.t1T2OnTimeout)
        assertTrue(defaults.t1TriggerOnPageChange)
        assertFalse(defaults.t1PauseWhileClaiming)
        assertEquals(250, SplitConfig.T1_CLAIM_BOX_HALF_WIDTH_PX)
        assertEquals(120, SplitConfig.T1_CLAIM_BOX_HALF_HEIGHT_PX)
        assertEquals(50L, defaults.postDetectDelayMs)
        assertTrue(defaults.waitPrice)
        assertNull(defaults.maxPriceRp)
        assertNull(
            ClickSchedule.parseBoundedLong(
                "99",
                SplitConfig.MIN_T1_INTERVAL_MS,
                SplitConfig.MAX_T1_INTERVAL_MS
            )
        )
        assertEquals(
            100L,
            ClickSchedule.parseBoundedLong(
                "100",
                SplitConfig.MIN_T1_INTERVAL_MS,
                SplitConfig.MAX_T1_INTERVAL_MS
            )
        )
        assertNull(
            ClickSchedule.parseBoundedLong(
                "0",
                SplitConfig.MIN_MAX_PRICE_RP,
                SplitConfig.MAX_MAX_PRICE_RP
            )
        )
        assertEquals(
            52_000L,
            ClickSchedule.parseBoundedLong(
                "52000",
                SplitConfig.MIN_MAX_PRICE_RP,
                SplitConfig.MAX_MAX_PRICE_RP
            )
        )
    }

    @Test
    fun parseClaimedKeywords_trimsFiltersAndDeduplicatesCaseInsensitively() {
        assertEquals(
            listOf("Pakai", "Pakai Nanti", "Diklaim", "Sudah Diklaim", "Terklaim"),
            ClickSchedule.parseClaimedKeywords("Pakai, Pakai\n Nanti , Diklaim , Sudah  Diklaim, Terklaim, pakai, , ")
        )
        assertEquals("Pakai Nanti", ClickSchedule.normalizeClaimedText("  Pakai\n  Nanti\t "))
        assertEquals(emptyList<String>(), ClickSchedule.parseClaimedKeywords("  , , "))
    }
}
