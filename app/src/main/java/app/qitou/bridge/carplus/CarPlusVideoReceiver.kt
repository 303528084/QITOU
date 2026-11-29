// SPDX-License-Identifier: AGPL-3.0-or-later
// CarLife HU-side receiver adapted from CarPToCarL (MIT, Copyright (c) 2026 lizhihua).
package app.qitou.bridge.carplus

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.view.Surface
import app.qitou.bridge.MiniState
import app.qitou.bridge.MotoP2p
import app.qitou.bridge.ProcessNetworkBinding
import app.qitou.bridge.Stage
import app.qitou.bridge.aa.AaLog
import app.qitou.bridge.aa.VideoDecoder
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * Connects to an installed phone-side CarLife host's local sender and feeds its
 * H.264 stream into the
 * same decoder-to-compositor path previously used by Android Auto.
 */
class CarPlusVideoReceiver(
    private val context: Context,
    private val surface: Surface,
    private val log: (String) -> Unit,
    private val requestedWidth: Int = 1280,
    private val requestedHeight: Int = 720,
    private val requestedFps: Int = app.qitou.bridge.VideoFrameRate.MAX_FPS,
    private val onFps: (Int) -> Unit = {},
    private val onVideoSize: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val onReady: () -> Unit = {},
    private val onSessionEnded: () -> Unit = {},
    private val onAudioPacket: (isTts: Boolean, pcm: ByteArray, sampleRate: Int, channels: Int) -> Unit =
        { _, _, _, _ -> },
) : CarLifeReceiver {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 600
        private const val DISCOVERY_TIMEOUT_MS = 30_000L
        private const val VERSION_TIMEOUT_MS = 15_000L
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        private const val MAX_AUDIO_BYTES = 2 * 1024 * 1024
        private const val STARTUP_TIMEOUT_MS = 75_000L
    }

    private val running = AtomicBoolean(false)
    private val sessionDown = AtomicBoolean(false)
    private val sockets = ConcurrentHashMap<Int, Socket>()
    private val sessionLock = Any()
    private val generation = AtomicLong()
    private val workerGeneration = ThreadLocal<Long>()
    @Volatile private var senderAddr: String? = null
    private val writeLock = Any()
    private val touchLock = ReentrantLock()
    private val touchReady = touchLock.newCondition()
    private val touchQueue = ArrayDeque<TouchEvent>()
    @Volatile private var cmdOut: OutputStream? = null
    @Volatile private var touchOut: OutputStream? = null
    @Volatile private var touchWorker: Thread? = null
    @Volatile private var videoDead = false
    @Volatile private var versionMatched = false
    @Volatile private var authResultReceived = false
    @Volatile private var featureConfigAcked = false
    @Volatile private var starterScheduled = false
    @Volatile private var readyFired = false
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastFrameNudgeAt = 0L
    @Volatile private var lastTouchProbeAt = 0L
    @Volatile private var touchMissLogged = false
    @Volatile private var startupWarned = false
    @Volatile private var probeMissLogged = false
    @Volatile private var lastFpsLogAt = 0L

    private val decoder = VideoDecoder().apply {
        fallbackWidth = requestedWidth
        fallbackHeight = requestedHeight
        dimensionsListener = object : app.qitou.bridge.aa.VideoDimensionsListener {
            override fun onVideoDimensionsChanged(width: Int, height: Int) {
                log("[CAR+] stream ${width}x$height")
                MiniState.setCar("CarLife 画面 ${width}×$height", Stage.WAIT)
                onVideoSize(width, height)
            }
        }
        onFpsChanged = { fps ->
            onFps(fps)
            if (fps > 0) {
                val now = SystemClock.elapsedRealtime()
                if (lastFpsLogAt == 0L || now - lastFpsLogAt >= 10_000L) {
                    lastFpsLogAt = now
                    log("[CAR+] decode fps=$fps")
                }
            }
            if (fps >= 5 && !readyFired) {
                readyFired = true
                log(
                    "[CAR+] steady video reached (fps=$fps) — " +
                        if (MiniState.localCarLife) {
                            "starting local CarLife presentation"
                        } else {
                            "starting bike hand-off"
                        },
                )
                MiniState.setCar("CarLife 画面稳定 · $fps fps", Stage.OK)
                onReady()
            }
        }
    }

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        AaLog.sink = log
        decoder.setSurface(surface)
        MiniState.update(fps = 0)
        MiniState.setCar("正在等待 CarLife 画面", Stage.WAIT)
        MiniState.setAudio("等待 9240/9241 音频", Stage.WAIT)
        startTouchWorker()
        thread(name = "carplus-session", isDaemon = true) {
            val startedAt = SystemClock.elapsedRealtime()
            while (running.get()) {
                var established = false
                try {
                    established = connectSession()
                    if (established) {
                        startupWarned = false
                        waitForSession()
                    } else if (!startupWarned &&
                        SystemClock.elapsedRealtime() - startedAt > STARTUP_TIMEOUT_MS
                    ) {
                        startupWarned = true
                        log(
                            "[CAR+] local CarLife ports did not appear — " +
                                "tap 开始连接 on the phone CarConnect page",
                        )
                        MiniState.setCar(
                            when {
                                CarPlusLauncher.canUseHonorLocalPresentation(context) ->
                                    "请在荣耀车联中点击“开始连接”"
                                CarPlusLauncher.canUseVivoLocalPresentation(context) ->
                                    "请在 vivo 车联中点击“开始连接”"
                                CarPlusLauncher.canUseXiaomiCarWith(context) ->
                                    "请在小米 CarWith 中点击“CarLife 连接”"
                                else ->
                                    "未找到手机车联 CarLife 服务，请完成 CarLife 无线连接"
                            },
                            Stage.ERROR,
                        )
                    }
                } catch (error: Exception) {
                    if (running.get()) log("[CAR+] bridge retry: ${error.message}")
                } finally {
                    closeSession()
                    MiniState.update(fps = 0)
                    when {
                        !running.get() -> MiniState.setCar("已停止", Stage.OFF)
                        established -> MiniState.setCar("CarLife 连接中断，正在重连", Stage.ERROR)
                        startupWarned && CarPlusLauncher.canUseHonorLocalPresentation(context) ->
                            MiniState.setCar(
                                "荣耀车联未进入投送状态，请重新打开连接页",
                                Stage.ERROR,
                            )
                        startupWarned && CarPlusLauncher.canUseVivoLocalPresentation(context) ->
                            MiniState.setCar(
                                "vivo 车联未进入投送状态，请重新打开连接页",
                                Stage.ERROR,
                            )
                        startupWarned && CarPlusLauncher.canUseXiaomiCarWith(context) ->
                            MiniState.setCar(
                                "请在小米 CarWith 中点击“CarLife 连接”",
                                Stage.ERROR,
                            )
                        CarPlusLauncher.canUseHonorLocalPresentation(context) -> MiniState.setCar(
                            "荣耀车联 · 等待点击“开始连接”",
                            Stage.WAIT,
                        )
                        CarPlusLauncher.canUseVivoLocalPresentation(context) -> MiniState.setCar(
                            "vivo 车联 · 等待点击“开始连接”",
                            Stage.WAIT,
                        )
                        CarPlusLauncher.canUseXiaomiCarWith(context) -> MiniState.setCar(
                            "小米 CarWith · 等待点击“CarLife 连接”",
                            Stage.WAIT,
                        )
                        else -> MiniState.setCar("等待手机车联 CarLife 服务", Stage.WAIT)
                    }
                }
                if (running.get()) Thread.sleep(1_500)
            }
        }
    }

    override fun stop() {
        if (!running.getAndSet(false)) return
        closeSession()
        try { decoder.stop("CarPlusVideoReceiver.stop") } catch (_: Exception) {}
    }

    override fun sendTouch(action: Int, x: Int, y: Int) {
        if (!running.get()) return
        val type = when (action) {
            0 -> CarPlusProtocol.TOUCH_DOWN
            1 -> CarPlusProtocol.TOUCH_UP
            else -> CarPlusProtocol.TOUCH_MOVE
        }
        enqueueTouch(TouchEvent(type, action, x, y))
    }

    /** Composite CarLife action carrying an Android pointer id in the high byte. */
    override fun sendTouchComposite(actionCode: Int, x: Int, y: Int) {
        if (!running.get()) return
        enqueueTouch(TouchEvent(CarPlusProtocol.TOUCH_ACTION, actionCode, x, y))
    }

    private fun enqueueTouch(event: TouchEvent) {
        touchLock.withLock {
            if (isMove(event)) {
                val tail = touchQueue.lastOrNull()
                if (tail != null && isMove(tail)) {
                    tail.x = event.x
                    tail.y = event.y
                    return
                }
            }
            if (touchQueue.size >= 12) {
                val move = touchQueue.firstOrNull(::isMove)
                if (move != null) touchQueue.remove(move) else if (touchQueue.isNotEmpty()) {
                    touchQueue.removeFirst()
                }
            }
            touchQueue.addLast(event)
            touchReady.signalAll()
        }
    }

    private fun isMove(event: TouchEvent): Boolean =
        event.serviceType == CarPlusProtocol.TOUCH_MOVE ||
            (event.serviceType == CarPlusProtocol.TOUCH_ACTION &&
                (event.actionCode and 0xff) == 2)

    private fun connectSession(): Boolean {
        closeSession()
        val addresses = senderAddresses()
        if (!probeMissLogged) {
            log("[CAR+] probing phone-side CarLife ports on ${addresses.joinToString("/")}…")
        }
        MiniState.setCar(
            when {
                CarPlusLauncher.canUseHonorLocalPresentation(context) ->
                    "荣耀车联 · 等待点击“开始连接”"
                CarPlusLauncher.canUseVivoLocalPresentation(context) ->
                    "vivo 车联 · 等待点击“开始连接”"
                CarPlusLauncher.canUseXiaomiCarWith(context) ->
                    "小米 CarWith · 等待点击“CarLife 连接”"
                else -> "正在寻找手机车联 CarLife 服务"
            },
            Stage.WAIT,
        )

        val budget = CarLifeProbeBudget(DISCOVERY_TIMEOUT_MS, SystemClock::elapsedRealtime)
        for (address in addresses) {
            if (!running.get() || budget.remainingMs() == 0L) break
            synchronized(sessionLock) {
                if (!running.get()) return false
                sessionDown.set(false)
                versionMatched = false
                authResultReceived = false
                featureConfigAcked = false
                starterScheduled = false
                readyFired = false
                videoDead = false
                lastFrameAt = 0L
                lastFrameNudgeAt = 0L
            }
            try {
                if (connectSessionAt(address, budget)) return true
            } catch (error: Exception) {
                if (running.get() && !probeMissLogged) {
                    log("[CAR+] sender $address unavailable: ${error.javaClass.simpleName}")
                }
            }
            closeSession()
        }
        probeMissLogged = true
        return false
    }

    private fun connectSessionAt(address: String, budget: CarLifeProbeBudget): Boolean {
        val epoch = generation.get()
        // All channels in this candidate session belong to the same local address.
        for (port in CarPlusProtocol.PORTS) {
            if (!sessionActive(epoch)) return false
            try {
                val socket = connectSender(address, port, budget.timeoutMs(CONNECT_TIMEOUT_MS))
                installSocket(port, socket, epoch)
            } catch (error: Exception) {
                if (port == CarPlusProtocol.PORT_CMD) throw error
                // Optional channels may appear later; retry them only after protocol matching.
            }
        }

        val cmd = sockets[CarPlusProtocol.PORT_CMD] ?: return false
        cmdOut = cmd.getOutputStream()
        touchOut = sockets[CarPlusProtocol.PORT_TOUCH]?.getOutputStream()
        probeMissLogged = false
        log("[CAR+] connected to phone-side CarLife engine")
        MiniState.setCar(
            "${CarPlusLauncher.connectedHostLabel(context)}已连接，正在等待桌面",
            Stage.WAIT,
        )

        sessionThread("carplus-cmd") {
            readCommands(cmd.getInputStream())
        }
        sockets[CarPlusProtocol.PORT_VIDEO]?.let { video ->
            sessionThread("carplus-video") {
                readVideo(video)
            }
        }
        videoDead = sockets[CarPlusProtocol.PORT_VIDEO] == null
        sockets[CarPlusProtocol.PORT_MEDIA]?.let { media ->
            sessionThread("carplus-audio-media") { drainAudio(media, "media") }
        }
        sockets[CarPlusProtocol.PORT_TTS]?.let { tts ->
            sessionThread("carplus-audio-tts") { drainAudio(tts, "tts") }
        }
        sessionThread("carplus-heartbeat") { heartbeatLoop() }
        sessionThread("carplus-video-watch") { videoWatchdog() }
        sessionThread("carplus-touch-watch") { touchWatchdog() }
        sessionThread("carplus-audio-watch") { audioWatchdog() }

        val deadline = SystemClock.elapsedRealtime() + minOf(VERSION_TIMEOUT_MS, budget.remainingMs())
        while (running.get() && !sessionDown.get() && !versionMatched &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            send(CarPlusProtocol.HU_PROTOCOL_VERSION, CarPlusProtocol.version())
            Thread.sleep(minOf(1_200L, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1)))
        }
        if (!versionMatched) {
            if (!probeMissLogged) {
                log("[CAR+] version negotiation failed at $address; trying next local address")
            }
            return false
        }
        synchronized(sessionLock) {
            if (!sessionActive(epoch)) return false
            senderAddr = address
        }
        log("[CAR+] CarLife protocol 3.0 matched at $address")
        MiniState.setCar("CarLife 协议已匹配", Stage.WAIT)
        return true
    }

    private fun waitForSession() {
        while (sessionActive()) {
            Thread.sleep(500)
        }
        log("[CAR+] CarLife session ended")
        if (running.get()) onSessionEnded()
    }

    private fun readCommands(input: InputStream) {
        val data = DataInputStream(input)
        try {
            while (sessionActive()) {
                val header = ByteArray(8)
                data.readFully(header)
                val length = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
                val type = readU32(header, 4)
                if (length < 0 || length > MAX_FRAME_BYTES) throw IllegalStateException("bad command length $length")
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                synchronized(sessionLock) {
                    if (!sessionActive()) return
                    handleCommand(type, payload)
                }
            }
        } catch (error: Exception) {
            if (sessionActive()) log("[CAR+] control channel closed: ${error.message}")
        } finally {
            synchronized(sessionLock) {
                if (sessionActive()) sessionDown.set(true)
            }
        }
    }

    private fun handleCommand(type: Int, payload: ByteArray) {
        when (type) {
            CarPlusProtocol.MD_VERSION_MATCH -> {
                versionMatched = true
                send(CarPlusProtocol.HU_STATISTICS, CarPlusProtocol.statistics())
            }
            CarPlusProtocol.MD_INFO -> {
                log("[CAR+] phone CarLife sender identified (${payload.size} bytes)")
                send(
                    CarPlusProtocol.HU_INFO,
                    CarPlusProtocol.headUnitInfo("${requestedWidth}x$requestedHeight"),
                )
                scheduleFeatureAndEncoder()
            }
            CarPlusProtocol.MD_AUTHEN_RESPONSE -> {
                log("[CAR+] HU authentication challenge answered (${payload.size} bytes)")
                send(CarPlusProtocol.HU_AUTHEN_RESULT, CarPlusProtocol.authenResult(true))
            }
            CarPlusProtocol.MD_AUTHEN_RESULT -> {
                authResultReceived = true
                log("[CAR+] HU authentication accepted (${payload.size} bytes)")
                send(CarPlusProtocol.HU_AUTHEN_ACK, ByteArray(0))
            }
            CarPlusProtocol.MD_MODULE_STATUS -> {
                val modules = CarPlusProtocol.parseModuleStatus(payload)
                if (modules.isNotEmpty() && modules.any { it.second == 0 }) {
                    send(CarPlusProtocol.HU_MODULE_CONTROL, CarPlusProtocol.moduleControl(modules.map { it.first }))
                }
            }
            CarPlusProtocol.MD_FEATURE_CONFIG -> {
                log("[CAR+] CarLife host requested feature configuration")
                send(CarPlusProtocol.HU_FEATURE_CONFIG, CarPlusProtocol.featureConfig())
            }
            CarPlusProtocol.MD_FEATURE_CONFIG_DONE -> {
                featureConfigAcked = true
                log("[CAR+] CarLife host accepted feature configuration")
            }
            CarPlusProtocol.MD_VIDEO_ENC_INIT -> {
                val fields = CarPlusProtocol.readVarints(payload)
                val width = fields[1]?.toInt() ?: requestedWidth
                val height = fields[2]?.toInt() ?: requestedHeight
                val fps = fields[3]?.toInt()?.takeIf { it > 0 } ?: requestedFps
                log("[CAR+] encoder confirmed ${width}x$height@$fps")
                send(CarPlusProtocol.VIDEO_ENC_START, ByteArray(0))
            }
            CarPlusProtocol.VIDEO_ENC_DONE -> sendEncoderInit()
            in CarPlusProtocol.MD_IGNORED_IDS -> Unit
            else -> log(
                "[CAR+] command 0x${type.toString(16)} (${payload.size} bytes) " +
                    if (authResultReceived) "" else "[handshake]",
            )
        }
    }

    private fun scheduleFeatureAndEncoder() {
        if (!starterScheduled) {
            starterScheduled = true
            sessionThread("carplus-init") {
                Thread.sleep(250)
                if (!sessionActive()) return@sessionThread
                send(CarPlusProtocol.HU_FEATURE_CONFIG, CarPlusProtocol.featureConfig())
                val deadline = SystemClock.elapsedRealtime() + 3_000
                while (sessionActive() && !featureConfigAcked && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(50)
                }
                sendEncoderInit()
            }
        }
    }

    private fun sendEncoderInit() {
        if (!sessionActive()) return
        log("[CAR+] requesting ${requestedWidth}x$requestedHeight@$requestedFps video")
        send(
            CarPlusProtocol.HU_VIDEO_ENC_INIT,
            CarPlusProtocol.videoEncoderInfo(requestedWidth, requestedHeight, requestedFps),
        )
    }

    private fun readVideo(socket: Socket) {
        val data = DataInputStream(socket.getInputStream())
        try {
            while (sessionActive()) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                if (length < 0 || length > MAX_FRAME_BYTES) {
                    log("[CAR+] invalid video frame length=$length")
                    break
                }
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                if (length > 0) {
                    synchronized(sessionLock) {
                        if (!sessionActive()) return
                        lastFrameAt = SystemClock.elapsedRealtime()
                        decoder.decode(payload, 0, payload.size)
                    }
                }
            }
        } catch (error: Exception) {
            if (sessionActive()) log("[CAR+] video channel closed: ${error.message}")
        } finally {
            synchronized(sessionLock) {
                if (sessionActive() && sockets[CarPlusProtocol.PORT_VIDEO] === socket) videoDead = true
            }
            runCatching { socket.close() }
        }
    }

    private fun drainAudio(socket: Socket, label: String) {
        val data = DataInputStream(socket.getInputStream())
        val isTts = label == "tts"
        var sampleRate = if (isTts) 16_000 else 48_000
        var channels = if (isTts) 1 else 2
        try {
            while (sessionActive()) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                val type = readU32(header, 8)
                if (length < 0 || length > MAX_AUDIO_BYTES) break
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                if (type == 0x30001 || type == 0x40001) {
                    parseAudioInit(payload)?.let { (rate, channelConfig, bits) ->
                        if (rate in 8_000..96_000) sampleRate = rate
                        channels = if (channelConfig == 1) 1 else 2
                        log("[CAR+] $label PCM ${sampleRate}Hz ${channels}ch ${bits}bit")
                    }
                } else if (type == 0x30006 || type == 0x40003) {
                    synchronized(sessionLock) {
                        if (!sessionActive()) return
                        if (payload.isNotEmpty()) onAudioPacket(isTts, payload, sampleRate, channels)
                    }
                }
            }
        } catch (error: Exception) {
            if (sessionActive()) log("[CAR+] $label audio channel closed: ${error.message}")
            if (sessionActive()) {
                MiniState.setAudio("$label 音频中断，正在重连", Stage.ERROR)
            }
        } finally {
            val port = if (isTts) CarPlusProtocol.PORT_TTS else CarPlusProtocol.PORT_MEDIA
            sockets.remove(port, socket)
            runCatching { socket.close() }
        }
    }

    private fun parseAudioInit(payload: ByteArray): Triple<Int, Int, Int>? {
        if (payload.isEmpty()) return null
        var sampleRate = 0
        var channelConfig = 0
        var sampleFormat = 16
        var index = 0
        while (index < payload.size) {
            val tag = payload[index++].toInt() and 0xff
            if (tag and 7 != 0) return null
            var value = 0
            var shift = 0
            while (index < payload.size) {
                val byte = payload[index++].toInt() and 0xff
                value = value or ((byte and 0x7f) shl shift)
                shift += 7
                if (byte and 0x80 == 0) break
            }
            when (tag ushr 3) {
                1 -> sampleRate = value
                2 -> channelConfig = value
                3 -> sampleFormat = value
            }
        }
        if (sampleRate !in 8_000..96_000) sampleRate = 48_000
        if (channelConfig <= 0) channelConfig = 2
        if (sampleFormat != 8 && sampleFormat != 16) sampleFormat = 16
        return Triple(sampleRate, channelConfig, sampleFormat)
    }

    private fun videoWatchdog() {
        while (sessionActive()) {
            Thread.sleep(2_000)
            val now = SystemClock.elapsedRealtime()
            if (versionMatched && lastFrameAt > 0 && now - lastFrameAt > 12_000 &&
                now - lastFrameNudgeAt > 8_000
            ) {
                lastFrameNudgeAt = now
                log("[CAR+] video stalled — re-requesting encoder")
                sendEncoderInit()
            }
            if (!sessionActive()) return
            if (!videoDead) continue
            videoDead = false
            val old = sockets.remove(CarPlusProtocol.PORT_VIDEO)
            try { old?.close() } catch (_: Exception) {}
            try {
                val socket = connectSessionChannel(CarPlusProtocol.PORT_VIDEO)
                installSocket(CarPlusProtocol.PORT_VIDEO, socket)
                sessionThread("carplus-video") { readVideo(socket) }
                log("[CAR+] video channel reconnected")
                sendEncoderInit()
            } catch (error: Exception) {
                synchronized(sessionLock) {
                    if (!sessionActive()) return
                    MiniState.setCar("视频端口重连失败，继续重试", Stage.ERROR)
                    videoDead = true
                }
            }
        }
    }

    private fun audioWatchdog() {
        while (sessionActive()) {
            ensureAudioChannel(CarPlusProtocol.PORT_MEDIA, "media")
            ensureAudioChannel(CarPlusProtocol.PORT_TTS, "tts")
            Thread.sleep(2_000)
        }
    }

    private fun ensureAudioChannel(port: Int, label: String) {
        if (!sessionActive()) return
        val current = sockets[port]
        if (current != null && !current.isClosed) return
        runCatching { current?.close() }
        try {
            val socket = connectSessionChannel(port)
            installSocket(port, socket)
            sessionThread("carplus-audio-$label") {
                drainAudio(socket, label)
            }
            log("[CAR+] $label audio channel connected :$port")
            MiniState.setAudio("$label 音频通道已连接", Stage.WAIT)
        } catch (_: Exception) {
            // 9240/9241 appear with the rest of the receiver; retry without flooding the log.
        }
    }

    /** Some CarLife hosts expose 9340 only after their encoder/session becomes ready. */
    private fun touchWatchdog() {
        while (sessionActive()) {
            if (touchOut == null) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastTouchProbeAt >= 1_000L) {
                    lastTouchProbeAt = now
                    try {
                        val socket = connectSessionChannel(CarPlusProtocol.PORT_TOUCH)
                        synchronized(sessionLock) {
                            installSocket(CarPlusProtocol.PORT_TOUCH, socket)
                            touchOut = socket.getOutputStream()
                        }
                        touchMissLogged = false
                        log("[CAR+] touch channel ready :${CarPlusProtocol.PORT_TOUCH}")
                    } catch (_: Exception) {
                    }
                }
            }
            Thread.sleep(500)
        }
    }

    private fun startTouchWorker() {
        if (touchWorker?.isAlive == true) return
        touchWorker = thread(name = "carplus-touch-send", isDaemon = true) {
            while (running.get()) {
                var event: TouchEvent? = null
                touchLock.withLock {
                    if (touchQueue.isEmpty()) touchReady.await(300, TimeUnit.MILLISECONDS)
                    if (touchQueue.isNotEmpty()) event = touchQueue.removeFirst()
                }
                val e = event ?: continue
                sendTouchNow(e)
            }
        }
    }

    private fun sendTouchNow(event: TouchEvent) {
        val target = synchronized(sessionLock) {
            val socket = sockets[CarPlusProtocol.PORT_TOUCH]
            val output = touchOut
            if (socket == null || output == null) null else socket to output
        }
        if (target == null) {
            if (!touchMissLogged) {
                touchMissLogged = true
                log("[CAR+] touch channel not open yet — waiting for CarLife :9340")
            }
            return
        }
        val payload = if (event.serviceType == CarPlusProtocol.TOUCH_ACTION) {
            CarPlusProtocol.touch(event.actionCode, event.x, event.y)
        } else {
            CarPlusProtocol.touchPoint(event.x, event.y)
        }
        val (socket, out) = target
        try {
            synchronized(writeLock) {
                out.write(CarPlusProtocol.command(event.serviceType, payload))
                out.flush()
            }
        } catch (error: Exception) {
            log("[CAR+] touch write failed: ${error.message}")
            synchronized(sessionLock) {
                if (touchOut === out) touchOut = null
                if (sockets[CarPlusProtocol.PORT_TOUCH] === socket) {
                    sockets.remove(CarPlusProtocol.PORT_TOUCH)
                }
            }
            runCatching { socket.close() }
        }
    }

    private fun heartbeatLoop() {
        try {
            while (sessionActive()) {
                Thread.sleep(1_000)
                send(CarPlusProtocol.HEARTBEAT, ByteArray(0))
            }
        } catch (_: Exception) {
        }
    }

    private fun send(type: Int, payload: ByteArray): Boolean = synchronized(sessionLock) {
        if (!sessionActive()) return false
        val output = cmdOut ?: return false
        return try {
            synchronized(writeLock) {
                output.write(CarPlusProtocol.command(type, payload))
                output.flush()
            }
            true
        } catch (error: Exception) {
            if (sessionActive()) log("[CAR+] send 0x${type.toString(16)} failed: ${error.message}")
            false
        }
    }

    private fun closeSession() = synchronized(sessionLock) {
        sessionDown.set(true)
        generation.incrementAndGet()
        senderAddr = null
        cmdOut = null
        touchOut = null
        touchLock.withLock {
            touchQueue.clear()
            touchReady.signalAll()
        }
        for ((_, socket) in sockets) {
            try { socket.close() } catch (_: Exception) {}
        }
        sockets.clear()
    }

    private fun sessionActive(epoch: Long = workerGeneration.get() ?: generation.get()): Boolean =
        running.get() && !sessionDown.get() && epoch == generation.get()

    private fun sessionThread(name: String, action: () -> Unit) {
        val epoch = workerGeneration.get() ?: generation.get()
        thread(name = name, isDaemon = true) {
            workerGeneration.set(epoch)
            try {
                if (sessionActive(epoch)) action()
            } finally {
                workerGeneration.remove()
            }
        }
    }

    private fun installSocket(port: Int, socket: Socket, epoch: Long = workerGeneration.get() ?: generation.get()) {
        synchronized(sessionLock) {
            if (!sessionActive(epoch)) {
                socket.close()
                throw java.io.IOException("CarLife session replaced or stopped")
            }
            sockets.put(port, socket)?.let { runCatching { it.close() } }
        }
    }

    private fun senderAddresses(): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val wifi = runCatching {
            cm.allNetworks.filter {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }.flatMap { network ->
                cm.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull {
                    (it.address as? Inet4Address)?.hostAddress
                }
            }
        }.getOrDefault(emptyList())
        val p2p = MotoP2p.retainedUsableRoute()?.localAddress?.hostAddress
        val localWifi = runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces()).filter {
                it.isUp && !it.isLoopback && LocalCarLifeAddresses.isWifiInterface(it.name)
            }.flatMap { iface ->
                java.util.Collections.list(iface.inetAddresses).mapNotNull {
                    (it as? Inet4Address)?.hostAddress
                }
            }
        }.getOrDefault(emptyList())
        return LocalCarLifeAddresses.candidates(wifi + listOfNotNull(p2p), localWifi)
    }

    private fun connectSender(address: String, port: Int, timeoutMs: Int = CONNECT_TIMEOUT_MS): Socket {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // Android applies the process network policy to connect(), not only to socket creation.
        // Keep the temporary unbind across both local bind() and connect(), then restore the
        // vehicle network before another part of the app starts opening sockets.
        var connected: Socket? = null
        try {
            return ProcessNetworkBinding.withoutBinding(cm) {
                connectLocalCarLifeSocket(address, port, timeoutMs, prepare = { socket ->
                    socket.bind(InetSocketAddress(address, 0))
                }).also { connected = it }
            }
        } catch (error: Exception) {
            runCatching { connected?.close() }
            throw error
        }
    }

    /** Never switch one channel to another local sender while keeping the command session. */
    private fun connectSessionChannel(port: Int): Socket {
        val address = senderAddr ?: throw java.io.IOException("CarLife sender not yet verified")
        if (!sessionActive()) throw java.io.IOException("CarLife session ended")
        return connectSender(address, port)
    }

    private fun readU32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)

    private data class TouchEvent(
        val serviceType: Int,
        val actionCode: Int,
        var x: Int,
        var y: Int,
    )
}
