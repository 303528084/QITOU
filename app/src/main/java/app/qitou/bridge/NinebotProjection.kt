// SPDX-License-Identifier: AGPL-3.0-only
package app.qitou.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Random
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

enum class InstrumentTransport {
    EASYCONN_PXC,
    NINEBOT_RTP,
    NINEBOT_KCP,
    NINEBOT_JPEG_RTP,
}

enum class InstrumentSelection(
    val storageValue: String,
    val label: String,
) {
    GENERIC_PXC("generic_pxc", "通用 PXC"),
    KOVE_450RR_EC("kove_450rr_ec", "凯越 450RR（亿联仪表）"),
    NINEBOT_FIVE("ninebot_five", "九号 5 寸"),
    NINEBOT_SEVEN("ninebot_seven", "九号 7 寸"),
    NINEBOT_FOUR_THREE("ninebot_four_three", "九号 4.3 寸");

    companion object {
        fun fromStorage(value: String?): InstrumentSelection =
            entries.firstOrNull { it.storageValue == value } ?: GENERIC_PXC
    }
}

enum class NinebotDisplayModel(
    val storageValue: String,
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val transport: InstrumentTransport,
) {
    FIVE_INCH("five", "九号 5 寸 · 848×480", 848, 480, 20, InstrumentTransport.NINEBOT_RTP),
    SEVEN_INCH("seven", "九号 7 寸 · 1024×600", 1024, 600, 25, InstrumentTransport.NINEBOT_KCP),
    FOUR_THREE_INCH(
        "four_three",
        "九号 4.3 寸 · 480×272",
        480,
        272,
        10,
        InstrumentTransport.NINEBOT_JPEG_RTP,
    );

    companion object {
        fun fromStorage(value: String?): NinebotDisplayModel =
            entries.firstOrNull { it.storageValue == value } ?: FIVE_INCH
    }
}

data class InstrumentProjectionProfile(
    val transport: InstrumentTransport,
    val width: Int,
    val height: Int,
    val fps: Int,
    val label: String,
    val ninebotModel: NinebotDisplayModel? = null,
    val easyConnIdentity: EasyConnIdentityProfile? = null,
    val announcesMirrorState: Boolean = false,
)

object InstrumentProjectionProfiles {
    val easyConnPxc = InstrumentProjectionProfile(
        transport = InstrumentTransport.EASYCONN_PXC,
        width = 800,
        height = 386,
        fps = 25,
        label = "车机互联",
        easyConnIdentity = EasyConnIdentityProfiles.cfmoto,
    )
    val kove450rrEc = InstrumentProjectionProfile(
        transport = InstrumentTransport.EASYCONN_PXC,
        width = 1280,
        height = 640,
        fps = 30,
        label = "凯越 450RR · 车机互联",
        easyConnIdentity = EasyConnIdentityProfiles.easyConn,
        announcesMirrorState = true,
    )
    val ninebotFiveInch = InstrumentProjectionProfile(
        transport = InstrumentTransport.NINEBOT_RTP,
        width = 848,
        height = 480,
        fps = 20,
        label = "九号 5 寸 · RTP",
        ninebotModel = NinebotDisplayModel.FIVE_INCH,
    )
    val ninebotSevenInch = InstrumentProjectionProfile(
        transport = InstrumentTransport.NINEBOT_KCP,
        width = 1024,
        height = 600,
        fps = 25,
        label = "九号 7 寸 · KCP",
        ninebotModel = NinebotDisplayModel.SEVEN_INCH,
    )
    val ninebotFourThreeInch = InstrumentProjectionProfile(
        transport = InstrumentTransport.NINEBOT_JPEG_RTP,
        width = 480,
        height = 272,
        fps = 10,
        label = "九号 4.3 寸 · JPEG",
        ninebotModel = NinebotDisplayModel.FOUR_THREE_INCH,
    )

    fun forNinebot(model: NinebotDisplayModel): InstrumentProjectionProfile = when (model) {
        NinebotDisplayModel.FIVE_INCH -> ninebotFiveInch
        NinebotDisplayModel.SEVEN_INCH -> ninebotSevenInch
        NinebotDisplayModel.FOUR_THREE_INCH -> ninebotFourThreeInch
    }

    fun forSelection(selection: InstrumentSelection): InstrumentProjectionProfile = when (selection) {
        InstrumentSelection.GENERIC_PXC -> easyConnPxc
        InstrumentSelection.KOVE_450RR_EC -> kove450rrEc
        InstrumentSelection.NINEBOT_FIVE -> ninebotFiveInch
        InstrumentSelection.NINEBOT_SEVEN -> ninebotSevenInch
        InstrumentSelection.NINEBOT_FOUR_THREE -> ninebotFourThreeInch
    }

    fun selected(context: Context): InstrumentProjectionProfile =
        forSelection(InstrumentSelectionStore.load(context))

    fun resolvedCarLifeSource(context: Context): CarlifeSourceResolution {
        val selected = selected(context)
        return selected.ninebotModel?.let {
            CarlifeSourceResolutions.normalize(it.width, it.height)
        } ?: if (InstrumentSelectionStore.load(context) == InstrumentSelection.KOVE_450RR_EC) {
            CarlifeSourceResolutions.normalize(kove450rrEc.width, kove450rrEc.height)
        } else {
            VehicleDisplayProfileStore.load(context).sourceRequest
        }
    }

    fun syncSelectedCarLifeSource(
        context: Context,
        force: Boolean = false,
    ): CarlifeSourceResolution {
        val selection = InstrumentSelectionStore.load(context)
        val selected = forSelection(selection)
        val current = VehicleDisplayProfileStore.load(context)
        val fixed = selected.ninebotModel?.let {
            CarlifeSourceResolutions.normalize(it.width, it.height)
        } ?: if (selection == InstrumentSelection.KOVE_450RR_EC) {
            CarlifeSourceResolutions.normalize(selected.width, selected.height)
        } else {
            return current.sourceRequest
        }
        if (!force && InstrumentSelectionStore.isSourceInitialized(context, selection)) {
            return current.sourceRequest
        }
        if (current.sourceRequest != fixed || current.sourceFollowsReported) {
            VehicleDisplayProfileStore.save(
                context,
                current.copy(
                    sourceWidth = fixed.width,
                    sourceHeight = fixed.height,
                    sourceFollowsReported = false,
                ),
            )
        }
        InstrumentSelectionStore.markSourceInitialized(context, selection)
        return fixed
    }
}

object InstrumentSelectionStore {
    private const val PREFS = "qitou_instrument_selection"
    private const val KEY = "selected"
    private const val KEY_SOURCE_INITIALIZED = "source_initialized"

    fun load(context: Context): InstrumentSelection =
        InstrumentSelection.fromStorage(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null),
        )

    fun save(context: Context, selection: InstrumentSelection) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, selection.storageValue)
            .apply()
    }

    fun isSourceInitialized(context: Context, selection: InstrumentSelection): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SOURCE_INITIALIZED, null) == selection.storageValue

    fun markSourceInitialized(context: Context, selection: InstrumentSelection) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SOURCE_INITIALIZED, selection.storageValue)
            .apply()
    }
}

/**
 * Port of CarWithin's Ninebot 5-inch private RTP packetizer.
 * Video is sent to UDP 5012 and RTCP heartbeats to UDP 5013.
 */
internal class NinebotRtpPacketizer {
    var sequence: Int = 0
        private set

    fun writeFrame(
        annexB: ByteArray,
        timestampMs: Long,
        keyFrame: Boolean,
        sink: (ByteArray) -> Unit,
    ): Int {
        if (annexB.isEmpty()) return 0
        var sent = 0
        var offset = 0
        while (offset < annexB.size) {
            val size = minOf(CHUNK_SIZE, annexB.size - offset)
            val first = offset == 0
            val last = offset + size == annexB.size
            val packet = ByteArray(HEADER_SIZE + size)
            packet[0] = 0x90.toByte()
            packet[1] = (0x20 or if (last) 0x80 else 0).toByte()
            put16(packet, 2, sequence++ and 0xffff)
            put32(packet, 4, timestampMs)
            packet[15] = 1
            packet[17] = (
                (if (keyFrame) 1 else 2) or
                    (if (first) 0x10 else 0) or
                    (if (last) 0x08 else 0)
                ).toByte()
            val extension = ((timestampMs.toInt() and 0x3ff) or 0x400)
            packet[18] = extension.toByte()
            packet[19] = (extension ushr 8).toByte()
            annexB.copyInto(packet, destinationOffset = HEADER_SIZE, startIndex = offset, endIndex = offset + size)
            sink(packet)
            sent++
            offset += size
        }
        return sent
    }

    companion object {
        const val VIDEO_PORT = 5012
        const val CONTROL_PORT = 5013
        const val HEADER_SIZE = 20
        const val CHUNK_SIZE = 1380

        fun heartbeat(counter: Int): ByteArray = ByteArray(20).apply {
            this[0] = 0x85.toByte()
            this[1] = 0xcc.toByte()
            this[3] = 4
            for (index in 0 until 4) {
                this[12 + index] = (counter ushr (index * 8)).toByte()
            }
            this[16] = 2
        }

        fun bye(): ByteArray = byteArrayOf(0x80.toByte(), 0xcb.toByte(), 0, 0)

        fun heartbeatReply(packet: ByteArray): Int? {
            if (packet.size != 20 && packet.size != 24) return null
            if (packet.u8(0) != 0x85 || packet.u8(1) != 0xcc || packet.u8(2) != 0) return null
            if (packet.u8(3) != if (packet.size == 24) 5 else 4) return null
            if (packet.u8(4) != 0 ||
                packet.u8(5) != 0 ||
                packet.u8(6) != 0 ||
                packet.u8(7) != 1 ||
                packet.u8(8) != 0 ||
                packet.u8(9) != 0 ||
                packet.u8(10) != 0 ||
                packet.u8(11) != 0
            ) {
                return null
            }
            if (packet.u8(16) != 2 ||
                packet.u8(17) != 0 ||
                packet.u8(18) != 0 ||
                packet.u8(19) != 0
            ) {
                return null
            }
            return packet[12].toInt() and 0xff or
                ((packet[13].toInt() and 0xff) shl 8) or
                ((packet[14].toInt() and 0xff) shl 16) or
                ((packet[15].toInt() and 0xff) shl 24)
        }

        fun kcpConversation(packet: ByteArray): Long? {
            if (packet.size != 24 || heartbeatReply(packet) == null) return null
            return (packet[20].toLong() and 0xff) or
                ((packet[21].toLong() and 0xff) shl 8) or
                ((packet[22].toLong() and 0xff) shl 16) or
                ((packet[23].toLong() and 0xff) shl 24)
        }

        fun containsIdr(annexB: ByteArray): Boolean {
            var index = 0
            while (index + 3 < annexB.size) {
                val threeByteStart = annexB[index] == 0.toByte() &&
                    annexB[index + 1] == 0.toByte() &&
                    annexB[index + 2] == 1.toByte()
                val fourByteStart = annexB[index] == 0.toByte() &&
                    annexB[index + 1] == 0.toByte() &&
                    annexB[index + 2] == 0.toByte() &&
                    annexB[index + 3] == 1.toByte()
                val nalIndex = when {
                    fourByteStart -> index + 4
                    threeByteStart -> index + 3
                    else -> -1
                }
                if (nalIndex in annexB.indices) {
                    if (annexB[nalIndex].toInt() and 0x1f == 5) return true
                    index = nalIndex + 1
                } else {
                    index++
                }
            }
            return false
        }

        private fun put16(packet: ByteArray, offset: Int, value: Int) {
            packet[offset] = (value ushr 8).toByte()
            packet[offset + 1] = value.toByte()
        }

        private fun put32(packet: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 4) {
                packet[offset + index] = (value ushr (24 - index * 8)).toByte()
            }
        }

        private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xff
    }
}

/** CarWithin-compatible JPEG/RTP packetizer used by the Ninebot 4.3-inch profile. */
internal class NinebotJpegPacketizer(private val ssrc: Int) {
    private var sequence = 0
    private var packets = 0L
    private var octets = 0L

    fun writeFrame(
        jpeg: ByteArray,
        timestamp: Long,
        sink: (ByteArray) -> Unit,
    ): Int {
        require(jpeg.size >= 4) { "JPEG too short" }
        require(
            jpeg[0].toInt() and 0xff == 0xff &&
                jpeg[1].toInt() and 0xff == 0xd8 &&
                jpeg[jpeg.size - 2].toInt() and 0xff == 0xff &&
                jpeg[jpeg.size - 1].toInt() and 0xff == 0xd9,
        ) { "JPEG start/end markers are incomplete" }
        var sent = 0
        var offset = 0
        while (offset < jpeg.size) {
            val size = minOf(CHUNK_SIZE, jpeg.size - offset)
            val packet = ByteArray(HEADER_SIZE + size)
            packet[0] = 0x90.toByte()
            packet[1] = (0x20 or if (offset + size == jpeg.size) 0x80 else 0).toByte()
            put16(packet, 2, sequence++ and 0xffff)
            put32(packet, 4, timestamp)
            put32(packet, 8, ssrc.toLong() and 0xffff_ffffL)
            packet[15] = 1
            packet[17] = 1
            jpeg.copyInto(packet, destinationOffset = HEADER_SIZE, startIndex = offset, endIndex = offset + size)
            sink(packet)
            packets++
            octets += size
            sent++
            offset += size
        }
        return sent
    }

    fun bye(timestamp: Long, unixMillis: Long): ByteArray {
        val reason = "jlibrtp says bye bye!".toByteArray(StandardCharsets.US_ASCII)
        val byeLength = 44
        val packet = ByteArray(28 + byeLength)
        packet[0] = 0x80.toByte()
        packet[1] = 200.toByte()
        packet[3] = 6
        put32(packet, 4, ssrc.toLong() and 0xffff_ffffL)
        put32(packet, 8, unixMillis / 1_000L + 2_208_988_800L)
        put32(packet, 12, (unixMillis % 1_000L) * 0x1_0000_0000L / 1_000L)
        put32(packet, 16, timestamp)
        put32(packet, 20, packets)
        put32(packet, 24, octets)
        packet[28] = 0x81.toByte()
        packet[29] = 203.toByte()
        put16(packet, 30, byeLength / 4 - 1)
        put32(packet, 32, ssrc.toLong() and 0xffff_ffffL)
        packet[36] = reason.size.toByte()
        reason.copyInto(packet, destinationOffset = 37)
        return packet
    }

    companion object {
        const val VIDEO_PORT = 5012
        const val CONTROL_PORT = 5013
        const val HEADER_SIZE = 20
        const val CHUNK_SIZE = 1400

        data class HeartbeatReply(
            val counter: Int,
            val byteCount: Int,
        )

        fun heartbeat(counter: Int): ByteArray = ByteArray(16).apply {
            this[0] = 0x85.toByte()
            this[1] = 0xcc.toByte()
            this[3] = 3
            this[7] = 1
            this[8] = 'm'.code.toByte()
            this[9] = 'p'.code.toByte()
            this[10] = 'v'.code.toByte()
            for (index in 0 until 4) {
                this[12 + index] = (counter ushr (index * 8)).toByte()
            }
        }

        fun heartbeatReply(packet: ByteArray): HeartbeatReply? {
            if (packet.size != 16) return null
            if (packet[0].toInt() and 0xff != 0x85 ||
                packet[1].toInt() and 0xff != 0xcc ||
                packet[2].toInt() and 0xff != 0x00 ||
                packet[3].toInt() and 0xff != 0x03 ||
                packet[8].toInt() and 0xff != 'm'.code ||
                packet[9].toInt() and 0xff != 'p'.code ||
                packet[10].toInt() and 0xff != 'v'.code
            ) {
                return null
            }
            return HeartbeatReply(
                counter = readLe32(packet, 12),
                byteCount = packet.size,
            )
        }

        private fun put16(packet: ByteArray, offset: Int, value: Int) {
            packet[offset] = (value ushr 8).toByte()
            packet[offset + 1] = value.toByte()
        }

        private fun put32(packet: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 4) {
                packet[offset + index] = (value ushr (24 - index * 8)).toByte()
            }
        }

        private fun readLe32(packet: ByteArray, offset: Int): Int =
            packet[offset].toInt() and 0xff or
                ((packet[offset + 1].toInt() and 0xff) shl 8) or
                ((packet[offset + 2].toInt() and 0xff) shl 16) or
                ((packet[offset + 3].toInt() and 0xff) shl 24)
    }
}

/**
 * Mirrors NinebotDash's 4.3-inch heartbeat pacer. Older firmware can acknowledge the heartbeat
 * while its 5013 receive queue is still backed up; skipping the next one or two ticks lets it drain.
 */
internal class NinebotJpegHeartbeatPacer {
    private val sentAtByCounter = linkedMapOf<Int, Long>()
    private var counter = -1
    private var nextSendAt = 0L
    private var skipTicksRemaining = 0
    private var consecutiveBacklogReplies = 0
    private var lastDrainStartedAt = Long.MIN_VALUE / 2

    data class ReplyResult(
        val counter: Int,
        val rttMs: Long,
        val lagPackets: Int,
        val startedDrainSkipTicks: Int,
    )

    fun nextHeartbeat(now: Long): ByteArray? {
        if (now < nextSendAt) return null
        nextSendAt = now + TICK_MS
        if (skipTicksRemaining > 0) {
            skipTicksRemaining--
            return null
        }
        counter++
        sentAtByCounter[counter] = now
        while (sentAtByCounter.size > MAX_TRACKED_HEARTBEATS) {
            sentAtByCounter.remove(sentAtByCounter.keys.first())
        }
        return NinebotJpegPacketizer.heartbeat(counter)
    }

    fun recordReply(counter: Int, now: Long): ReplyResult? {
        val sentAt = sentAtByCounter.remove(counter) ?: return null
        val rttMs = (now - sentAt).coerceAtLeast(0L)
        // Older unanswered counters are packet loss, not packets ahead of this reply.
        val lagPackets = ((this.counter.toLong() - counter.toLong()) and 0xffff_ffffL)
            .takeIf { it < MAX_TRACKED_HEARTBEATS }?.toInt() ?: 0
        var startedDrainSkipTicks = 0

        if (lagPackets > 0 && rttMs >= BACKLOG_RTT_MS) {
            consecutiveBacklogReplies++
            if (consecutiveBacklogReplies >= DRAIN_TRIGGER_COUNT &&
                now - lastDrainStartedAt >= DRAIN_COOLDOWN_MS
            ) {
                startedDrainSkipTicks = lagPackets.coerceIn(1, MAX_DRAIN_SKIP_TICKS)
                skipTicksRemaining = startedDrainSkipTicks
                consecutiveBacklogReplies = 0
                lastDrainStartedAt = now
            }
        } else if (lagPackets == 0 || rttMs < CLEAN_RTT_MS) {
            consecutiveBacklogReplies = 0
        }

        return ReplyResult(
            counter = counter,
            rttMs = rttMs,
            lagPackets = lagPackets,
            startedDrainSkipTicks = startedDrainSkipTicks,
        )
    }

    companion object {
        private const val TICK_MS = 1_000L
        private const val MAX_TRACKED_HEARTBEATS = 16
        private const val BACKLOG_RTT_MS = 850L
        private const val CLEAN_RTT_MS = 750L
        private const val DRAIN_TRIGGER_COUNT = 3
        private const val MAX_DRAIN_SKIP_TICKS = 2
        private const val DRAIN_COOLDOWN_MS = 12_000L
    }
}

class NinebotOutput(
    private val profile: InstrumentProjectionProfile,
    private val pipeline: MiniVideoPipeline,
    private val route: MotoP2p.Route,
    private val log: (String) -> Unit,
    private val routeProvider: () -> MotoP2p.Route? = { route },
) {
    companion object {
        private const val JPEG_FRAME_INTERVAL_MS = 92L
        private val instanceLock = Any()
        @Volatile private var active: NinebotOutput? = null

        fun closeActive() {
            val previous = synchronized(instanceLock) {
                active.also { active = null }
            }
            previous?.shutdown(waitForWorker = true)
        }
    }

    private val running = AtomicBoolean(false)
    private val rtpPacketizer = NinebotRtpPacketizer()
    private val jpegPacketizer = NinebotJpegPacketizer(Random().nextInt())

    @Volatile private var videoSocket: NinebotUdpSocket? = null
    @Volatile private var controlSocket: NinebotUdpSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var lastTimestamp = 0L
    @Volatile private var encodedJpegFrames = 0L
    @Volatile private var lastJpegEncodedAt = 0L
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null

    val isRunning: Boolean get() = running.get()

    fun start() {
        synchronized(instanceLock) {
            val previous = active
            if (previous !== this) {
                previous?.shutdown(waitForWorker = true)
            }
            if (!running.compareAndSet(false, true)) return
            active = this
        }
        worker = thread(name = "ninebot-output", isDaemon = true) {
            runOutput()
        }
    }

    fun stop() {
        shutdown(waitForWorker = Thread.currentThread() !== worker)
    }

    private fun shutdown(waitForWorker: Boolean) {
        running.set(false)
        runCatching {
            val bye = if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                jpegPacketizer.bye(lastTimestamp, System.currentTimeMillis())
            } else {
                NinebotRtpPacketizer.bye()
            }
            controlSocket?.send(DatagramPacket(bye, bye.size))
        }
        runCatching { controlSocket?.close() }
        runCatching { videoSocket?.close() }
        closeJpegFrames()
        imageThread?.quitSafely()
        imageThread = null
        val currentWorker = worker
        currentWorker?.interrupt()
        if (waitForWorker && currentWorker !== null &&
            currentWorker !== Thread.currentThread()
        ) {
            runCatching { currentWorker.join(1_500L) }
        }
        if (worker === currentWorker) worker = null
        synchronized(instanceLock) {
            if (active === this) active = null
        }
    }

    private fun runOutput() {
        var failure: Throwable? = null
        try {
            val videoPort = if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                NinebotJpegPacketizer.VIDEO_PORT
            } else {
                NinebotRtpPacketizer.VIDEO_PORT
            }
            val controlPort = if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                NinebotJpegPacketizer.CONTROL_PORT
            } else {
                NinebotRtpPacketizer.CONTROL_PORT
            }
            var video = openSocket(videoPort)
            var control = try {
                openSocket(controlPort)
            } catch (error: Exception) {
                runCatching { video.close() }
                throw error
            }
            videoSocket = video
            controlSocket = control
            log(
                "[NINEBOT] ${profile.label} UDP ${route.localAddress.hostAddress}:" +
                    "$videoPort/$controlPort → ${route.remoteAddress.hostAddress}",
            )
            MiniState.setOutputSize(profile.width, profile.height, profile.label)
            MiniState.setPxc("${profile.label} · 等待车机回应", Stage.WAIT)

            var kcp = if (profile.transport == InstrumentTransport.NINEBOT_KCP) {
                negotiateKcp(control, video)?.also {
                    it.setNodelay(1, 10, 2, true)
                    it.setMtu(1400)
                    it.setWndSize(10240, 10240)
                    log("[NINEBOT] KCP conversation=${it.conv}")
                } ?: throw IllegalStateException("九号 7 寸未返回 KCP 会话")
            } else {
                null
            }

            val jpegFrames = if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                startJpegFrames()
            } else {
                pipeline.onBikeDataStart()
                null
            }

            val began = SystemClock.elapsedRealtime()
            var nextHeartbeat = began
            var nextStats = began + 10_000L
            var heartbeatCounter = 0
            val jpegHeartbeatPacer = NinebotJpegHeartbeatPacer()
            var heartbeatSession = NinebotHeartbeatSession(profile.transport, began)
            var attachedRoute: MotoP2p.Route? = route
            var nextRouteCheck = began
            var reopenSockets = false
            var nextJpegAt = began
            var lastPublishedState = ""
            var sentFrames = 0
            var sentPackets = 0
            var sentBytes = 0L
            var latestJpeg: ByteArray? = null
            var replies = 0
            val replyFormatsSeen = mutableSetOf<Int>()
            var noFrameWarned = false
            var transientNetworkFailures = 0
            var lastTransientNetworkLogAt = 0L
            var lastLoopAt = began
            var maxLoopGapMs = 0L
            var maxFrameSendMs = 0L

            fun publish(text: String, stage: Stage) {
                if (lastPublishedState == text) return
                lastPublishedState = text
                MiniState.setPxc(text, stage)
                MiniState.update(text)
            }

            fun reportTransientNetworkFailure(
                operation: String,
                error: Throwable,
                now: Long,
            ) {
                transientNetworkFailures++
                if (transientNetworkFailures == 1 ||
                    now - lastTransientNetworkLogAt >= 3_000L
                ) {
                    lastTransientNetworkLogAt = now
                    log(
                        "[NINEBOT] $operation 暂时受阻，保持会话等待网络恢复：" +
                            (error.message ?: error.javaClass.simpleName),
                    )
                    publish("${profile.label} · 网络暂时中断", Stage.WAIT)
                }
                // Re-resolve and bind the current route rather than keep using an obsolete socket.
                reopenSockets = true
            }

            fun markHeartbeatReply(reply: NinebotHeartbeatSession.Reply, packet: ByteArray) {
                replies++
                if (replyFormatsSeen.add(reply.bytes)) {
                    log(
                        "[NINEBOT] RTCP reply counter=${reply.counter} bytes=${reply.bytes} " +
                            "nativeProfile=${reply.compatible} header=" +
                            packet.take(24).joinToString("") { "%02x".format(it.toInt() and 0xff) },
                    )
                }
                if (transientNetworkFailures > 0) log("[NINEBOT] 车机心跳恢复")
                transientNetworkFailures = 0
            }

            while (running.get()) {
                val now = SystemClock.elapsedRealtime()
                val gap = now - lastLoopAt
                maxLoopGapMs = maxOf(maxLoopGapMs, gap)
                if (gap >= 2_000L) log("[NINEBOT] output loop paused ${gap}ms")
                lastLoopAt = now
                if (now >= nextRouteCheck) {
                    nextRouteCheck = now + 1_000L
                    val currentRoute = routeProvider()
                    if (currentRoute == null) {
                        if (attachedRoute != null) {
                            log("[NINEBOT] vehicle route lost; closing UDP sockets")
                            control.close()
                            video.close()
                        }
                        attachedRoute = null
                        publish("${profile.label} · 等待车机网络", Stage.WAIT)
                    } else if (attachedRoute != currentRoute || reopenSockets) {
                        control.close()
                        video.close()
                        attachedRoute = null
                        try {
                            video = openSocket(videoPort, currentRoute)
                            control = try {
                                openSocket(controlPort, currentRoute)
                            } catch (error: Exception) {
                                video.close()
                                throw error
                            }
                            videoSocket = video
                            controlSocket = control
                            if (profile.transport == InstrumentTransport.NINEBOT_KCP) {
                                kcp = negotiateKcp(control, video)?.also {
                                    it.setNodelay(1, 10, 2, true)
                                    it.setMtu(1400)
                                    it.setWndSize(10240, 10240)
                                } ?: throw IOException("KCP reconnect awaiting conversation")
                            }
                            attachedRoute = currentRoute
                            reopenSockets = false
                            heartbeatSession = NinebotHeartbeatSession(profile.transport, now)
                            nextHeartbeat = now
                            publish("${profile.label} · 等待新的车机回应", Stage.WAIT)
                            log("[NINEBOT] UDP rebound ${currentRoute.interfaceName} " +
                                "${currentRoute.localAddress.hostAddress} → ${currentRoute.remoteAddress.hostAddress}")
                        } catch (error: IOException) {
                            reportTransientNetworkFailure("UDP 重建", error, now)
                        }
                    }
                }
                if (attachedRoute == null || reopenSockets) {
                    Thread.sleep(100L)
                    continue
                }
                if (now >= nextHeartbeat) {
                    val heartbeat = if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                        jpegHeartbeatPacer.nextHeartbeat(now)
                    } else {
                        heartbeatCounter++
                        NinebotRtpPacketizer.heartbeat(heartbeatCounter)
                    }
                    if (heartbeat != null) {
                        try {
                            control.send(DatagramPacket(heartbeat, heartbeat.size))
                            val counter = (heartbeat[12].toInt() and 0xff) or
                                ((heartbeat[13].toInt() and 0xff) shl 8) or
                                ((heartbeat[14].toInt() and 0xff) shl 16) or
                                ((heartbeat[15].toInt() and 0xff) shl 24)
                            heartbeatSession.sent(counter, now)
                        } catch (error: IOException) {
                            if (!isTransientNetworkFailure(error)) throw error
                            reportTransientNetworkFailure("UDP 5013 心跳", error, now)
                        }
                    }
                    nextHeartbeat = now + 1_000L
                }

                val activeKcp = kcp
                if (activeKcp != null) {
                    try {
                        receiveKcpAcks(video, activeKcp)
                        activeKcp.update(now)
                    } catch (error: IOException) {
                        if (!isTransientNetworkFailure(error)) throw error
                        reportTransientNetworkFailure("KCP", error, now)
                    }
                    if (activeKcp.state < 0) {
                        reportTransientNetworkFailure("KCP", IOException("KCP session expired"), now)
                    }
                }

                repeat(8) {
                    val packet = DatagramPacket(ByteArray(2048), 2048)
                    try {
                        control.receive(packet)
                    } catch (_: java.net.SocketTimeoutException) {
                        return@repeat
                    } catch (error: IOException) {
                        if (!isTransientNetworkFailure(error)) throw error
                        reportTransientNetworkFailure("UDP 5013 接收", error, now)
                        return@repeat
                    }
                    val reply = ByteArray(packet.length).also {
                        packet.data.copyInto(it, endIndex = packet.length)
                    }
                    val matched = heartbeatSession.receive(reply, now) ?: return@repeat
                    markHeartbeatReply(matched, reply)
                    if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                        // NinebotDash also accepts the 20-byte generic reply in JPEG mode.
                        val pace = jpegHeartbeatPacer.recordReply(matched.counter, now)
                        if (pace != null && pace.startedDrainSkipTicks > 0) {
                            log(
                                "[NINEBOT] 4.3 寸 5013 心跳队列积压 " +
                                    "(${pace.lagPackets} 包，RTT ${pace.rttMs}ms)，" +
                                    "暂停 ${pace.startedDrainSkipTicks} 次心跳等待排空",
                            )
                        }
                    }
                }

                when (heartbeatSession.health(now)) {
                    NinebotHeartbeatSession.Health.WAITING ->
                        publish("${profile.label} · 等待车机回应", Stage.WAIT)
                    NinebotHeartbeatSession.Health.RESPONDING ->
                        publish("${profile.label} · 链路有回应，画面请看仪表", Stage.OK)
                    NinebotHeartbeatSession.Health.UNCONFIRMED ->
                        publish("${profile.label} · 通用心跳有回应，画面待确认", Stage.WAIT)
                    NinebotHeartbeatSession.Health.TIMED_OUT ->
                        publish("${profile.label} · 车机回应超时", Stage.WAIT)
                }

                if (profile.transport == InstrumentTransport.NINEBOT_JPEG_RTP) {
                    // Don't burst queued frames after a pause; keep the most recent image at 10fps.
                    jpegFrames?.poll()?.let { latestJpeg = it }
                    val jpeg = latestJpeg
                    if (jpeg != null && now >= nextJpegAt) {
                        nextJpegAt = now + 1_000L / profile.fps
                        val timestamp = System.currentTimeMillis() and 0xffff_ffffL
                        lastTimestamp = timestamp
                        try {
                            val sendStartedAt = SystemClock.elapsedRealtime()
                            val packets = jpegPacketizer.writeFrame(jpeg, timestamp) { packet ->
                                video.send(DatagramPacket(packet, packet.size))
                            }
                            maxFrameSendMs = maxOf(maxFrameSendMs,
                                SystemClock.elapsedRealtime() - sendStartedAt)
                            if (sentFrames == 0) {
                                log(
                                    "[NINEBOT] first 4.3 JPEG frame bytes=${jpeg.size} " +
                                        "packets=$packets",
                                )
                            }
                            sentPackets += packets
                            sentBytes += jpeg.size
                            sentFrames++
                        } catch (error: IOException) {
                            if (!isTransientNetworkFailure(error)) throw error
                            reportTransientNetworkFailure("UDP 5012 视频", error, now)
                        }
                    }
                    Thread.sleep(10L)
                } else {
                    pipeline.pollAccessUnit(if (activeKcp == null) 50 else 10)?.let { encoded ->
                        val frame = encoded.data
                        val timestamp = (SystemClock.elapsedRealtime() - began).coerceAtLeast(0L)
                        lastTimestamp = timestamp
                        val key = encoded.keyFrame || NinebotRtpPacketizer.containsIdr(frame)
                        try {
                            sentPackets += rtpPacketizer.writeFrame(
                                annexB = frame,
                                timestampMs = timestamp,
                                keyFrame = key,
                            ) { packet ->
                                if (activeKcp == null) {
                                    video.send(DatagramPacket(packet, packet.size))
                                } else {
                                    activeKcp.send(packet)
                                }
                            }
                            if (sentFrames == 0) {
                                log(
                                    "[NINEBOT] first H264 frame key=$key " +
                                        "bytes=${frame.size} packets=$sentPackets",
                                )
                            }
                            sentBytes += frame.size
                            sentFrames++
                        } catch (error: IOException) {
                            if (!isTransientNetworkFailure(error)) throw error
                            reportTransientNetworkFailure("UDP 5012 视频", error, now)
                        }
                    }
                }

                if (!noFrameWarned && sentFrames == 0 && now - began >= 5_000L) {
                    noFrameWarned = true
                    log("[NINEBOT] no encoded video frame after 5s")
                }

                if (now >= nextStats) {
                    val elapsed = (now - began).coerceAtLeast(1)
                    val kbps = sentBytes * 8.0 / elapsed
                    log(
                        String.format(
                            Locale.US,
                            "[NINEBOT] %s frames=%d packets=%d bitrate=%.1fkbps replies=%d " +
                                "encodedJpeg=%d health=%s loopGapMaxMs=%d sendMaxMs=%d jpegAgeMs=%d",
                            profile.label,
                            sentFrames,
                            sentPackets,
                            kbps,
                            replies,
                            encodedJpegFrames,
                            heartbeatSession.health(now),
                            maxLoopGapMs,
                            maxFrameSendMs,
                            if (lastJpegEncodedAt == 0L) -1 else now - lastJpegEncodedAt,
                        ),
                    )
                    maxLoopGapMs = 0L
                    maxFrameSendMs = 0L
                    nextStats = now + 10_000L
                }
            }
        } catch (error: InterruptedException) {
            // Normal stop.
        } catch (error: Exception) {
            failure = error
            if (running.get()) {
                log("[NINEBOT] failed: ${error.javaClass.simpleName}: ${error.message}")
            }
        } finally {
            val wasRunning = running.getAndSet(false)
            runCatching {
                if (failure != null && wasRunning) {
                    val reason = if (failure is java.net.BindException) {
                        "5012/5013 端口被其他投屏占用"
                    } else {
                        "投送失败"
                    }
                    MiniState.setPxc("${profile.label} · $reason", Stage.ERROR)
                    MiniState.update("${profile.label} · $reason")
                }
            }
            runCatching { controlSocket?.close() }
            runCatching { videoSocket?.close() }
            closeJpegFrames()
            imageThread?.quitSafely()
            imageThread = null
            controlSocket = null
            videoSocket = null
            synchronized(instanceLock) {
                if (active === this) active = null
            }
        }
    }

    private fun negotiateKcp(control: NinebotUdpSocket, video: NinebotUdpSocket): Kcp? {
        control.send(
            DatagramPacket(
                NinebotRtpPacketizer.heartbeat(0),
                20,
            ),
        )
        val bye = NinebotRtpPacketizer.bye()
        control.send(DatagramPacket(bye, bye.size))
        val deadline = SystemClock.elapsedRealtime() + 3_000L
        while (running.get() && SystemClock.elapsedRealtime() < deadline) {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            try {
                control.receive(packet)
            } catch (_: java.net.SocketTimeoutException) {
                Thread.sleep(10L)
                continue
            }
            val reply = ByteArray(packet.length).also {
                packet.data.copyInto(it, endIndex = packet.length)
            }
            val conversation = NinebotRtpPacketizer.kcpConversation(reply) ?: continue
            return Kcp(conversation) { data, size ->
                video.send(DatagramPacket(data, size))
            }
        }
        return null
    }

    private fun receiveKcpAcks(video: NinebotUdpSocket, kcp: Kcp) {
        repeat(16) {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            try {
                video.receive(packet)
            } catch (_: java.net.SocketTimeoutException) {
                return@repeat
            }
            val reply = ByteArray(packet.length).also {
                packet.data.copyInto(it, endIndex = packet.length)
            }
            kcp.input(reply)
        }
    }

    private fun startJpegFrames(): ArrayBlockingQueue<ByteArray> {
        val queue = ArrayBlockingQueue<ByteArray>(1)
        val thread = HandlerThread("ninebot-jpeg").apply { start() }
        val reader = ImageReader.newInstance(
            profile.width,
            profile.height,
            PixelFormat.RGBA_8888,
            2,
        )
        var lastFrameAt = 0L
        var firstEncodedFrame = true
        reader.setOnImageAvailableListener({ source ->
            if (!running.get()) return@setOnImageAvailableListener
            val image = runCatching { source.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameAt < JPEG_FRAME_INTERVAL_MS) {
                    return@setOnImageAvailableListener
                }
                lastFrameAt = now
                val jpeg = imageToJpeg(image)
                encodedJpegFrames++
                lastJpegEncodedAt = now
                if (firstEncodedFrame) {
                    firstEncodedFrame = false
                    log("[NINEBOT] first JPEG encoded bytes=${jpeg.size}")
                }
                queue.clear()
                queue.offer(jpeg)
            } catch (error: Exception) {
                log("[NINEBOT] JPEG frame failed: ${error.message}")
            } finally {
                image.close()
            }
        }, Handler(thread.looper))
        imageThread = thread
        imageReader = reader
        pipeline.configureFrameSurface(
            width = profile.width,
            height = profile.height,
            surface = reader.surface,
        )
        MiniState.updateEncoderCodec("Ninebot JPEG · 480×272")
        return queue
    }

    @Synchronized
    private fun closeJpegFrames() {
        val reader = imageReader ?: return
        imageReader = null
        pipeline.clearFrameSurface(reader.surface) { runCatching { reader.close() } }
    }

    private fun imageToJpeg(image: Image): ByteArray {
        val plane = image.planes.first()
        val buffer = plane.buffer.also { it.rewind() }
        require(plane.pixelStride == 4) { "unsupported RGBA pixel stride ${plane.pixelStride}" }
        val rowPixels = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowPixels, profile.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        val outputBitmap = if (rowPixels == profile.width) {
            padded
        } else {
            Bitmap.createBitmap(padded, 0, 0, profile.width, profile.height).also {
                padded.recycle()
            }
        }
        return try {
            ByteArrayOutputStream(32 * 1024).use { output ->
                check(outputBitmap.compress(Bitmap.CompressFormat.JPEG, 80, output)) {
                    "JPEG compression failed"
                }
                output.toByteArray()
            }
        } finally {
            outputBitmap.recycle()
        }
    }

    private fun isTransientNetworkFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is java.net.SocketTimeoutException) return true
            val message = current.message.orEmpty()
            if (message.contains("ENETUNREACH", ignoreCase = true) ||
                message.contains("EHOSTUNREACH", ignoreCase = true) ||
                message.contains("ENETDOWN", ignoreCase = true) ||
                message.contains("ENETRESET", ignoreCase = true) ||
                message.contains("ECONNRESET", ignoreCase = true) ||
                message.contains("ECONNREFUSED", ignoreCase = true) ||
                message.contains("EPIPE", ignoreCase = true) ||
                message.contains("network is unreachable", ignoreCase = true) ||
                message.contains("network is down", ignoreCase = true) ||
                message.contains("host is unreachable", ignoreCase = true) ||
                message.contains("connection refused", ignoreCase = true) ||
                message.contains("broken pipe", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun openSocket(port: Int, currentRoute: MotoP2p.Route = route): NinebotUdpSocket =
        NinebotUdpSocket.open(
            local = InetSocketAddress(currentRoute.localAddress, port),
            remote = InetSocketAddress(currentRoute.remoteAddress, port),
        ) { socket ->
            currentRoute.network?.bindSocket(socket)
        }

}
