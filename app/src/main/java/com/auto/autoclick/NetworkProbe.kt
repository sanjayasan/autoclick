package com.auto.autoclick

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ProbeSample(
    val rttMs: Long,
    val statusCode: Int,
    val serverDateEpochMs: Long?,
    val ntpTimeAtMidMs: Long?
)

data class NetworkProbeResult(
    val url: String,
    val totalAttempts: Int,
    val successfulSamples: Int,
    val warmSampleCount: Int,
    val coldOutlierRttMs: Long?,
    val medianRttMs: Long,
    val minRttMs: Long,
    val maxRttMs: Long,
    val jitterMs: Long,
    val skewMs: Long?,
    val skewUncertaintyMs: Long?,
    val isSkewApprox: Boolean,
    val localOverheadMs: Long,
    val leadTimeMs: Long
) {
    fun formatSummary(): String {
        val rttLine = buildString {
            append("RTT: $medianRttMs ms med · Jitter: $jitterMs ms")
            if (coldOutlierRttMs != null) {
                append(" ($warmSampleCount warm, cold ${coldOutlierRttMs}ms)")
            } else {
                append(" ($warmSampleCount/$totalAttempts ok)")
            }
        }

        val skewLine = if (skewMs != null) {
            val signed = ClickSchedule.formatOffsetMs(skewMs)
            if (isSkewApprox) {
                "Skew: $signed (approx ±500ms)"
            } else {
                val uncertainty = skewUncertaintyMs ?: 0L
                "Skew: $signed (±${uncertainty}ms)"
            }
        } else {
            "Skew: unavailable (sync NTP)"
        }

        val halfRtt = medianRttMs / 2L
        val positiveSkew = (skewMs ?: 0L).coerceAtLeast(0L)
        val halfJitter = jitterMs / 2L
        val leadLine = "Lead: $leadTimeMs ms ($localOverheadMs + $halfRtt + $positiveSkew + $halfJitter)"

        return "$rttLine\n$skewLine\n$leadLine"
    }
}

class NetworkProbe(
    private val sampleCount: Int = DEFAULT_SAMPLE_COUNT,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val localOverheadMs: Long = DEFAULT_LOCAL_OVERHEAD_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime
) {
    init {
        require(sampleCount > 0) { "sampleCount must be positive" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(localOverheadMs >= 0L) { "localOverheadMs must be non-negative" }
    }

    suspend fun probe(
        rawUrl: String,
        ntpTimeProvider: () -> Long?
    ): Result<NetworkProbeResult> = withContext(ioDispatcher) {
        val normalizedUrl = normalizeUrl(rawUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid http(s) URL."))

        val samples = ArrayList<ProbeSample>(sampleCount)
        var lastError: Throwable? = null

        repeat(sampleCount) {
            coroutineContext.ensureActive()
            try {
                samples.add(executeHeadRequest(normalizedUrl, ntpTimeProvider))
            } catch (e: IOException) {
                lastError = e
            } catch (e: SecurityException) {
                lastError = e
            }
        }

        val result = computeResult(
            url = normalizedUrl,
            samples = samples,
            totalAttempts = sampleCount,
            localOverheadMs = localOverheadMs
        )
        if (result != null) {
            Result.success(result)
        } else {
            Result.failure(lastError ?: IOException("All probe requests failed."))
        }
    }

    private fun executeHeadRequest(
        targetUrl: String,
        ntpTimeProvider: () -> Long?
    ): ProbeSample {
        val connection = (URL(targetUrl).openConnection() as? HttpURLConnection)
            ?: throw IOException("Unsupported URL protocol.")

        connection.requestMethod = "HEAD"
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.setRequestProperty("Cache-Control", "no-cache")
        connection.setRequestProperty("Connection", "keep-alive")
        connection.setRequestProperty("User-Agent", USER_AGENT)

        val startElapsedMs = elapsedRealtimeMs()
        val statusCode = connection.responseCode
        val endElapsedMs = elapsedRealtimeMs()
        val rttMs = (endElapsedMs - startElapsedMs).coerceAtLeast(0L)

        val dateHeader = connection.getHeaderField("Date")
        val serverDateEpochMs = parseHttpDateMs(dateHeader)
        val ntpAtEndMs = ntpTimeProvider()
        val ntpTimeAtMidMs = ntpAtEndMs?.minus(rttMs / 2L)

        // Close streams without calling disconnect() so the HTTP keep-alive pool reuses the socket.
        runCatching { connection.inputStream?.close() }
        runCatching { connection.errorStream?.close() }

        return ProbeSample(
            rttMs = rttMs,
            statusCode = statusCode,
            serverDateEpochMs = serverDateEpochMs,
            ntpTimeAtMidMs = ntpTimeAtMidMs
        )
    }

    companion object {
        const val DEFAULT_PROBE_URL = "https://shopee.co.id"
        const val DEFAULT_SAMPLE_COUNT = 5
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val DEFAULT_LOCAL_OVERHEAD_MS = 50L
        private const val USER_AGENT = "AutoClickProbe/1.0"

        internal fun normalizeUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val parsed = runCatching { URL(candidate) }.getOrNull() ?: return null
            val protocol = parsed.protocol.lowercase()
            if (protocol != "https" && protocol != "http") return null
            if (parsed.host.isNullOrBlank()) return null
            return candidate
        }

        internal fun parseHttpDateMs(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            return runCatching {
                ZonedDateTime.parse(header.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }

        internal fun computeMedian(values: List<Long>): Long {
            require(values.isNotEmpty()) { "values must not be empty" }
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                (sorted[mid - 1] + sorted[mid]) / 2L
            }
        }

        internal fun computeResult(
            url: String,
            samples: List<ProbeSample>,
            totalAttempts: Int,
            localOverheadMs: Long = DEFAULT_LOCAL_OVERHEAD_MS
        ): NetworkProbeResult? {
            if (samples.isEmpty()) return null

            val coldOutlierRttMs: Long?
            val warmSamples: List<ProbeSample>
            if (samples.size >= 2) {
                coldOutlierRttMs = samples.first().rttMs
                warmSamples = samples.drop(1)
            } else {
                coldOutlierRttMs = null
                warmSamples = samples
            }

            val rtts = warmSamples.map { it.rttMs }
            val medianRttMs = computeMedian(rtts)
            val minRttMs = rtts.minOrNull() ?: medianRttMs
            val maxRttMs = rtts.maxOrNull() ?: medianRttMs
            val jitterMs = (maxRttMs - minRttMs).coerceAtLeast(0L)

            val skewEstimate = estimateServerSkew(samples)
            val positiveSkewMs = (skewEstimate.skewMs ?: 0L).coerceAtLeast(0L)
            val leadTimeMs = localOverheadMs + (medianRttMs / 2L) + positiveSkewMs + (jitterMs / 2L)

            return NetworkProbeResult(
                url = url,
                totalAttempts = totalAttempts,
                successfulSamples = samples.size,
                warmSampleCount = warmSamples.size,
                coldOutlierRttMs = coldOutlierRttMs,
                medianRttMs = medianRttMs,
                minRttMs = minRttMs,
                maxRttMs = maxRttMs,
                jitterMs = jitterMs,
                skewMs = skewEstimate.skewMs,
                skewUncertaintyMs = skewEstimate.uncertaintyMs,
                isSkewApprox = skewEstimate.isApprox,
                localOverheadMs = localOverheadMs,
                leadTimeMs = leadTimeMs
            )
        }

        internal data class SkewEstimate(
            val skewMs: Long?,
            val uncertaintyMs: Long?,
            val isApprox: Boolean
        )

        internal fun estimateServerSkew(samples: List<ProbeSample>): SkewEstimate {
            val valid = samples.mapNotNull { sample ->
                val serverMs = sample.serverDateEpochMs ?: return@mapNotNull null
                val ntpMidMs = sample.ntpTimeAtMidMs ?: return@mapNotNull null
                serverMs to ntpMidMs
            }
            if (valid.isEmpty()) {
                return SkewEstimate(skewMs = null, uncertaintyMs = null, isApprox = false)
            }

            val distinctSeconds = valid.map { it.first }.distinct()
            if (distinctSeconds.size == 1) {
                val centerDiffs = valid.map { (serverMs, ntpMidMs) -> (serverMs + 500L) - ntpMidMs }
                return SkewEstimate(
                    skewMs = computeMedian(centerDiffs),
                    uncertaintyMs = 500L,
                    isApprox = true
                )
            }

            // HTTP Date is truncated down to whole seconds: serverMs <= tServer < serverMs + 1000.
            val lowBound = valid.maxOf { (serverMs, ntpMidMs) -> serverMs - ntpMidMs }
            val highBound = valid.minOf { (serverMs, ntpMidMs) -> (serverMs + 1_000L) - ntpMidMs }
            return if (lowBound <= highBound) {
                SkewEstimate(
                    skewMs = (lowBound + highBound) / 2L,
                    uncertaintyMs = ((highBound - lowBound) / 2L).coerceAtLeast(0L),
                    isApprox = false
                )
            } else {
                val centerDiffs = valid.map { (serverMs, ntpMidMs) -> (serverMs + 500L) - ntpMidMs }
                SkewEstimate(
                    skewMs = computeMedian(centerDiffs),
                    uncertaintyMs = 500L,
                    isApprox = true
                )
            }
        }
    }
}
