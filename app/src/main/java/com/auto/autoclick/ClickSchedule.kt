package com.auto.autoclick

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ClickMode {
    SINGLE,
    REPEAT
}

enum class T1Mode {
    UNTIL_CLAIMED,
    FIXED_COUNT
}

enum class T2ToT3Mode {
    WAIT_TEXT,
    FIXED_DELAY
}

enum class SplitStage {
    NONE,
    ARMED,
    T1,
    T1_FAIL,
    T1_PERM,
    HANDOFF,
    T2,
    WAITING_T3,
    WAITING_PRICE,
    DONE,
    ABORTED,
    TIMED_OUT
}

data class SplitConfig(
    val t1Mode: T1Mode = DEFAULT_T1_MODE,
    val t1TapCount: Int = DEFAULT_T1_TAP_COUNT,
    val t1IntervalMs: Long = DEFAULT_T1_INTERVAL_MS,
    val t1MaxMs: Long = DEFAULT_T1_MAX_MS,
    val t1ClaimedKeywords: String = DEFAULT_T1_CLAIMED_KEYWORDS,
    val t1PopupKeywords: String = DEFAULT_T1_POPUP_KEYWORDS,
    val t1T2OnTimeout: Boolean = DEFAULT_T1_T2_ON_TIMEOUT,
    val t1TriggerOnPageChange: Boolean = DEFAULT_T1_TRIGGER_ON_PAGE_CHANGE,
    val t1PauseWhileClaiming: Boolean = DEFAULT_T1_PAUSE_WHILE_CLAIMING,
    val handoffDelayMs: Long = DEFAULT_HANDOFF_DELAY_MS,
    val t2ToT3Mode: T2ToT3Mode = T2ToT3Mode.WAIT_TEXT,
    val waitText: String = DEFAULT_WAIT_TEXT,
    val waitPrice: Boolean = DEFAULT_WAIT_PRICE,
    val maxPriceRp: Long? = null,
    val postDetectDelayMs: Long = DEFAULT_POST_DETECT_DELAY_MS,
    val waitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    val fixedDelayMs: Long = DEFAULT_FIXED_DELAY_MS
) {
    companion object {
        val DEFAULT_T1_MODE = T1Mode.UNTIL_CLAIMED
        const val MIN_T1_TAP_COUNT = 1
        const val MAX_T1_TAP_COUNT = 15
        const val DEFAULT_T1_TAP_COUNT = 5
        const val MIN_T1_INTERVAL_MS = 100L
        const val MAX_T1_INTERVAL_MS = 5_000L
        const val DEFAULT_T1_INTERVAL_MS = 180L
        const val MIN_T1_MAX_MS = 200L
        const val MAX_T1_MAX_MS = 60_000L
        const val DEFAULT_T1_MAX_MS = 5_000L
        const val DEFAULT_T1_CLAIMED_KEYWORDS = "Pakai,Pakai Nanti,Diklaim,Sudah Diklaim,Terklaim"
        const val DEFAULT_T1_POPUP_KEYWORDS = "Berhasil Diklaim,Sudah Diklaim,Terklaim"
        const val DEFAULT_T1_T2_ON_TIMEOUT = false
        const val DEFAULT_T1_TRIGGER_ON_PAGE_CHANGE = true
        const val DEFAULT_T1_PAUSE_WHILE_CLAIMING = false
        const val T1_CLAIM_BOX_HALF_WIDTH_PX = 250
        const val T1_CLAIM_BOX_HALF_HEIGHT_PX = 120
        const val MIN_HANDOFF_DELAY_MS = 0L
        const val MAX_HANDOFF_DELAY_MS = 30_000L
        const val DEFAULT_HANDOFF_DELAY_MS = 350L
        const val DEFAULT_WAIT_TEXT = "Buat Pesanan"
        const val DEFAULT_WAIT_PRICE = true
        const val MIN_MAX_PRICE_RP = 1L
        const val MAX_MAX_PRICE_RP = 999_999_999_999L
        const val MIN_POST_DETECT_DELAY_MS = 0L
        const val MAX_POST_DETECT_DELAY_MS = 10_000L
        const val DEFAULT_POST_DETECT_DELAY_MS = 50L
        const val MIN_WAIT_TIMEOUT_MS = 100L
        const val MAX_WAIT_TIMEOUT_MS = 60_000L
        const val DEFAULT_WAIT_TIMEOUT_MS = 5_000L
        const val MIN_FIXED_DELAY_MS = 0L
        const val MAX_FIXED_DELAY_MS = 60_000L
        const val DEFAULT_FIXED_DELAY_MS = 1_000L
    }
}

data class ResolvedTarget(
    val targetEpochMs: Long,
    val isNextDay: Boolean,
    val localDate: LocalDate,
    val localTime: LocalTime,
    val formattedTarget: String,
    val zoneLabel: String
)

data class TargetTimeParts(
    val hour: String,
    val minute: String,
    val second: String,
    val millis: String
)

object ClickSchedule {
    const val MIN_INTERVAL_MS = 10L
    const val MAX_INTERVAL_MS = 3_600_000L
    const val MIN_DURATION_MS = 1L
    const val MAX_DURATION_MS = 86_400_000L
    const val MIN_STROKE_DURATION_MS = 1L
    const val MAX_STROKE_DURATION_MS = 35L
    const val SINGLE_TAP_STROKE_DURATION_MS = 35L
    const val DEFAULT_INTERVAL_MS = 100L
    const val DEFAULT_DURATION_MS = 5_000L
    const val BUSY_WAIT_WINDOW_MS = 25L
    const val PRE_SNAPSHOT_LEAD_MS = 250L
    const val PRE_SNAPSHOT_MIN_REMAINING_MS = 300L

    private val CLOCK_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)

    private val ZONE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("zzz", Locale.getDefault())

    private val TARGET_TIME_REGEX =
        Regex("^(\\d{1,2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,3}))?)?$")

    private val WHITESPACE_REGEX = Regex("\\s+")

    fun formatClockTime(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        return Instant.ofEpochMilli(epochMs).atZone(zoneId).format(CLOCK_FORMATTER)
    }

    fun formatZoneAbbreviation(
        zoneId: ZoneId = ZoneId.systemDefault(),
        epochMs: Long = 0L
    ): String {
        val instant = Instant.ofEpochMilli(epochMs)
        return ZonedDateTime.ofInstant(instant, zoneId).format(ZONE_FORMATTER)
    }

    /**
     * Parses `HH:mm:ss.SSS` (also accepts `HH:mm:ss`, `HH:mm:ss.S`, `HH:mm:ss.SS`, or `HH:mm`).
     * Returns null if malformed or out of range.
     */
    fun parseTargetTime(raw: String): LocalTime? {
        val trimmed = raw.trim()
        val match = TARGET_TIME_REGEX.matchEntire(trimmed) ?: return null

        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        val second = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val fractionRaw = match.groupValues[4]
        val millis = if (fractionRaw.isEmpty()) {
            0
        } else {
            fractionRaw.padEnd(3, '0').toIntOrNull() ?: return null
        }

        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59 || millis !in 0..999) {
            return null
        }

        return LocalTime.of(hour, minute, second, millis * 1_000_000)
    }

    /**
     * Parses separate numeric `HH`, `mm`, `ss`, and `SSS` fields into a [LocalTime].
     * Empty `ss` or `SSS` defaults to `0`; `HH` and `mm` are required.
     */
    fun parseTargetTimeParts(
        hourRaw: String,
        minuteRaw: String,
        secondRaw: String,
        millisRaw: String
    ): LocalTime? {
        val hourStr = hourRaw.trim()
        val minuteStr = minuteRaw.trim()
        if (hourStr.isEmpty() || minuteStr.isEmpty()) return null

        val secondStr = secondRaw.trim().ifEmpty { "0" }
        val millisStr = millisRaw.trim().ifEmpty { "0" }

        val hour = hourStr.toIntOrNull() ?: return null
        val minute = minuteStr.toIntOrNull() ?: return null
        val second = secondStr.toIntOrNull() ?: return null
        val millis = millisStr.toIntOrNull() ?: return null

        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59 || millis !in 0..999) {
            return null
        }

        return LocalTime.of(hour, minute, second, millis * 1_000_000)
    }

    /**
     * Resolves [targetTime] relative to [nowInternetEpochMs] in [zoneId].
     * If the target time today has already passed (or equals now), rolls forward to tomorrow.
     */
    fun resolveTargetEpochMs(
        targetTime: LocalTime,
        nowInternetEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ResolvedTarget {
        val nowZdt = Instant.ofEpochMilli(nowInternetEpochMs).atZone(zoneId)
        val todayZdt = nowZdt.toLocalDate().atTime(targetTime).atZone(zoneId)
        val isNextDay = todayZdt.toInstant().toEpochMilli() <= nowInternetEpochMs
        val targetZdt = if (isNextDay) {
            nowZdt.toLocalDate().plusDays(1).atTime(targetTime).atZone(zoneId)
        } else {
            todayZdt
        }
        val targetEpochMs = targetZdt.toInstant().toEpochMilli()
        return ResolvedTarget(
            targetEpochMs = targetEpochMs,
            isNextDay = isNextDay,
            localDate = targetZdt.toLocalDate(),
            localTime = targetTime,
            formattedTarget = targetTime.format(CLOCK_FORMATTER),
            zoneLabel = formatZoneAbbreviation(zoneId, targetEpochMs)
        )
    }

    /**
     * Suggests the next whole minute at least ~60s ahead of [nowInternetEpochMs],
     * formatted as `HH:mm:ss.SSS` in [zoneId].
     */
    fun suggestDefaultTargetTime(
        nowInternetEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        val suggestedZdt = Instant.ofEpochMilli(nowInternetEpochMs + 60_000L)
            .atZone(zoneId)
            .withSecond(0)
            .withNano(0)
        return suggestedZdt.toLocalTime().format(CLOCK_FORMATTER)
    }

    fun suggestDefaultTargetTimeParts(
        nowInternetEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): TargetTimeParts {
        val suggestedTime = Instant.ofEpochMilli(nowInternetEpochMs + 60_000L)
            .atZone(zoneId)
            .withSecond(0)
            .withNano(0)
            .toLocalTime()
        return toTargetTimeParts(suggestedTime)
    }

    fun toTargetTimeParts(time: LocalTime): TargetTimeParts {
        return TargetTimeParts(
            hour = String.format(Locale.US, "%02d", time.hour),
            minute = String.format(Locale.US, "%02d", time.minute),
            second = String.format(Locale.US, "%02d", time.second),
            millis = String.format(Locale.US, "%03d", time.nano / 1_000_000)
        )
    }

    fun formatLocalTime(time: LocalTime): String {
        return time.format(CLOCK_FORMATTER)
    }

    /**
     * Subtracts [leadMs] from [baseTime], wrapping cleanly across midnight.
     */
    fun subtractLeadTime(baseTime: LocalTime, leadMs: Long): LocalTime {
        val clampedLeadMs = leadMs.coerceAtLeast(0L)
        return baseTime.minusNanos(clampedLeadMs * 1_000_000L)
    }

    fun parseIntervalMs(raw: String): Long? {
        val value = raw.trim().toLongOrNull() ?: return null
        return value.takeIf { it in MIN_INTERVAL_MS..MAX_INTERVAL_MS }
    }

    fun parseDurationMs(raw: String): Long? {
        val value = raw.trim().toLongOrNull() ?: return null
        return value.takeIf { it in MIN_DURATION_MS..MAX_DURATION_MS }
    }

    fun parseT1TapCount(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in SplitConfig.MIN_T1_TAP_COUNT..SplitConfig.MAX_T1_TAP_COUNT }
    }

    /**
     * Collapses consecutive whitespace (including newlines/tabs) into single spaces and trims.
     */
    fun normalizeClaimedText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw.replace(WHITESPACE_REGEX, " ").trim()
    }

    /**
     * Parses a comma-separated list of claimed voucher keywords (whitespace-normalized,
     * non-empty, deduplicated case-insensitively while preserving order).
     */
    fun parseClaimedKeywords(raw: String): List<String> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (part in raw.split(',')) {
            val normalized = normalizeClaimedText(part)
            if (normalized.isEmpty()) continue
            val lower = normalized.lowercase(Locale.ROOT)
            if (seen.add(lower)) {
                result.add(normalized)
            }
        }
        return result
    }

    fun parseBoundedLong(raw: String, min: Long, max: Long): Long? {
        val value = raw.trim().toLongOrNull() ?: return null
        return value.takeIf { it in min..max }
    }

    /**
     * Caps gesture stroke duration safely below [intervalMs] so consecutive taps
     * leave headroom and do not overlap in Android's gesture dispatcher.
     */
    fun computeSafeStrokeDurationMs(intervalMs: Long): Long {
        require(intervalMs >= MIN_INTERVAL_MS) { "intervalMs must be >= $MIN_INTERVAL_MS" }
        return (intervalMs / 2L).coerceIn(MIN_STROKE_DURATION_MS, MAX_STROKE_DURATION_MS)
    }

    fun formatCountdown(remainingMs: Long): String {
        val clamped = remainingMs.coerceAtLeast(0L)
        val totalSeconds = clamped / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        val millis = clamped % 1_000L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d.%01d", minutes, seconds, millis / 100L)
        }
    }

    fun formatOffsetMs(offsetMs: Long): String {
        return if (offsetMs >= 0L) "+${offsetMs} ms" else "${offsetMs} ms"
    }
}
