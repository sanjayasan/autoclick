package com.auto.autoclick

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ProbeSample(
    val rttMs: Long,
    val statusCode: Int
)

data class NetworkProbeResult(
    val url: String,
    val totalAttempts: Int,
    val successfulSamples: Int,
    val warmSampleCount: Int,
    val coldOutlierRttMs: Long?,
    val warmMedianRttMs: Long,
    val minRttMs: Long,
    val maxRttMs: Long,
    val jitterMs: Long,
    val baseMs: Long,
    val suggestedLeadMs: Long
) {
    fun withBaseMs(newBaseMs: Long): NetworkProbeResult {
        val safeBase = newBaseMs.coerceAtLeast(0L)
        return copy(
            baseMs = safeBase,
            suggestedLeadMs = NetworkProbe.computeSuggestedLeadMs(
                baseMs = safeBase,
                warmMedianRttMs = warmMedianRttMs,
                jitterMs = jitterMs
            )
        )
    }

    fun formatSummary(): String {
        val rttLine = buildString {
            append("Warm RTT: $warmMedianRttMs ms med · Jitter: $jitterMs ms")
            if (coldOutlierRttMs != null) {
                append(" ($warmSampleCount warm, cold ${coldOutlierRttMs}ms)")
            } else {
                append(" ($warmSampleCount/$totalAttempts ok)")
            }
        }

        val halfRtt = warmMedianRttMs / 2L
        val halfJitter = jitterMs / 2L
        val leadLine = "Suggested: $suggestedLeadMs ms ($baseMs + $halfRtt + $halfJitter)"

        return "$rttLine\n$leadLine"
    }
}

class NetworkProbe(
    private val sampleCount: Int = DEFAULT_SAMPLE_COUNT,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime
) {
    init {
        require(sampleCount > 0) { "sampleCount must be positive" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
    }

    suspend fun probe(
        rawUrl: String,
        baseMs: Long = DEFAULT_BASE_LEAD_MS
    ): Result<NetworkProbeResult> = withContext(ioDispatcher) {
        val normalizedUrl = normalizeUrl(rawUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid http(s) URL."))

        val samples = ArrayList<ProbeSample>(sampleCount)
        var lastError: Throwable? = null

        repeat(sampleCount) {
            coroutineContext.ensureActive()
            try {
                samples.add(executeHeadRequest(normalizedUrl))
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
            baseMs = baseMs
        )
        if (result != null) {
            Result.success(result)
        } else {
            Result.failure(lastError ?: IOException("All probe requests failed."))
        }
    }

    private fun executeHeadRequest(targetUrl: String): ProbeSample {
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

        // Close streams without calling disconnect() so the HTTP keep-alive pool reuses the socket.
        runCatching { connection.inputStream?.close() }
        runCatching { connection.errorStream?.close() }

        return ProbeSample(
            rttMs = rttMs,
            statusCode = statusCode
        )
    }

    companion object {
        const val DEFAULT_PROBE_URL = "https://shopee.co.id"
        const val DEFAULT_SAMPLE_COUNT = 6
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val DEFAULT_BASE_LEAD_MS = 450L
        const val MIN_BASE_LEAD_MS = 0L
        const val MAX_BASE_LEAD_MS = 60_000L
        val QUICK_LEAD_PRESETS_MS = listOf(450L, 500L, 525L, 550L)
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

        internal fun parseBaseLeadMs(raw: String): Long? {
            val value = raw.trim().toLongOrNull() ?: return null
            return value.takeIf { it in MIN_BASE_LEAD_MS..MAX_BASE_LEAD_MS }
        }

        internal fun computeSuggestedLeadMs(
            baseMs: Long,
            warmMedianRttMs: Long,
            jitterMs: Long
        ): Long = baseMs.coerceAtLeast(0L) + (warmMedianRttMs.coerceAtLeast(0L) / 2L) + (jitterMs.coerceAtLeast(0L) / 2L)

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
            baseMs: Long = DEFAULT_BASE_LEAD_MS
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
            val warmMedianRttMs = computeMedian(rtts)
            val minRttMs = rtts.minOrNull() ?: warmMedianRttMs
            val maxRttMs = rtts.maxOrNull() ?: warmMedianRttMs
            val jitterMs = (maxRttMs - minRttMs).coerceAtLeast(0L)
            val safeBaseMs = baseMs.coerceAtLeast(0L)
            val suggestedLeadMs = computeSuggestedLeadMs(
                baseMs = safeBaseMs,
                warmMedianRttMs = warmMedianRttMs,
                jitterMs = jitterMs
            )

            return NetworkProbeResult(
                url = url,
                totalAttempts = totalAttempts,
                successfulSamples = samples.size,
                warmSampleCount = warmSamples.size,
                coldOutlierRttMs = coldOutlierRttMs,
                warmMedianRttMs = warmMedianRttMs,
                minRttMs = minRttMs,
                maxRttMs = maxRttMs,
                jitterMs = jitterMs,
                baseMs = safeBaseMs,
                suggestedLeadMs = suggestedLeadMs
            )
        }
    }
}
