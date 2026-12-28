package com.auto.autoclick

import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class NtpSyncStatus {
    IDLE,
    SYNCING,
    SYNCED,
    ERROR
}

data class NtpSyncState(
    val status: NtpSyncStatus = NtpSyncStatus.IDLE,
    val rttMs: Long? = null,
    val clockOffsetMs: Long? = null,
    val lastSyncTimeMs: Long? = null,
    val server: String? = null,
    val samplesSucceeded: Int = 0,
    val samplesAttempted: Int = 0,
    val errorMessage: String? = null,
    internal val anchorInternetTimeMs: Long? = null,
    internal val anchorElapsedRealtimeMs: Long? = null
) {
    val isSynced: Boolean
        get() = anchorInternetTimeMs != null && anchorElapsedRealtimeMs != null

    /**
     * Derives current internet epoch time (ms) purely from the monotonic anchor.
     * Returns null before the first successful sync.
     */
    fun currentInternetTimeMs(elapsedRealtimeNowMs: Long): Long? {
        val anchorInternet = anchorInternetTimeMs ?: return null
        val anchorElapsed = anchorElapsedRealtimeMs ?: return null
        return anchorInternet + (elapsedRealtimeNowMs - anchorElapsed)
    }
}

internal data class NtpSample(
    val rttMs: Long,
    val clockOffsetMs: Long,
    val internetTimeAtResponseMs: Long,
    val elapsedRealtimeAtResponseMs: Long
)

class NtpTimeClient(
    private val primaryServer: String = DEFAULT_PRIMARY_SERVER,
    private val fallbackServer: String = DEFAULT_FALLBACK_SERVER,
    private val port: Int = NTP_PORT,
    private val samplesPerSync: Int = DEFAULT_SAMPLES_PER_SYNC,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val wallClockMs: () -> Long = System::currentTimeMillis
) {
    init {
        require(samplesPerSync > 0) { "samplesPerSync must be positive" }
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(port in 1..65535) { "port must be in 1..65535" }
    }

    private val syncMutex = Mutex()
    private val _state = MutableStateFlow(NtpSyncState())
    val state: StateFlow<NtpSyncState> = _state.asStateFlow()

    /**
     * Returns the current internet epoch time (ms) derived purely from the
     * [SystemClock.elapsedRealtime] anchor recorded during the last successful sync.
     * Returns null if no sync has succeeded yet.
     */
    fun currentInternetTimeMs(): Long? {
        return _state.value.currentInternetTimeMs(elapsedRealtimeMs())
    }

    /**
     * Performs an SNTP sync against [primaryServer], falling back to [fallbackServer]
     * if no valid samples are obtained. Sends [samplesPerSync] UDP packets per server,
     * discards timeouts/invalid replies, selects the lowest-RTT sample, and anchors
     * the result to [elapsedRealtimeMs].
     */
    suspend fun sync(): NtpSyncState = syncMutex.withLock {
        val previous = _state.value
        _state.value = previous.copy(
            status = NtpSyncStatus.SYNCING,
            errorMessage = null
        )

        val result = try {
            withContext(ioDispatcher) {
                val primaryResult = queryServer(primaryServer)
                if (primaryResult.bestSample != null) {
                    primaryResult
                } else if (fallbackServer.isNotBlank() && fallbackServer != primaryServer) {
                    val fallbackResult = queryServer(fallbackServer)
                    fallbackResult.copy(
                        totalAttempts = primaryResult.totalAttempts + fallbackResult.totalAttempts,
                        errorMessage = fallbackResult.errorMessage ?: primaryResult.errorMessage
                    )
                } else {
                    primaryResult
                }
            }
        } catch (ce: CancellationException) {
            _state.value = previous
            throw ce
        }

        val best = result.bestSample
        val newState = if (best != null) {
            NtpSyncState(
                status = NtpSyncStatus.SYNCED,
                rttMs = best.rttMs,
                clockOffsetMs = best.clockOffsetMs,
                lastSyncTimeMs = best.internetTimeAtResponseMs,
                server = result.server,
                samplesSucceeded = result.validSamples,
                samplesAttempted = result.totalAttempts,
                errorMessage = null,
                anchorInternetTimeMs = best.internetTimeAtResponseMs,
                anchorElapsedRealtimeMs = best.elapsedRealtimeAtResponseMs
            )
        } else {
            previous.copy(
                status = NtpSyncStatus.ERROR,
                samplesSucceeded = 0,
                samplesAttempted = result.totalAttempts,
                errorMessage = result.errorMessage ?: "All NTP requests failed"
            )
        }

        _state.value = newState
        return@withLock newState
    }

    private suspend fun queryServer(host: String): ServerQueryResult {
        val address = try {
            InetAddress.getByName(host)
        } catch (e: IOException) {
            return ServerQueryResult(
                server = host,
                bestSample = null,
                validSamples = 0,
                totalAttempts = 0,
                errorMessage = "DNS lookup failed for $host: ${e.message ?: e.javaClass.simpleName}"
            )
        }

        val samples = ArrayList<NtpSample>(samplesPerSync)
        var attempts = 0
        var lastError: String? = null

        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs

                repeat(samplesPerSync) {
                    coroutineContext.ensureActive()
                    attempts++

                    try {
                        val t1WallMs = wallClockMs()
                        val requestBytes = buildRequestPacket(t1WallMs)
                        val responseBytes = ByteArray(NTP_PACKET_SIZE)
                        val sendPacket = DatagramPacket(
                            requestBytes,
                            requestBytes.size,
                            address,
                            port
                        )
                        val receivePacket = DatagramPacket(responseBytes, responseBytes.size)

                        val elapsedStartMs = elapsedRealtimeMs()
                        socket.send(sendPacket)
                        socket.receive(receivePacket)
                        val elapsedEndMs = elapsedRealtimeMs()

                        // Use monotonic delta so wall-clock jumps during flight cannot corrupt RTT.
                        val t4WallMs = t1WallMs + (elapsedEndMs - elapsedStartMs)
                        val sample = parseResponseSample(
                            request = requestBytes,
                            response = responseBytes,
                            responseLength = receivePacket.length,
                            t1Ms = t1WallMs,
                            t4Ms = t4WallMs,
                            responseElapsedMs = elapsedEndMs
                        )
                        if (sample != null) {
                            samples.add(sample)
                        } else {
                            lastError = "Invalid NTP response from $host"
                        }
                    } catch (_: SocketTimeoutException) {
                        lastError = "Timed out waiting for $host"
                    } catch (e: IOException) {
                        lastError = "Network error querying $host: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
        } catch (e: IOException) {
            lastError = "Socket error querying $host: ${e.message ?: e.javaClass.simpleName}"
        }

        return ServerQueryResult(
            server = host,
            bestSample = selectBestSample(samples),
            validSamples = samples.size,
            totalAttempts = attempts,
            errorMessage = if (samples.isEmpty()) lastError else null
        )
    }

    private data class ServerQueryResult(
        val server: String,
        val bestSample: NtpSample?,
        val validSamples: Int,
        val totalAttempts: Int,
        val errorMessage: String?
    )

    companion object {
        const val DEFAULT_PRIMARY_SERVER = "time.google.com"
        const val DEFAULT_FALLBACK_SERVER = "pool.ntp.org"
        const val NTP_PORT = 123
        const val DEFAULT_SAMPLES_PER_SYNC = 5
        const val DEFAULT_TIMEOUT_MS = 1_500

        internal const val NTP_PACKET_SIZE = 48
        internal const val NTP_CLIENT_FIRST_BYTE = 0x1B // LI=0, VN=3, MODE=3 (client)
        internal const val NTP_MODE_SERVER = 4
        internal const val NTP_MODE_BROADCAST = 5
        internal const val NTP_LEAP_UNSYNCHRONIZED = 3
        internal const val NTP_STRATUM_MIN = 1
        internal const val NTP_STRATUM_MAX = 15

        internal const val ORIGINATE_TIME_OFFSET = 24
        internal const val RECEIVE_TIME_OFFSET = 32
        internal const val TRANSMIT_TIME_OFFSET = 40
        private const val TIMESTAMP_BYTE_LENGTH = 8

        // Seconds between 1900-01-01 00:00:00 UTC and 1970-01-01 00:00:00 UTC.
        internal const val OFFSET_1900_TO_1970 = 2_208_988_800L
        private const val FRACTION_SCALE = 0x1_0000_0000L
        private const val HALF_FRACTION_SCALE = 0x8000_0000L

        internal fun buildRequestPacket(transmitTimeMs: Long): ByteArray {
            return ByteArray(NTP_PACKET_SIZE).also { buffer ->
                buffer[0] = NTP_CLIENT_FIRST_BYTE.toByte()
                writeTimestamp(buffer, TRANSMIT_TIME_OFFSET, transmitTimeMs)
            }
        }

        internal fun parseResponseSample(
            request: ByteArray,
            response: ByteArray,
            responseLength: Int,
            t1Ms: Long,
            t4Ms: Long,
            responseElapsedMs: Long
        ): NtpSample? {
            if (request.size < NTP_PACKET_SIZE || response.size < NTP_PACKET_SIZE) {
                return null
            }
            if (responseLength < NTP_PACKET_SIZE) {
                return null
            }

            val firstByte = response[0].toInt() and 0xFF
            val leap = (firstByte ushr 6) and 0x03
            val mode = firstByte and 0x07
            val stratum = response[1].toInt() and 0xFF

            if (leap == NTP_LEAP_UNSYNCHRONIZED) return null
            if (mode != NTP_MODE_SERVER && mode != NTP_MODE_BROADCAST) return null
            if (stratum !in NTP_STRATUM_MIN..NTP_STRATUM_MAX) return null

            for (i in 0 until TIMESTAMP_BYTE_LENGTH) {
                if (response[ORIGINATE_TIME_OFFSET + i] != request[TRANSMIT_TIME_OFFSET + i]) {
                    return null
                }
            }

            val t2Ms = readTimestampMs(response, RECEIVE_TIME_OFFSET)
            val t3Ms = readTimestampMs(response, TRANSMIT_TIME_OFFSET)
            if (t2Ms == 0L || t3Ms == 0L) return null

            val rttMs = computeRttMs(t1Ms, t2Ms, t3Ms, t4Ms)
            if (rttMs < 0L) return null

            val offsetMs = computeOffsetMs(t1Ms, t2Ms, t3Ms, t4Ms)
            val internetTimeAtResponseMs = t4Ms + offsetMs

            return NtpSample(
                rttMs = rttMs,
                clockOffsetMs = offsetMs,
                internetTimeAtResponseMs = internetTimeAtResponseMs,
                elapsedRealtimeAtResponseMs = responseElapsedMs
            )
        }

        internal fun computeOffsetMs(t1Ms: Long, t2Ms: Long, t3Ms: Long, t4Ms: Long): Long {
            return ((t2Ms - t1Ms) + (t3Ms - t4Ms)) / 2L
        }

        internal fun computeRttMs(t1Ms: Long, t2Ms: Long, t3Ms: Long, t4Ms: Long): Long {
            return (t4Ms - t1Ms) - (t3Ms - t2Ms)
        }

        internal fun selectBestSample(samples: List<NtpSample>): NtpSample? {
            return samples.minByOrNull { it.rttMs }
        }

        internal fun writeTimestamp(buffer: ByteArray, offset: Int, timeMs: Long) {
            var seconds = (timeMs / 1000L) + OFFSET_1900_TO_1970
            var milliseconds = timeMs % 1000L
            if (milliseconds < 0L) {
                milliseconds += 1000L
                seconds -= 1L
            }
            val fraction = (milliseconds * FRACTION_SCALE) / 1000L
            writeUnsignedInt(buffer, offset, seconds)
            writeUnsignedInt(buffer, offset + 4, fraction)
        }

        internal fun readTimestampMs(buffer: ByteArray, offset: Int): Long {
            val seconds = readUnsignedInt(buffer, offset)
            val fraction = readUnsignedInt(buffer, offset + 4)
            if (seconds == 0L && fraction == 0L) return 0L
            val fractionMs = (fraction * 1000L + HALF_FRACTION_SCALE) / FRACTION_SCALE
            return (seconds - OFFSET_1900_TO_1970) * 1000L + fractionMs
        }

        private fun writeUnsignedInt(buffer: ByteArray, offset: Int, value: Long) {
            buffer[offset] = ((value ushr 24) and 0xFFL).toByte()
            buffer[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
            buffer[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
            buffer[offset + 3] = (value and 0xFFL).toByte()
        }

        private fun readUnsignedInt(buffer: ByteArray, offset: Int): Long {
            return ((buffer[offset].toLong() and 0xFFL) shl 24) or
                ((buffer[offset + 1].toLong() and 0xFFL) shl 16) or
                ((buffer[offset + 2].toLong() and 0xFFL) shl 8) or
                (buffer[offset + 3].toLong() and 0xFFL)
        }
    }
}
