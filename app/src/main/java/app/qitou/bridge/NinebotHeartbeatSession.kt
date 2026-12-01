package app.qitou.bridge

/** Only replies to this session's sent counters can renew its liveness. */
internal class NinebotHeartbeatSession(
    private val transport: InstrumentTransport,
    private val startedAt: Long,
) {
    enum class Health { WAITING, RESPONDING, UNCONFIRMED, TIMED_OUT }
    data class Reply(val counter: Int, val bytes: Int, val compatible: Boolean)

    private val sent = linkedMapOf<Int, Long>()
    private var lastReplyAt: Long? = null
    private var lastCompatible = false

    fun sent(counter: Int, now: Long) {
        sent[counter] = now
        while (sent.size > 16) sent.remove(sent.keys.first())
    }

    fun receive(packet: ByteArray, now: Long): Reply? {
        val jpeg = NinebotJpegPacketizer.heartbeatReply(packet)
        val counter = jpeg?.counter ?: NinebotRtpPacketizer.heartbeatReply(packet) ?: return null
        val sentAt = sent.remove(counter) ?: return null
        if (now - sentAt !in 0..TIMEOUT_MS) return null
        val compatible = when (transport) {
            InstrumentTransport.NINEBOT_JPEG_RTP -> jpeg != null
            InstrumentTransport.NINEBOT_RTP -> jpeg == null && packet.size == 20
            InstrumentTransport.NINEBOT_KCP -> jpeg == null && packet.size == 24
            InstrumentTransport.EASYCONN_PXC -> false
        }
        lastReplyAt = now
        lastCompatible = compatible
        return Reply(counter, packet.size, compatible)
    }

    fun health(now: Long): Health = when {
        now - (lastReplyAt ?: startedAt) >= TIMEOUT_MS -> Health.TIMED_OUT
        lastReplyAt == null -> Health.WAITING
        lastCompatible -> Health.RESPONDING
        else -> Health.UNCONFIRMED
    }

    companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
