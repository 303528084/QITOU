package app.qitou.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Narrow EasyConn/PXC implementation shared by compatible motorcycle dashboards. */
class MotoLink(
    private val context: Context,
    private val pipeline: MiniVideoPipeline,
    private val log: (String) -> Unit,
    private val identity: EasyConnIdentityProfile = EasyConnIdentityProfiles.cfmoto,
    private val announcesMirrorState: Boolean = false,
    private val onCarLifeSourceChanged: (CarlifeSourceResolution) -> Unit = {},
) {
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)
    private val clients = java.util.Collections.synchronizedList(ArrayList<Socket>())
    private val servers = ArrayList<ServerSocket>()
    private val heartbeats = java.util.Collections.synchronizedList(ArrayList<Thread>())
    private val phoneUuid = UUID.randomUUID().toString()
    private val cycleLock = Any()
    private val rearming = java.util.concurrent.atomic.AtomicBoolean(false)
    private val consecutiveBindFailures = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var network: Network? = null
    @Volatile private var gateway: Inet4Address? = null
    @Volatile private var localIp: Inet4Address? = null
    @Volatile private var p2pInterface: String? = null
    @Volatile private var lastBindFailurePort: Int? = null
    @Volatile private var captureSeen = false
    @Volatile private var frames = 0
    @Volatile private var lastBikeAt = 0L
    @Volatile private var lastActivityAt = 0L
    @Volatile private var lastPullAt = 0L
    @Volatile private var lastProbeAt = 0L
    @Volatile private var negotiatedWidth = 0
    @Volatile private var negotiatedHeight = 0
    private val loggedUnknownCommands = ConcurrentHashMap.newKeySet<Int>()
    private val controlWriteLock = Any()
    private val connections = AtomicInteger(0)
    @Volatile private var pxcControlOutput: OutputStream? = null
    @Volatile private var clientInfoAnswered = false
    @Volatile private var mirrorLiveRequested = false
    @Volatile private var mirrorLiveAnnounced = false
    @Volatile private var appStatusAcknowledged = false
    @Volatile private var appStatusModeSent = -1
    @Volatile private var pullRequests = 0L
    @Volatile private var pullTimeouts = 0L
    @Volatile private var lastFrameBytes = 0
    @Volatile private var lastPullStatsAt = 0L
    @Volatile private var lastPullStatsRequests = 0L
    @Volatile private var lastPullTimeoutLogAt = 0L

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "moto-link-start", isDaemon = true) {
            try {
                if (!bindActiveBikeNetwork()) {
                    MiniState.update("等待车机 Wi‑Fi 恢复")
                    MiniState.setPxc("等待车机 Wi-Fi", Stage.WAIT)
                } else {
                    log("[PXC] phone=${localIp?.hostAddress} bike=${gateway?.hostAddress}")
                    synchronized(cycleLock) { listen() }
                    probe()
                }
                supervisor()
            } catch (error: Exception) {
                log("[PXC] start failed: ${error.javaClass.simpleName}: ${error.message}")
                val port = lastBindFailurePort
                if (error is BindException && port != null) {
                    MiniState.update("PXC 端口 $port 被占用，正在退避重试")
                    MiniState.setPxc("PXC 端口 $port 被占用，将退避重试", Stage.ERROR)
                } else {
                    MiniState.update("PXC 启动失败")
                    MiniState.setPxc("PXC 启动失败", Stage.ERROR)
                }
                synchronized(cycleLock) { closeBikeConnections() }
                supervisor()
            }
        }
    }

    private fun bindActiveBikeNetwork(): Boolean {
        val hostedRoute = HostedNetworkRoute.current()
        if (hostedRoute != null) {
            network = null
            gateway = hostedRoute.remoteAddress
            localIp = hostedRoute.localAddress
            p2pInterface = hostedRoute.interfaceName
            log(
                "[PXC] using hosted hotspot iface=${hostedRoute.interfaceName} " +
                    "phone=${hostedRoute.localAddress.hostAddress} " +
                    "dash=${hostedRoute.remoteAddress.hostAddress}",
            )
            return true
        }
        val p2pRoute = MotoP2p.retainedUsableRoute()
        if (p2pRoute != null) {
            network = p2pRoute.network
            gateway = p2pRoute.remoteAddress
            localIp = p2pRoute.localAddress
            p2pInterface = p2pRoute.interfaceName
            log(
                "[PXC] using P2P iface=${p2pRoute.interfaceName} " +
                    "local=${p2pRoute.localAddress.hostAddress} " +
                    "bike=${p2pRoute.remoteAddress.hostAddress}",
            )
            return true
        }
        p2pInterface = null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = MotoWifi.network ?: cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        val props = cm.getLinkProperties(net) ?: return false
        val link = props.linkAddresses.firstOrNull {
            it.address is Inet4Address && !it.address.isLoopbackAddress
        } ?: return false
        val ip = link.address as Inet4Address
        val routeGateway = props.routes.firstOrNull { it.isDefaultRoute }
            ?.gateway as? Inet4Address
        val gw = routeGateway
            ?.takeUnless { it.isAnyLocalAddress || it.hostAddress == "0.0.0.0" }
            ?: inferSoftApGateway(link)
            ?: return false
        if (routeGateway == null || routeGateway.isAnyLocalAddress) {
            log("[PXC] gateway unavailable; inferred SoftAP gateway ${gw.hostAddress}")
        }
        network = net
        gateway = gw
        localIp = ip
        return true
    }

    private fun inferSoftApGateway(link: LinkAddress): Inet4Address? {
        val prefix = link.prefixLength
        if (prefix !in 8..30) return null
        val bytes = (link.address as Inet4Address).address
        val local = ((bytes[0].toInt() and 0xff) shl 24) or
            ((bytes[1].toInt() and 0xff) shl 16) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            (bytes[3].toInt() and 0xff)
        val network = local and (-1 shl (32 - prefix))
        val candidate = if ((network or 1) == local) network or 2 else network or 1
        val host = byteArrayOf(
            (candidate ushr 24).toByte(),
            (candidate ushr 16).toByte(),
            (candidate ushr 8).toByte(),
            candidate.toByte(),
        )
        return (InetAddress.getByAddress(host) as? Inet4Address)
            ?.takeUnless { it.isAnyLocalAddress }
    }

    private fun listen() {
        val ip = localIp ?: return
        synchronized(cycleLock) {
            if (!running.get()) return
            for (port in LISTEN_PORTS) {
                if (!running.get()) break
                val server = ServerSocket()
                try {
                    server.reuseAddress = true
                    log("[PXC] bind attempt :$port on ${ip.hostAddress}")
                    server.bind(InetSocketAddress(ip, port), 50)
                } catch (error: Exception) {
                    runCatching { server.close() }
                    val attempts = if (error is BindException) {
                        consecutiveBindFailures.incrementAndGet()
                    } else {
                        consecutiveBindFailures.get()
                    }
                    log(
                        "[PXC] bind failed :$port on ${ip.hostAddress} " +
                            "attempt=$attempts retry=${error.javaClass.simpleName}: " +
                            (error.message ?: "no message"),
                    )
                    if (error is BindException) {
                        lastBindFailurePort = port
                        MiniState.setPxc("PXC 端口 $port 被占用，正在退避重试", Stage.ERROR)
                        MiniState.update("PXC 端口 $port 被占用，正在检查占用方")
                        PxcPortDiagnostics.describe(context, port).forEach { line -> log(line) }
                    }
                    closeBikeConnections()
                    throw error
                }
                servers += server
                log("[PXC] bound :$port on ${ip.hostAddress}")
                thread(name = "pw-accept-$port", isDaemon = true) {
                    while (running.get()) {
                        val socket = try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                        if (!running.get()) {
                            runCatching { socket.close() }
                            break
                        }
                        val connectionId = connections.incrementAndGet()
                        synchronized(clients) { clients += socket }
                        lastBikeAt = SystemClock.elapsedRealtime()
                        lastActivityAt = lastBikeAt
                        log("[PXC] bike connected :$port conn=$connectionId")
                        MiniState.setPxc("车机已连接 :$port", Stage.OK)
                        thread(name = "pw-conn-$port-$connectionId", isDaemon = true) {
                            try {
                                if (port == PORT_CTRL) controlLoop(socket, connectionId)
                                else mediaLoop(socket, connectionId)
                            } catch (error: Exception) {
                                if (running.get()) {
                                    log(
                                        "[PXC] connection :$port conn=$connectionId ended: " +
                                            (error.message ?: error.javaClass.simpleName),
                                    )
                                }
                            } finally {
                                val remaining = synchronized(clients) {
                                    clients.remove(socket)
                                    clients.size
                                }
                                runCatching { socket.close() }
                                if (running.get() && remaining == 0) {
                                    MiniState.setPxc("车机连接断开，准备重连", Stage.ERROR)
                                    rearm("bike disconnected", 350L)
                                }
                            }
                        }
                    }
                }
            }
            consecutiveBindFailures.set(0)
            lastBindFailurePort = null
        }
        if (!running.get()) return
        log("[PXC] listening ${LISTEN_PORTS.joinToString()} on ${ip.hostAddress}")
        MiniState.setPxc("等待车机连接", Stage.WAIT)
    }

    private fun clientCount(): Int = synchronized(clients) { clients.size }

    private fun probe() {
        val bike = gateway ?: return
        lastProbeAt = SystemClock.elapsedRealtime()
        repeat(4) { attempt ->
            if (!running.get()) return
            try {
                val socket = network?.socketFactory?.createSocket()
                    ?: Socket().apply {
                        bind(InetSocketAddress(localIp, 0))
                    }
                socket.connect(InetSocketAddress(bike, PORT_PROBE), 2500)
                socket.soTimeout = 3500
                val json = JSONObject()
                    .put("phoneType", "Android")
                    .put("packageName", identity.probePackageName)
                    .toString()
                PxcFrame(PxcFrame.CMD_MDNS_RESPOND, json.toByteArray()).write(socket.getOutputStream())
                val ack = PxcFrame.read(socket.getInputStream())
                socket.close()
                if (isPxcProbeAccepted(ack)) {
                    log("[PXC] probe accepted")
                    MiniState.update("已发现车机，等待 PXC 握手")
                    MiniState.setPxc("已发现车机，等待握手", Stage.WAIT)
                    return
                }
            } catch (error: Exception) {
                log(
                    "[PXC] probe ${attempt + 1} failed " +
                        "target=${bike.hostAddress}:$PORT_PROBE " +
                        "local=${localIp?.hostAddress ?: "?"} " +
                        "iface=${p2pInterface ?: "wifi"}: " +
                        error.javaClass.simpleName,
                )
            }
            Thread.sleep(700L * (attempt + 1))
        }
        MiniState.update("未发现车机互联服务，请保持仪表停留在车机互联页面")
        MiniState.setPxc("未发现车机互联，自动重试", Stage.ERROR)
    }

    private fun controlLoop(socket: Socket, connectionId: Int) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        var heartbeatStarted = false
        while (running.get()) {
            val frame = PxcFrame.read(input) ?: break
            lastActivityAt = SystemClock.elapsedRealtime()
            when (frame.cmd) {
                PxcFrame.CMD_CHANNEL_CAR_CTRL,
                PxcFrame.CMD_CHANNEL_CAR_DATA -> {
                    writeControl(out, frame.emptyAck())
                    if (!heartbeatStarted) {
                        heartbeatStarted = true
                        startHeartbeat(socket, connectionId)
                    }
                }
                PxcFrame.CMD_CLIENT_INFO -> replyClientInfo(frame, out)
                PxcFrame.CMD_CHECK_SN -> replyCheckSn(frame, out)
                PxcFrame.CMD_QUERY_SPEED ->
                    writeControl(out, PxcFrame(PxcFrame.CMD_QUERY_SPEED_RLY, ByteArray(0)))
                PxcFrame.CMD_HEARTBEAT ->
                    writeControl(out, PxcFrame(PxcFrame.CMD_HEARTBEAT_ACK, ByteArray(0)))
                PxcFrame.CMD_HEARTBEAT_ACK -> Unit
                PxcFrame.CMD_HU_TIME_SYNC -> {
                    writeControl(
                        out,
                        PxcFrame(PxcFrame.CMD_HU_TIME_SYNC_ACK, TimeAck.ack(frame.payload)),
                    )
                }
                PxcFrame.CMD_HU_QUERY_TIME -> {
                    writeControl(out, PxcFrame(PxcFrame.CMD_HU_QUERY_TIME_ACK, ByteArray(0)))
                }
                PxcFrame.CMD_APP_STATUS_ACK -> {
                    appStatusAcknowledged = true
                    log(
                        "[PXC] APP_STATUS acknowledged by dashboard " +
                            "conn=$connectionId mode=$appStatusModeSent",
                    )
                }
                else -> {
                    logUnknownControl(frame)
                    // EasyConn control notifications use the odd command as a
                    // generic acknowledgement. Kove waits for 0x10041 before
                    // leaving its QR page, so silence is a protocol stall.
                    writeControl(out, PxcFrame(frame.cmd + 1, ByteArray(0)))
                }
            }
        }
        if (pxcControlOutput === out) {
            pxcControlOutput = null
            clientInfoAnswered = false
            mirrorLiveRequested = false
            mirrorLiveAnnounced = false
            appStatusAcknowledged = false
            appStatusModeSent = -1
        }
    }

    private fun replyClientInfo(frame: PxcFrame, out: OutputStream) {
        val bike = runCatching { JSONObject(String(frame.payload, Charsets.UTF_8)) }.getOrNull()
        val huid = bike?.optString("HUID")?.ifBlank { null }
        val keys = bike?.keys()?.asSequence()?.sorted()?.joinToString(",").orEmpty()
        if (keys.isNotEmpty()) log("[PXC] bike CLIENT_INFO keys=$keys")
        val carBrand = bike?.optString("carBrand")?.ifBlank { null }
        val carModel = bike?.optString("carModel")?.ifBlank { null }
        val productType = bike?.optString("productType")?.ifBlank { null }
        val selectedVehicle = MotoVehiclePrefs.load(context)?.displayName?.ifBlank { null }
        val reply = JSONObject().apply {
            put("pxcVersion", "1.0.2")
            put("phoneUUID", phoneUuid)
            put("phoneBrand", Build.BRAND)
            put("phoneModel", Build.MODEL)
            put("phoneOsVersion", identity.phoneOsVersion)
            put("phoneOs", "Android")
            put("package", identity.replyPackageName)
            put("versionCode", identity.versionCode)
            put("token", 0)
            put("pubkey", RsaKeys.publicKeyBase64)
            put("encryptedHUID", huid?.let(RsaKeys::signHuid).orEmpty())
            put("bluetoothName", "QITOU")
            put("supportH264IFrame", true)
            put("supportFunction", 0)
            put("supportSyncCorrectTime", false)
            put("appVersionFingerPrint", "qitou-mvp")
        }
        writeControl(out, PxcFrame(PxcFrame.CMD_CLIENT_INFO_RLY, reply.toString().toByteArray()))
        pxcControlOutput = out
        clientInfoAnswered = true
        if (announcesMirrorState) {
            sendAppStatus(out, EasyConnAppStatus.MODE_BACKGROUND)
        }
        announceMirrorLiveIfReady()
        log(
            "[PXC] CLIENT_INFO vehicle=" +
                (selectedVehicle ?: "unknown") +
                " brand=" + (carBrand ?: "unknown") +
                " model=" + (carModel ?: "unknown") +
                " productType=" + (productType ?: "unknown"),
        )
    }

    private fun sendAppStatus(out: OutputStream, mode: Int) {
        if (mode == EasyConnAppStatus.MODE_MIRROR_LIVE) {
            appStatusAcknowledged = false
        }
        val wm = context.getSystemService(WindowManager::class.java)
        val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm?.maximumWindowMetrics?.bounds
        } else {
            null
        }
        val metrics = context.resources.displayMetrics
        val width = bounds?.width()?.takeIf { it > 0 } ?: metrics.widthPixels
        val height = bounds?.height()?.takeIf { it > 0 } ?: metrics.heightPixels
        @Suppress("DEPRECATION")
        val rotation = runCatching {
            wm?.defaultDisplay?.rotation
        }.getOrNull() ?: 0
        val payload = EasyConnAppStatus.payload(
            mode = mode,
            width = width,
            height = height,
            displayRotation = rotation,
            enableAccessibility = false,
            enableAoAHid = false,
        )
        appStatusModeSent = mode
        writeControl(out, PxcFrame(PxcFrame.CMD_APP_STATUS, payload))
        log(
            "[PXC] APP_STATUS mode=$mode " +
                "${width}x${height} rotation=$rotation",
        )
    }

    /**
     * APP_STATUS is a PXC control notification, not a media notification. Keep it on the
     * socket that carried CLIENT_INFO; sending it on :10921 makes the dashboard pull a live
     * stream without ever leaving its own page.
     */
    private fun announceMirrorLiveIfReady() {
        if (!announcesMirrorState || !mirrorLiveRequested || mirrorLiveAnnounced) return
        val out = pxcControlOutput
        if (out == null || !clientInfoAnswered) {
            log("[PXC] APP_STATUS mode=1 deferred: PXC control socket is not ready")
            return
        }
        try {
            sendAppStatus(out, EasyConnAppStatus.MODE_MIRROR_LIVE)
            mirrorLiveAnnounced = true
        } catch (error: Exception) {
            log(
                "[PXC] APP_STATUS mode=1 send failed: " +
                    (error.message ?: error.javaClass.simpleName),
            )
        }
    }

    private fun replyCheckSn(frame: PxcFrame, out: OutputStream) {
        val sn = runCatching { JSONObject(String(frame.payload, Charsets.UTF_8)).optString("sn") }
            .getOrDefault("")
        writeControl(out, PxcFrame(PxcFrame.CMD_CHECK_SN_ACK, ByteArray(0)))
        val result = JSONObject().apply {
            put("isOk", true)
            put("errCode", 0)
            put("errMsg", "")
            put("id", sn)
            put("client_set", "easy_conn")
        }
        writeControl(out, PxcFrame(PxcFrame.CMD_CHECK_SN_RESULT, result.toString().toByteArray()))
        log("[PXC] CHECK_SN accepted")
    }

    private fun startHeartbeat(socket: Socket, connectionId: Int) {
        val out = socket.getOutputStream()
        val t = thread(name = "pw-heartbeat-$connectionId", isDaemon = true) {
            while (running.get() && !socket.isClosed) {
                try {
                    Thread.sleep(2_000)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                try {
                    writeControl(out, PxcFrame(PxcFrame.CMD_HEARTBEAT, ByteArray(0)))
                } catch (_: Exception) {
                    break
                }
            }
        }
        heartbeats += t
    }

    private fun mediaLoop(socket: Socket, connectionId: Int) {
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        val header = ByteArray(8)
        while (running.get()) {
            if (!PxcFrame.readFully(input, header, 8)) break
            lastActivityAt = SystemClock.elapsedRealtime()
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = b.getShort(0).toInt()
            val len = b.getShort(2).toInt() and 0xffff
            val body = ByteArray(len)
            if (len > 0 && !PxcFrame.readFully(input, body, len)) break
            handleMedia(cmd, body, out, connectionId)
        }
    }

    private fun handleMedia(cmd: Int, body: ByteArray, out: OutputStream, connectionId: Int) {
        when (cmd) {
            16 -> {
                val config = PxcCaptureConfigurationParser.parse(body)
                if (captureSeen &&
                    (negotiatedWidth != config.width || negotiatedHeight != config.height)
                ) {
                    throw IllegalStateException(
                        "PXC media size changed inside one session: " +
                            "${negotiatedWidth}x$negotiatedHeight -> ${config.width}x${config.height}",
                    )
                }
                negotiatedWidth = config.width
                negotiatedHeight = config.height
                captureSeen = true
                val sourceChanged = VehicleDisplayProfileStore.applyReportedCanvasToSource(
                    context,
                    config.width,
                    config.height,
                )
                val profile = VehicleDisplayProfileStore.load(context)
                val output = profile.resolveOutput(config.width, config.height)
                pipeline.configureBikeCanvas(
                    output.first,
                    output.second,
                    profile.mode.screenFit(),
                    profile.insets,
                    fps = config.fps,
                )
                MiniState.setOutputSize(output.first, output.second, profile.summary())
                MiniState.update(
                    "车机画布 ${output.first}×${output.second}@${config.fps} · ${profile.summary()}",
                )
                MiniState.setPxc(
                    "车机输出 ${output.first}×${output.second} · ${profile.mode.label}",
                    Stage.OK,
                )
                log(
                    "[PXC] capture reported=${config.width}x${config.height}@${config.fps} " +
                        "output=${output.first}x${output.second} " +
                        "encoder=${config.encoder} extension=${config.extensionFlag} " +
                        "rawLen=${body.size} hex=${body.toHexPreview()}",
                )
                val reply = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                reply.putInt(0, config.encoder)
                reply.putShort(4, output.first.toShort())
                reply.putShort(6, output.second.toShort())
                reply.put(8, config.extensionFlag.toByte())
                req(out, 17, reply.array())
                if (sourceChanged) {
                    onCarLifeSourceChanged(profile.sourceRequest)
                }
            }
            48 -> req(out, 49, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, 3).putInt(4, 1).array())
            64 -> req(out, 65, null)
            96 -> req(out, 97, """{"state":0}""".toByteArray())
            112 -> {
                log("[PXC] data start requested")
                pipeline.onBikeDataStart()
                req(out, 113, null)
                if (announcesMirrorState) {
                    mirrorLiveRequested = true
                    announceMirrorLiveIfReady()
                }
                MiniState.update("车机已请求画面")
                MiniState.setPxc("车机已请求画面", Stage.OK)
            }
            114 -> {
                pullRequests++
                lastPullAt = SystemClock.elapsedRealtime()
                val frame = pipeline.pollFrame(1_500)
                if (frame != null) {
                    if (frames == 0) {
                        log("[PXC] first frame conn=$connectionId len=${frame.size}")
                    }
                    val size = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(0, frame.size).array()
                    synchronized(out) {
                        out.write(size)
                        out.write(frame)
                        out.flush()
                    }
                    frames++
                    lastFrameBytes = frame.size
                    if (frames == 1) {
                        MiniState.update("正在投送")
                        MiniState.setPxc("投送中", Stage.OK)
                    }
                } else {
                    pullTimeouts++
                    val now = SystemClock.elapsedRealtime()
                    if (lastPullTimeoutLogAt == 0L || now - lastPullTimeoutLogAt >= 5_000L) {
                        lastPullTimeoutLogAt = now
                        MiniState.log(
                            "[PXC] data pull timeout pulls=$pullRequests frames=$frames",
                        )
                    }
                }
                logPullStatsIfDue()
            }
            else -> {
                val key = -cmd
                if (loggedUnknownCommands.add(key)) {
                    log(
                        "[PXC] media unknown cmd=$cmd len=${body.size} " +
                            "hex=${body.toHexPreview()}",
                    )
                }
            }
        }
    }

    private fun logUnknownControl(frame: PxcFrame) {
        if (!loggedUnknownCommands.add(frame.cmd)) return
        log(
            "[PXC] control unknown cmd=${frame.cmdHex()} len=${frame.payload.size} " +
                "hex=${frame.payload.toHexPreview()}",
        )
    }

    private fun logPullStatsIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (lastPullStatsAt == 0L) {
            lastPullStatsAt = now
            lastPullStatsRequests = pullRequests
            return
        }
        if (now - lastPullStatsAt < 5_000L) return
        val pulls = pullRequests
        val delta = pulls - lastPullStatsRequests
        lastPullStatsAt = now
        lastPullStatsRequests = pulls
        if (delta > 0L || frames > 0 || pullTimeouts > 0L) {
            log(
                "[PXC] data pull stats pulls=$pulls delta=$delta frames=$frames " +
                    "lastFrame=$lastFrameBytes timeouts=$pullTimeouts " +
                    "appStatusAck=$appStatusAcknowledged",
            )
        }
    }

    private fun writeControl(out: OutputStream, frame: PxcFrame) {
        synchronized(controlWriteLock) {
            frame.write(out)
        }
    }

    private fun ByteArray.toHexPreview(maxBytes: Int = 64): String =
        take(maxBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /**
     * The bike may reboot, the SoftAP may disappear, or a half-open socket can stop pulling
     * frames. Rebuild the complete PXC endpoint instead of leaving a false "connected" state.
     */
    private fun supervisor() {
        while (running.get()) {
            try {
                Thread.sleep(2_000)
                if (!running.get()) return
                val now = SystemClock.elapsedRealtime()
                val hostedRoute = HostedNetworkRoute.current()
                val p2pRoute = if (hostedRoute == null) MotoP2p.retainedUsableRoute() else null
                if (hostedRoute != null) {
                    if (localIp?.hostAddress != hostedRoute.localAddress.hostAddress ||
                        gateway?.hostAddress != hostedRoute.remoteAddress.hostAddress
                    ) {
                        rearm("hosted hotspot address changed", 500L)
                        continue
                    }
                } else if (p2pRoute != null) {
                    if (localIp?.hostAddress != p2pRoute.localAddress.hostAddress ||
                        gateway?.hostAddress != p2pRoute.remoteAddress.hostAddress
                    ) {
                        rearm("P2P address changed", 500L)
                        continue
                    }
                } else {
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    val active = MotoWifi.network
                    val activeCaps = active?.let(cm::getNetworkCapabilities)
                    if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                        MiniState.setPxc("等待车机 Wi-Fi", Stage.WAIT)
                        continue
                    }
                    val props = active?.let(cm::getLinkProperties)
                    val currentIp = props?.linkAddresses
                        ?.map(LinkAddress::getAddress)
                        ?.filterIsInstance<Inet4Address>()
                        ?.firstOrNull { !it.isLoopbackAddress }
                    if (currentIp == null) {
                        rearm("Wi-Fi lost", 2_000L)
                        continue
                    }
                    if (localIp == null || currentIp.hostAddress != localIp?.hostAddress) {
                        rearm("Wi-Fi address changed", 500L)
                        continue
                    }
                }
                val listenerClosed = synchronized(cycleLock) {
                    servers.isEmpty() || servers.any { it.isClosed }
                }
                if (listenerClosed) {
                    rearm("listener closed", 1_000L)
                    continue
                }
                val clients = clientCount()
                if (clients == 0 && lastBikeAt > 0 && now - lastBikeAt > 5_000) {
                    rearm("bike disconnected", 1_500L)
                    continue
                }
                if (captureSeen && frames > 0 && clients > 0 &&
                    lastActivityAt > 0 && now - lastActivityAt > 20_000
                ) {
                    rearm("bike traffic stalled", 1_000L)
                    continue
                }
                if (clients == 0 && now - lastProbeAt > 10_000) {
                    thread(name = "pxc-reprobe", isDaemon = true) { probe() }
                }
                if (captureSeen && frames > 0 && lastPullAt > 0 && now - lastPullAt > 12_000) {
                    rearm("frame pull stalled", 1_000L)
                }
            } catch (error: Exception) {
                if (!running.get()) return
                log(
                    "[PXC] supervisor error: " +
                        (error.message ?: error.javaClass.simpleName),
                )
                Thread.sleep(1_000)
            }
        }
    }

    private fun rearm(reason: String, delayMs: Long) {
        if (!running.get() || !rearming.compareAndSet(false, true)) return
        thread(name = "pxc-rearm", isDaemon = true) {
            try {
                val retryDelay = rearmDelay(delayMs)
                val bindFailures = consecutiveBindFailures.get()
                log(
                    "[PXC] re-arm: $reason; waiting=${retryDelay}ms " +
                        "bindFailures=$bindFailures",
                )
                MiniState.setPxc(
                    if (bindFailures > 0) {
                        "PXC 端口重试 · 等待 ${retryDelay / 1_000} 秒"
                    } else {
                        "车机链路重连：$reason"
                    },
                    if (bindFailures > 0) Stage.ERROR else Stage.WAIT,
                )
                synchronized(cycleLock) {
                    closeBikeConnections()
                    captureSeen = false
                    frames = 0
                    pullRequests = 0
                    pullTimeouts = 0
                    lastFrameBytes = 0
                    lastPullStatsAt = 0
                    lastPullStatsRequests = 0
                    lastPullTimeoutLogAt = 0
                    mirrorLiveRequested = false
                    mirrorLiveAnnounced = false
                    appStatusAcknowledged = false
                    appStatusModeSent = -1
                    negotiatedWidth = 0
                    negotiatedHeight = 0
                    lastPullAt = 0
                }
                Thread.sleep(retryDelay)
                if (!running.get()) return@thread
                synchronized(cycleLock) {
                    if (!running.get()) return@synchronized
                    if (!bindActiveBikeNetwork()) {
                        MiniState.setPxc("等待车机 Wi-Fi", Stage.WAIT)
                        return@synchronized
                    }
                    listen()
                    probe()
                }
            } catch (error: Exception) {
                log("[PXC] re-arm failed: ${error.javaClass.simpleName}: ${error.message}")
                if (error is BindException) {
                    val port = lastBindFailurePort
                    MiniState.setPxc(
                        if (port != null) {
                            "PXC 端口 $port 仍被占用，稍后重试"
                        } else {
                            "PXC 端口仍被占用，稍后重试"
                        },
                        Stage.ERROR,
                    )
                }
            } finally {
                rearming.set(false)
            }
        }
    }

    private fun rearmDelay(baseDelayMs: Long): Long {
        val failures = consecutiveBindFailures.get()
        if (failures <= 0) return baseDelayMs
        val exponent = (failures - 1).coerceAtMost(4)
        return (baseDelayMs.coerceAtLeast(1_000L) shl exponent)
            .coerceAtMost(MAX_REARM_DELAY_MS)
    }

    private fun closeBikeConnections() {
        synchronized(clients) {
            clients.toList().forEach { runCatching { it.close() } }
            clients.clear()
        }
        servers.forEach { runCatching { it.close() } }
        servers.clear()
        synchronized(heartbeats) {
            heartbeats.forEach(Thread::interrupt)
            heartbeats.clear()
        }
        lastBikeAt = 0
        lastActivityAt = 0
        pxcControlOutput = null
        clientInfoAnswered = false
        appStatusModeSent = -1
    }

    private fun req(out: OutputStream, cmd: Int, body: ByteArray?) {
        val len = body?.size ?: 0
        val h = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        h.putShort(0, cmd.toShort())
        h.putShort(2, len.toShort())
        h.putInt(4, 0)
        synchronized(out) {
            out.write(h.array())
            if (body != null && body.isNotEmpty()) out.write(body)
            out.flush()
        }
    }

    fun stop() {
        running.set(false)
        synchronized(cycleLock) {
            closeBikeConnections()
        }
        MiniState.setPxc("已停止", Stage.OFF)
    }

    companion object {
        const val PORT_DATA = 10920
        const val PORT_MEDIA = 10921
        const val PORT_CTRL = 10922
        const val PORT_PROBE = 10930
        private const val MAX_REARM_DELAY_MS = 15_000L
        private val LISTEN_PORTS = intArrayOf(PORT_DATA, PORT_MEDIA, PORT_CTRL)
    }
}
