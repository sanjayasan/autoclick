package com.auto.autoclick

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NtpTimeClientTest {

    private fun buildServerResponse(
        request: ByteArray,
        receiveTimeMs: Long,
        transmitTimeMs: Long,
        leap: Int = 0,
        version: Int = 3,
        mode: Int = NtpTimeClient.NTP_MODE_SERVER,
        stratum: Int = 1
    ): ByteArray {
        return ByteArray(NtpTimeClient.NTP_PACKET_SIZE).also { response ->
            response[0] = ((leap shl 6) or (version shl 3) or mode).toByte()
            response[1] = stratum.toByte()
            System.arraycopy(
                request,
                NtpTimeClient.TRANSMIT_TIME_OFFSET,
                response,
                NtpTimeClient.ORIGINATE_TIME_OFFSET,
                8
            )
            NtpTimeClient.writeTimestamp(response, NtpTimeClient.RECEIVE_TIME_OFFSET, receiveTimeMs)
            NtpTimeClient.writeTimestamp(response, NtpTimeClient.TRANSMIT_TIME_OFFSET, transmitTimeMs)
        }
    }

    @Test
    fun timestampRoundTrip_preservesMillisecondPrecision() {
        val baseSecondsMs = 1_767_000_000_000L // Dec 2025 UTC
        val buffer = ByteArray(8)
        for (ms in listOf(0L, 1L, 123L, 500L, 751L, 999L)) {
            val expected = baseSecondsMs + ms
            NtpTimeClient.writeTimestamp(buffer, 0, expected)
            val actual = NtpTimeClient.readTimestampMs(buffer, 0)
            assertEquals("Round-trip failed for ms=$ms", expected, actual)
        }
    }

    @Test
    fun computeOffsetAndRtt_deviceBehindInternet() {
        // Device is 500ms behind true internet time.
        val t1 = 1_767_000_009_500L
        val t2 = 1_767_000_010_020L
        val t3 = 1_767_000_010_030L
        val t4 = 1_767_000_009_550L

        assertEquals(500L, NtpTimeClient.computeOffsetMs(t1, t2, t3, t4))
        assertEquals(40L, NtpTimeClient.computeRttMs(t1, t2, t3, t4))
    }

    @Test
    fun computeOffsetAndRtt_deviceAheadOfInternet() {
        // Device is 500ms ahead of true internet time.
        val t1 = 1_767_000_010_500L
        val t2 = 1_767_000_010_020L
        val t3 = 1_767_000_010_030L
        val t4 = 1_767_000_010_550L

        assertEquals(-500L, NtpTimeClient.computeOffsetMs(t1, t2, t3, t4))
        assertEquals(40L, NtpTimeClient.computeRttMs(t1, t2, t3, t4))
    }

    @Test
    fun parseResponseSample_validPacketComputesExpectedAnchor() {
        val t1 = 1_767_000_009_500L
        val t2 = 1_767_000_010_020L
        val t3 = 1_767_000_010_030L
        val t4 = 1_767_000_009_550L
        val elapsedAtResponse = 42_000L

        val request = NtpTimeClient.buildRequestPacket(t1)
        val response = buildServerResponse(request, t2, t3)

        val sample = NtpTimeClient.parseResponseSample(
            request = request,
            response = response,
            responseLength = response.size,
            t1Ms = t1,
            t4Ms = t4,
            responseElapsedMs = elapsedAtResponse
        )

        assertNotNull(sample)
        sample!!
        assertEquals(40L, sample.rttMs)
        assertEquals(500L, sample.clockOffsetMs)
        assertEquals(1_767_000_010_050L, sample.internetTimeAtResponseMs)
        assertEquals(elapsedAtResponse, sample.elapsedRealtimeAtResponseMs)
    }

    @Test
    fun parseResponseSample_rejectsInvalidPackets() {
        val t1 = 1_767_000_009_500L
        val t2 = 1_767_000_010_020L
        val t3 = 1_767_000_010_030L
        val t4 = 1_767_000_009_550L
        val request = NtpTimeClient.buildRequestPacket(t1)

        // Short packet
        val valid = buildServerResponse(request, t2, t3)
        assertNull(NtpTimeClient.parseResponseSample(request, valid, 47, t1, t4, 1_000L))

        // Kiss-o'-Death (stratum 0)
        val kod = buildServerResponse(request, t2, t3, stratum = 0)
        assertNull(NtpTimeClient.parseResponseSample(request, kod, kod.size, t1, t4, 1_000L))

        // Unsynchronized leap indicator (LI=3)
        val unsynced = buildServerResponse(request, t2, t3, leap = 3)
        assertNull(NtpTimeClient.parseResponseSample(request, unsynced, unsynced.size, t1, t4, 1_000L))

        // Wrong mode (client mode echoed back)
        val wrongMode = buildServerResponse(request, t2, t3, mode = 3)
        assertNull(NtpTimeClient.parseResponseSample(request, wrongMode, wrongMode.size, t1, t4, 1_000L))

        // Mismatched originate timestamp
        val badOrigin = buildServerResponse(request, t2, t3).apply {
            this[NtpTimeClient.ORIGINATE_TIME_OFFSET + 7] =
                (this[NtpTimeClient.ORIGINATE_TIME_OFFSET + 7].toInt() xor 0x01).toByte()
        }
        assertNull(NtpTimeClient.parseResponseSample(request, badOrigin, badOrigin.size, t1, t4, 1_000L))

        // Zero server timestamps (all-zero wire bytes)
        val zeroTimestamps = buildServerResponse(request, t2, t3).apply {
            fill(0, NtpTimeClient.RECEIVE_TIME_OFFSET, NtpTimeClient.NTP_PACKET_SIZE)
        }
        assertNull(NtpTimeClient.parseResponseSample(request, zeroTimestamps, zeroTimestamps.size, t1, t4, 1_000L))

        // Negative RTT (server processing time longer than total round-trip)
        val negativeRtt = buildServerResponse(request, t2, t2 + 200L)
        assertNull(NtpTimeClient.parseResponseSample(request, negativeRtt, negativeRtt.size, t1, t4, 1_000L))
    }

    @Test
    fun selectBestSample_picksLowestRtt() {
        val samples = listOf(
            NtpSample(rttMs = 85L, clockOffsetMs = 120L, internetTimeAtResponseMs = 10_000L, elapsedRealtimeAtResponseMs = 1_000L),
            NtpSample(rttMs = 18L, clockOffsetMs = 100L, internetTimeAtResponseMs = 10_100L, elapsedRealtimeAtResponseMs = 1_100L),
            NtpSample(rttMs = 42L, clockOffsetMs = 110L, internetTimeAtResponseMs = 10_200L, elapsedRealtimeAtResponseMs = 1_200L)
        )

        val best = NtpTimeClient.selectBestSample(samples)
        assertEquals(18L, best?.rttMs)
        assertEquals(100L, best?.clockOffsetMs)
    }

    @Test
    fun currentInternetTimeMs_derivesPurelyFromElapsedRealtimeAnchor() {
        val unsynced = NtpSyncState()
        assertNull(unsynced.currentInternetTimeMs(elapsedRealtimeNowMs = 50_000L))

        val synced = NtpSyncState(
            status = NtpSyncStatus.SYNCED,
            rttMs = 20L,
            clockOffsetMs = 300L,
            lastSyncTimeMs = 1_767_000_010_000L,
            server = "time.google.com",
            anchorInternetTimeMs = 1_767_000_010_000L,
            anchorElapsedRealtimeMs = 5_000L
        )
        assertEquals(1_767_000_010_000L, synced.currentInternetTimeMs(elapsedRealtimeNowMs = 5_000L))
        assertEquals(1_767_000_022_345L, synced.currentInternetTimeMs(elapsedRealtimeNowMs = 17_345L))
    }

    @Test
    fun sync_discardsTimeoutSelectsLowestRttAndIgnoresLaterWallClockJump() = runBlocking {
        val serverTrueTimeOffsetMs = 500L
        val wallClock = AtomicLong(1_767_000_000_000L)
        val elapsedClock = AtomicLong(10_000L)
        val receivedCount = AtomicInteger(0)

        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
            serverSocket.soTimeout = 2_000
            val serverThread = Thread {
                val requestBuffer = ByteArray(NtpTimeClient.NTP_PACKET_SIZE)
                // Respond to 4 of 5 packets; drop #2 to force a timeout discard.
                repeat(4) {
                    val packet = DatagramPacket(requestBuffer, requestBuffer.size)
                    serverSocket.receive(packet)
                    val index = receivedCount.incrementAndGet()
                    if (index == 2) {
                        // Drop packet #2 (client should timeout and discard it).
                        val nextPacket = DatagramPacket(requestBuffer, requestBuffer.size)
                        serverSocket.receive(nextPacket)
                        val rtt = 20L
                        val t1 = NtpTimeClient.readTimestampMs(requestBuffer, NtpTimeClient.TRANSMIT_TIME_OFFSET)
                        val t2 = t1 + serverTrueTimeOffsetMs + (rtt / 2L)
                        val t3 = t2
                        elapsedClock.addAndGet(rtt)
                        val responseBytes = buildServerResponse(requestBuffer, t2, t3)
                        serverSocket.send(
                            DatagramPacket(responseBytes, responseBytes.size, nextPacket.address, nextPacket.port)
                        )
                        return@repeat
                    }
                    val rtt = when (index) {
                        1 -> 80L
                        3 -> 30L
                        else -> 50L
                    }
                    val t1 = NtpTimeClient.readTimestampMs(requestBuffer, NtpTimeClient.TRANSMIT_TIME_OFFSET)
                    val t2 = t1 + serverTrueTimeOffsetMs + (rtt / 2L)
                    val t3 = t2
                    elapsedClock.addAndGet(rtt)
                    val responseBytes = buildServerResponse(requestBuffer, t2, t3)
                    serverSocket.send(
                        DatagramPacket(responseBytes, responseBytes.size, packet.address, packet.port)
                    )
                }
            }.apply {
                isDaemon = true
                start()
            }

            val client = NtpTimeClient(
                primaryServer = "127.0.0.1",
                fallbackServer = "",
                port = serverSocket.localPort,
                samplesPerSync = 5,
                timeoutMs = 150,
                elapsedRealtimeMs = { elapsedClock.get() },
                wallClockMs = { wallClock.get() }
            )

            val synced = client.sync()
            serverThread.join(1_000)

            assertEquals(NtpSyncStatus.SYNCED, synced.status)
            assertEquals("127.0.0.1", synced.server)
            assertEquals(5, synced.samplesAttempted)
            assertEquals(4, synced.samplesSucceeded)
            assertEquals(20L, synced.rttMs)
            assertEquals(serverTrueTimeOffsetMs, synced.clockOffsetMs)
            assertNotNull(synced.lastSyncTimeMs)

            val anchoredNow = client.currentInternetTimeMs()
            assertNotNull(anchoredNow)

            // Simulate a massive wall-clock jump (+1 hour) while monotonic clock moves +250ms.
            wallClock.addAndGet(3_600_000L)
            elapsedClock.addAndGet(250L)
            val afterJump = client.currentInternetTimeMs()
            assertEquals(anchoredNow!! + 250L, afterJump)
            assertTrue(synced.isSynced)
        }
    }
}
