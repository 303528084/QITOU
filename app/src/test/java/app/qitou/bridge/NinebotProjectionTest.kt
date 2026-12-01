package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NinebotProjectionTest {
    @Test
    fun explicitSelectionControlsInstrumentProtocol() {
        assertEquals(
            InstrumentTransport.NINEBOT_RTP,
            InstrumentProjectionProfiles.forSelection(InstrumentSelection.NINEBOT_FIVE).transport,
        )
        assertEquals(
            InstrumentTransport.NINEBOT_KCP,
            InstrumentProjectionProfiles.forSelection(InstrumentSelection.NINEBOT_SEVEN).transport,
        )
        assertEquals(
            InstrumentTransport.NINEBOT_JPEG_RTP,
            InstrumentProjectionProfiles.forSelection(
                InstrumentSelection.NINEBOT_FOUR_THREE,
            ).transport,
        )
        assertEquals(
            InstrumentTransport.EASYCONN_PXC,
            InstrumentProjectionProfiles.forSelection(InstrumentSelection.GENERIC_PXC).transport,
        )
        assertEquals(
            InstrumentTransport.EASYCONN_PXC,
            InstrumentProjectionProfiles.forSelection(InstrumentSelection.KOVE_450RR_EC).transport,
        )
        assertEquals(
            "凯越 450RR（亿联仪表）",
            InstrumentSelection.KOVE_450RR_EC.label,
        )
        assertEquals(
            "com.cfmoto.cfmotointernational",
            InstrumentProjectionProfiles.forSelection(
                InstrumentSelection.GENERIC_PXC,
            ).easyConnIdentity?.replyPackageName,
        )
        assertEquals(
            "net.easyconn.carman",
            InstrumentProjectionProfiles.forSelection(
                InstrumentSelection.KOVE_450RR_EC,
            ).easyConnIdentity?.replyPackageName,
        )
        assertEquals(
            false,
            InstrumentProjectionProfiles.forSelection(
                InstrumentSelection.GENERIC_PXC,
            ).announcesMirrorState,
        )
        assertEquals(
            true,
            InstrumentProjectionProfiles.forSelection(
                InstrumentSelection.KOVE_450RR_EC,
            ).announcesMirrorState,
        )
    }

    @Test
    fun packetizesAnnexBFramesAcrossRtpChunks() {
        val packetizer = NinebotRtpPacketizer()
        val frame = ByteArray(NinebotRtpPacketizer.CHUNK_SIZE + 100).apply {
            this[0] = 0
            this[1] = 0
            this[2] = 0
            this[3] = 1
            this[4] = 0x65
        }
        val packets = mutableListOf<ByteArray>()

        val sent = packetizer.writeFrame(frame, timestampMs = 1234, keyFrame = true) {
            packets += it
        }

        assertEquals(2, sent)
        assertEquals(2, packets.size)
        assertEquals(2, packetizer.sequence)
        assertEquals(0x90, packets[0][0].toInt() and 0xff)
        assertEquals(0x20, packets[0][1].toInt() and 0xff)
        assertEquals(0x11, packets[0][17].toInt() and 0xff)
        assertEquals(0xa0, packets[1][1].toInt() and 0xff)
        assertEquals(0x09, packets[1][17].toInt() and 0xff)
        assertEquals(NinebotRtpPacketizer.HEADER_SIZE + NinebotRtpPacketizer.CHUNK_SIZE, packets[0].size)
        assertEquals(NinebotRtpPacketizer.HEADER_SIZE + 100, packets[1].size)
    }

    @Test
    fun recognizesKeyframesAndHeartbeatReplies() {
        assertTrue(
            NinebotRtpPacketizer.containsIdr(
                byteArrayOf(0, 0, 0, 1, 0x65, 0, 0, 1, 0x41),
            ),
        )
        assertFalse(
            NinebotRtpPacketizer.containsIdr(
                byteArrayOf(0, 0, 0, 1, 0x41, 0, 0, 1, 0x41),
            ),
        )

        val heartbeatReply = NinebotRtpPacketizer.heartbeat(7).also { it[7] = 1 }
        assertEquals(7, NinebotRtpPacketizer.heartbeatReply(heartbeatReply))
        assertNull(NinebotRtpPacketizer.heartbeatReply(byteArrayOf(0x85.toByte())))
    }

    @Test
    fun packetizesCompleteJpegFrames() {
        val packetizer = NinebotJpegPacketizer(ssrc = 0x12345678)
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 3, 0xff.toByte(), 0xd9.toByte())
        val packets = mutableListOf<ByteArray>()
        assertEquals(1, packetizer.writeFrame(jpeg, timestamp = 3_000) { packets += it })
        assertEquals(0x90, packets.single()[0].toInt() and 0xff)
        assertEquals(0xa0, packets.single()[1].toInt() and 0xff)
        assertEquals(1, packets.single()[17].toInt() and 0xff)
    }

    @Test
    fun recognizesFourThreeHeartbeatReplies() {
        val reply = NinebotJpegPacketizer.heartbeat(37).also {
            it[2] = 0
            it[3] = 3
            it[7] = 3
        }
        val parsed = checkNotNull(NinebotJpegPacketizer.heartbeatReply(reply))
        assertEquals(37, parsed.counter)
        assertEquals(16, parsed.byteCount)
        assertNull(NinebotJpegPacketizer.heartbeatReply(reply.copyOf(15)))
        assertNull(NinebotJpegPacketizer.heartbeatReply(NinebotRtpPacketizer.heartbeat(37)))
    }

    @Test
    fun fourThreePacerStartsAtZeroAndDrainsHeartbeatBacklog() {
        val pacer = NinebotJpegHeartbeatPacer()
        val first = checkNotNull(pacer.nextHeartbeat(0))
        assertEquals(0, readLe32(first, 12))
        assertNull(pacer.nextHeartbeat(500))
        checkNotNull(pacer.nextHeartbeat(1_000))
        checkNotNull(pacer.nextHeartbeat(2_000))
        checkNotNull(pacer.nextHeartbeat(3_000))

        val backlog1 = checkNotNull(pacer.recordReply(0, 3_100))
        val backlog2 = checkNotNull(pacer.recordReply(1, 3_200))
        val backlog3 = checkNotNull(pacer.recordReply(2, 3_300))
        assertEquals(3, backlog1.lagPackets)
        assertEquals(2, backlog2.lagPackets)
        assertEquals(1, backlog3.lagPackets)
        assertTrue(backlog3.startedDrainSkipTicks in 1..2)

        assertNull(pacer.nextHeartbeat(4_000))
        if (backlog3.startedDrainSkipTicks == 2) {
            assertNull(pacer.nextHeartbeat(5_000))
        }
        val resumed = checkNotNull(pacer.nextHeartbeat(3_000L + 1_000L * (backlog3.startedDrainSkipTicks + 2)))
        assertEquals(4, readLe32(resumed, 12))
    }

    @Test
    fun lostOldRepliesAreNotMistakenForQueuedHeartbeats() {
        val pacer = NinebotJpegHeartbeatPacer()
        repeat(8) { checkNotNull(pacer.nextHeartbeat(it * 1_000L)) }
        val latest = checkNotNull(pacer.recordReply(7, 7_950))
        assertEquals(0, latest.lagPackets)
        assertEquals(0, latest.startedDrainSkipTicks)
    }

    @Test
    fun kcpCanQueueAndEmitOnePacket() {
        var emitted = 0
        val kcp = Kcp(3L) { _, size ->
            assertTrue(size > 0)
            emitted++
        }
        kcp.setNodelay(1, 10, 2, true)
        kcp.send(byteArrayOf(1, 2, 3, 4))
        kcp.update(0)
        assertTrue(emitted > 0)
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        bytes[offset].toInt() and 0xff or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)
}
