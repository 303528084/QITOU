package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NinebotHeartbeatSessionTest {
    @Test
    fun genericReplyInJpegModeProvesLivenessButDoesNotConfirmThePicture() {
        val session = NinebotHeartbeatSession(InstrumentTransport.NINEBOT_JPEG_RTP, 0)
        session.sent(0, 0)
        val generic = NinebotRtpPacketizer.heartbeat(0).also { it[7] = 1 }
        val reply = checkNotNull(session.receive(generic, 50))
        assertFalse(reply.compatible)
        assertEquals(NinebotHeartbeatSession.Health.UNCONFIRMED, session.health(100))
        assertEquals(NinebotHeartbeatSession.Health.TIMED_OUT, session.health(5_050))
    }

    @Test
    fun nativeJpegReplyAlsoExpiresWhenTheInstrumentStopsReplying() {
        val session = NinebotHeartbeatSession(InstrumentTransport.NINEBOT_JPEG_RTP, 0)
        session.sent(0, 0)
        assertTrue(checkNotNull(session.receive(NinebotJpegPacketizer.heartbeat(0), 100)).compatible)
        assertEquals(NinebotHeartbeatSession.Health.RESPONDING, session.health(5_099))
        assertEquals(NinebotHeartbeatSession.Health.TIMED_OUT, session.health(5_100))
    }

    @Test
    fun unsolicitedDuplicatedOrLateRepliesCannotRenewLiveness() {
        val session = NinebotHeartbeatSession(InstrumentTransport.NINEBOT_JPEG_RTP, 0)
        val reply = NinebotJpegPacketizer.heartbeat(7)
        assertNull(session.receive(reply, 10))
        session.sent(7, 50)
        checkNotNull(session.receive(reply, 100))
        assertNull(session.receive(reply, 5_000))
        assertEquals(NinebotHeartbeatSession.Health.TIMED_OUT, session.health(5_100))
        session.sent(8, 6_000)
        assertNull(session.receive(NinebotJpegPacketizer.heartbeat(8), 11_001))
    }
}
