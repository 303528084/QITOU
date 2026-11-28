package app.qitou.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/** Wi-Fi Direct path for DIRECT-, CFMOTO- and ZEEHO- vehicle groups. */
class MotoP2p(private val context: Context) {
    data class Peer(
        val name: String,
        val address: String,
    )

    data class Route(
        val interfaceName: String,
        val localAddress: Inet4Address,
        val remoteAddress: Inet4Address,
        val network: Network?,
    )

    private data class ConnectCallbacks(
        val onConnected: (Route, String) -> Unit,
        val onError: (String) -> Unit,
    )

    companion object {
        @Volatile private var retainedRoute: Route? = null
        @Volatile private var retainedSsid: String = ""
        @Volatile private var retainedManager: WifiP2pManager? = null
        @Volatile private var retainedChannel: WifiP2pManager.Channel? = null
        @Volatile private var retainedConfirmedAt = 0L
        @Volatile private var retainedGeneration = 0
        private var retainedContext: Context? = null
        private var retainedReceiver: BroadcastReceiver? = null
        private val retainedMain by lazy { Handler(Looper.getMainLooper()) }
        private var retainedPoll: Runnable? = null
        @Volatile private var busy = false

        fun isBusy(): Boolean = busy

        private fun retainConnection(
            context: Context,
            manager: WifiP2pManager,
            channel: WifiP2pManager.Channel,
            route: Route,
            ssid: String,
        ) {
            val previousChannel = retainedChannel
            stopRetainedMonitor()
            retainedManager = manager
            retainedChannel = channel
            retainedRoute = route
            retainedSsid = ssid
            retainedConfirmedAt = SystemClock.elapsedRealtime()
            if (previousChannel != null && previousChannel !== channel && Build.VERSION.SDK_INT >= 27) {
                runCatching { previousChannel.close() }
            }
            startRetainedMonitor(context.applicationContext)
        }

        fun releaseRetainedConnection() {
            val manager = retainedManager
            val channel = retainedChannel
            invalidateRetainedConnection()
            if (manager != null && channel != null) {
                runCatching { manager.stopPeerDiscovery(channel, null) }
                runCatching { manager.cancelConnect(channel, null) }
                if (Build.VERSION.SDK_INT >= 27) runCatching { channel.close() }
            }
        }

        private fun invalidateRetainedConnection() {
            stopRetainedMonitor()
            retainedManager = null
            retainedChannel = null
            retainedRoute = null
            retainedSsid = ""
            retainedConfirmedAt = 0L
        }

        private fun stopRetainedMonitor() {
            retainedGeneration++
            retainedPoll?.let { retainedMain.removeCallbacks(it) }
            retainedPoll = null
            val source = retainedContext
            retainedReceiver?.let { callback ->
                if (source != null) runCatching { source.unregisterReceiver(callback) }
            }
            retainedReceiver = null
            retainedContext = null
        }

        private fun retainedConnectionUnavailable(reason: String, confirmedLost: Boolean) {
            val ssid = retainedSsid
            val channel = retainedChannel
            val context = retainedContext
            if (ssid.isBlank()) return
            invalidateRetainedConnection()
            if (channel != null && Build.VERSION.SDK_INT >= 27) runCatching { channel.close() }
            MiniState.log("[P2P] retained connection invalidated: $reason")
            MotoWifi.onP2pConnectionUnavailable(context, ssid, confirmedLost)
        }

        @SuppressLint("MissingPermission")
        private fun startRetainedMonitor(context: Context) {
            retainedContext = context
            val generation = retainedGeneration
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(source: Context, intent: Intent) {
                    if (generation != retainedGeneration) return
                    if (intent.action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION &&
                        intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    ) {
                        retainedConnectionUnavailable("Wi-Fi Direct disabled", confirmedLost = true)
                        return
                    }
                    // Re-read both info and group: a P2P connection can coexist with ordinary Wi-Fi.
                    retainedPoll?.let { retainedMain.removeCallbacks(it) }
                    retainedPoll?.run()
                }
            }
            retainedReceiver = receiver
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    context.registerReceiver(receiver, filter)
                }
            }
            var pending = false
            val poll = object : Runnable {
                override fun run() {
                    if (generation != retainedGeneration || pending) return
                    val manager = retainedManager ?: return
                    val channel = retainedChannel ?: return
                    pending = true
                    val timeout = Runnable {
                        if (generation == retainedGeneration && pending) {
                            pending = false
                            retainedConnectionUnavailable("group confirmation timed out", confirmedLost = false)
                        }
                    }
                    retainedMain.postDelayed(timeout, 3_000L)
                    fun finish(route: Route?, lost: Boolean) {
                        if (generation != retainedGeneration || !pending) return
                        pending = false
                        retainedMain.removeCallbacks(timeout)
                        if (route == null) {
                            retainedConnectionUnavailable("current group or route unavailable", lost)
                        } else {
                            retainedRoute = route
                            retainedConfirmedAt = SystemClock.elapsedRealtime()
                            retainedMain.postDelayed(this, 2_000L)
                        }
                    }
                    runCatching {
                        manager.requestConnectionInfo(channel) infoCallback@{ info ->
                            if (generation != retainedGeneration || !pending) return@infoCallback
                            if (info?.groupFormed != true || info.isGroupOwner) {
                                finish(null, lost = true)
                                return@infoCallback
                            }
                            runCatching {
                                manager.requestGroupInfo(channel) groupCallback@{ group ->
                                    if (generation != retainedGeneration || !pending) return@groupCallback
                                    if (group == null ||
                                        !group.networkName.equals(retainedSsid, ignoreCase = true)
                                    ) {
                                        finish(null, lost = true)
                                    } else {
                                        resolveRoute(context, group, info, 1) { route ->
                                            finish(route, lost = false)
                                        }
                                    }
                                }
                            }.onFailure { finish(null, lost = false) }
                        }
                    }.onFailure { finish(null, lost = false) }
                }
            }
            retainedPoll = poll
            retainedMain.postDelayed(poll, 2_000L)
        }

        fun retainedUsableRoute(expectedSsid: String? = null): Route? {
            val route = retainedRoute ?: return null
            if (expectedSsid != null && !expectedSsid.equals(retainedSsid, ignoreCase = true)) {
                return null
            }
            if (retainedChannel == null ||
                SystemClock.elapsedRealtime() - retainedConfirmedAt > 5_000L
            ) {
                return null
            }
            val networkInterface = runCatching {
                NetworkInterface.getByName(route.interfaceName)
            }.getOrNull() ?: run {
                return null
            }
            val isUp = runCatching { networkInterface.isUp }.getOrDefault(false)
            if (!isUp) {
                return null
            }
            val local = networkInterface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it == route.localAddress }
            if (local == null) {
                return null
            }
            return route.copy(localAddress = local)
        }

        fun retainedUsableNetwork(context: Context): Pair<Network, String>? {
            val route = retainedUsableRoute() ?: return null
            val network = route.network ?: return null
            val cm = context.getSystemService(ConnectivityManager::class.java)
            return if (cm.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            ) {
                network to retainedSsid
            } else {
                null
            }
        }

        @SuppressLint("MissingPermission")
        fun recoverExisting(
            context: Context,
            expectedSsid: String,
            onConnected: (Route, String) -> Unit,
            onUnavailable: () -> Unit,
            isStillWanted: () -> Boolean = { true },
        ) {
            val generation = retainedGeneration
            val manager = context.getSystemService(WifiP2pManager::class.java)
            var recoveredChannel: WifiP2pManager.Channel? = null
            val channel = manager?.let {
                runCatching {
                    it.initialize(context, Looper.getMainLooper()) {
                        if (retainedChannel === recoveredChannel) {
                            retainedConnectionUnavailable("recovered channel disconnected", confirmedLost = false)
                        }
                    }
                }.getOrNull()
            }
            recoveredChannel = channel
            if (manager == null || channel == null) {
                if (isStillWanted()) onUnavailable()
                return
            }
            val handler = Handler(Looper.getMainLooper())
            var completed = false
            val timeout = Runnable {
                if (!completed) {
                    completed = true
                    if (Build.VERSION.SDK_INT >= 27) runCatching { channel.close() }
                    if (isStillWanted()) onUnavailable()
                }
            }
            handler.postDelayed(timeout, 8_000L)
            fun unavailable() {
                if (completed) return
                completed = true
                handler.removeCallbacks(timeout)
                if (Build.VERSION.SDK_INT >= 27) runCatching { channel.close() }
                if (isStillWanted()) onUnavailable()
            }
            runCatching {
                manager.requestConnectionInfo(channel) { info ->
                    if (completed) return@requestConnectionInfo
                    if (generation != retainedGeneration || !isStillWanted()) {
                        unavailable()
                        return@requestConnectionInfo
                    }
                    if (info?.groupFormed != true || info.isGroupOwner) {
                        unavailable()
                        return@requestConnectionInfo
                    }
                    runCatching {
                        manager.requestGroupInfo(channel) { group ->
                            if (completed) return@requestGroupInfo
                            if (generation != retainedGeneration || !isStillWanted()) {
                                unavailable()
                                return@requestGroupInfo
                            }
                            if (group == null ||
                                !group.networkName.equals(expectedSsid, ignoreCase = true)
                            ) {
                                unavailable()
                                return@requestGroupInfo
                            }
                            resolveRoute(context, group, info, 20) { route ->
                                if (completed) return@resolveRoute
                                if (generation != retainedGeneration || !isStillWanted()) {
                                    unavailable()
                                    return@resolveRoute
                                }
                                if (route == null) {
                                    unavailable()
                                } else {
                                    completed = true
                                    handler.removeCallbacks(timeout)
                                    retainConnection(context, manager, channel, route, expectedSsid)
                                    onConnected(route, expectedSsid)
                                }
                            }
                        }
                    }.onFailure { unavailable() }
                }
            }.onFailure { unavailable() }
        }

        fun isP2pSsid(ssid: String): Boolean {
            val text = ssid.uppercase(Locale.ROOT)
            return "DIRECT-" in text || "CFMOTO-" in text || "ZEEHO-" in text
        }

        private fun resolveRoute(
            context: Context,
            group: WifiP2pGroup,
            info: WifiP2pInfo,
            attemptsLeft: Int,
            callback: (Route?) -> Unit,
        ) {
            val interfaceName = group.getInterface().orEmpty()
            val networkInterface = runCatching {
                NetworkInterface.getByName(interfaceName)
            }.getOrNull()
            val local = networkInterface?.takeIf {
                runCatching { it.isUp }.getOrDefault(false)
            }?.inetAddresses?.toList()
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress }
            val remote = info.groupOwnerAddress as? Inet4Address
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = cm.allNetworks.firstOrNull { candidate ->
                val caps = cm.getNetworkCapabilities(candidate)
                val link = cm.getLinkProperties(candidate)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    (link?.interfaceName == interfaceName ||
                        (interfaceName.isBlank() && link?.interfaceName?.startsWith("p2p") == true))
            }
            if (local != null && remote != null && local != remote &&
                !remote.isAnyLocalAddress && !remote.isLoopbackAddress
            ) {
                callback(Route(interfaceName, local, remote, network))
            } else if (attemptsLeft <= 1) {
                callback(null)
            } else {
                Handler(Looper.getMainLooper()).postDelayed({
                    resolveRoute(context, group, info, attemptsLeft - 1, callback)
                }, 250L)
            }
        }
    }

    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val channel: WifiP2pManager.Channel? = manager?.let {
        runCatching {
            it.initialize(context, Looper.getMainLooper(), object : WifiP2pManager.ChannelListener {
                override fun onChannelDisconnected() {
                    MiniState.log("[P2P] channel disconnected")
                    if (retainedChannel === channel) {
                        retainedConnectionUnavailable("channel disconnected", confirmedLost = false)
                    }
                }
            })
        }.getOrNull()
    }
    private var receiver: BroadcastReceiver? = null
    private var peersCallback: ((List<Peer>) -> Unit)? = null
    private var connectCallbacks: ConnectCallbacks? = null
    private var pendingPeer: Peer? = null
    private var connecting = false
    private var discoveryGeneration = 0

    @SuppressLint("MissingPermission")
    fun start(onPeers: (List<Peer>) -> Unit, onError: (String) -> Unit) {
        if (!hasP2pPermission()) {
            onError("请先授予附近 Wi-Fi / 位置权限")
            return
        }
        if (manager == null || channel == null || wifi?.isP2pSupported != true) {
            onError("此设备不支持 Wi-Fi Direct")
            return
        }
        peersCallback = onPeers
        busy = true
        val generation = ++discoveryGeneration
        registerReceiver()
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                MiniState.log("[P2P] peer discovery started")
                pollPeers(generation, 20)
            }

            override fun onFailure(reason: Int) {
                busy = false
                onError("无法搜索附近车机：${reasonText(reason)}")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connect(
        peer: Peer,
        onConnected: (Route, String) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!hasP2pPermission()) {
            onError("请先授予附近 Wi-Fi / 位置权限")
            return
        }
        val p2pManager = manager ?: return onError("此设备不支持 Wi-Fi Direct")
        val p2pChannel = channel ?: return onError("Wi-Fi Direct 通道不可用")
        if (connecting) return
        connectCallbacks = ConnectCallbacks(onConnected, onError)
        pendingPeer = peer
        connecting = true
        busy = true
        discoveryGeneration++
        MiniState.log("[P2P] checking existing group before ${peer.name}")
        p2pManager.requestGroupInfo(p2pChannel) { group ->
            if (!connecting) return@requestGroupInfo
            when {
                group == null -> startConnect(peer)
                matchesGroup(peer, group) -> pollConnection(peer.name, 60)
                else -> {
                    MiniState.log("[P2P] removing stale group ${group.networkName}")
                    p2pManager.removeGroup(
                        p2pChannel,
                        object : WifiP2pManager.ActionListener {
                            override fun onSuccess() = startConnect(peer)
                            override fun onFailure(reason: Int) {
                                fail("清理旧 P2P 组失败：${reasonText(reason)}")
                            }
                        },
                    )
                }
            }
        }
        main.postDelayed({
            if (!connecting) return@postDelayed
            fail("P2P 连接超时，请确认仪表停留在投屏页面后重试")
            if (hasP2pPermission()) p2pManager.cancelConnect(p2pChannel, null)
        }, 30_000L)
    }

    @SuppressLint("MissingPermission")
    private fun startConnect(peer: Peer) {
        val p2pManager = manager ?: return fail("此设备不支持 Wi-Fi Direct")
        val p2pChannel = channel ?: return fail("Wi-Fi Direct 通道不可用")
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.address
            groupOwnerIntent = 0
            wps.setup = WpsInfo.PBC
        }
        p2pManager.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                MiniState.log("[P2P] connecting to ${peer.name}")
                pollConnection(peer.name, 40)
            }

            override fun onFailure(reason: Int) {
                fail("连接车机 P2P 失败：${reasonText(reason)}")
            }
        })
    }

    fun close() {
        val keepConnection = retainedChannel != null && retainedChannel === channel
        discoveryGeneration++
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        peersCallback = null
        connectCallbacks = null
        pendingPeer = null
        connecting = false
        busy = false
        main.removeCallbacksAndMessages(null)
        manager?.let { p2pManager ->
            channel?.let { p2pChannel ->
                runCatching { p2pManager.stopPeerDiscovery(p2pChannel, null) }
                if (!keepConnection) {
                    runCatching { p2pManager.cancelConnect(p2pChannel, null) }
                    if (Build.VERSION.SDK_INT >= 27) {
                        runCatching { p2pChannel.close() }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerReceiver() {
        if (receiver != null) return
        val callback = object : BroadcastReceiver() {
            override fun onReceive(source: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val enabled = intent.getIntExtra(
                            WifiP2pManager.EXTRA_WIFI_STATE,
                            WifiP2pManager.WIFI_P2P_STATE_DISABLED,
                        ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        if (!enabled) fail("系统 Wi-Fi Direct 未开启")
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION ->
                        requestPeers(discoveryGeneration, reportEmpty = false)
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val info = intent.getParcelableExtra<WifiP2pInfo>(
                            WifiP2pManager.EXTRA_WIFI_P2P_INFO,
                        )
                        if (info?.groupFormed == true) {
                            pollConnection(pendingPeer?.name ?: "车机", 1)
                        }
                    }
                }
            }
        }
        receiver = callback
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(callback, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(callback, filter)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers(generation: Int, reportEmpty: Boolean) {
        val p2pManager = manager ?: return
        val p2pChannel = channel ?: return
        runCatching {
            p2pManager.requestPeers(p2pChannel) { list ->
                if (generation != discoveryGeneration) return@requestPeers
                val peers = list.deviceList
                    .filter { isVehiclePeer(it) }
                    .map { Peer(it.deviceName.ifBlank { it.deviceAddress }, it.deviceAddress) }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
                if (peers.isNotEmpty() || reportEmpty) peersCallback?.invoke(peers)
            }
        }
    }

    private fun pollPeers(generation: Int, attemptsLeft: Int) {
        if (generation != discoveryGeneration) return
        requestPeers(generation, reportEmpty = attemptsLeft <= 1)
        if (attemptsLeft > 1) {
            main.postDelayed({
                pollPeers(generation, attemptsLeft - 1)
            }, 600L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun pollConnection(peerName: String, attemptsLeft: Int) {
        if (!connecting) return
        val p2pManager = manager ?: return fail("Wi-Fi Direct 通道不可用")
        val p2pChannel = channel ?: return fail("Wi-Fi Direct 通道不可用")
        runCatching {
            p2pManager.requestConnectionInfo(p2pChannel) { info ->
                if (info?.groupFormed == true) {
                    p2pManager.requestGroupInfo(p2pChannel) { group ->
                        val wanted = pendingPeer
                        if (group != null && wanted != null && matchesGroup(wanted, group)) {
                            MiniState.log("[P2P] group formed while connecting to $peerName")
                            resolveRoute(context, group, info, 20) { route ->
                                if (route == null) {
                                    fail("P2P 接口或 IPv4 尚未就绪")
                                } else {
                                    connecting = false
                                    busy = false
                                    retainConnection(
                                        context,
                                        p2pManager,
                                        p2pChannel,
                                        route,
                                        group.networkName.orEmpty(),
                                    )
                                    MiniState.log(
                                        "[P2P] connected group=${group.networkName} " +
                                            "iface=${route.interfaceName} " +
                                            "local=${route.localAddress.hostAddress} " +
                                            "owner=${route.remoteAddress.hostAddress} " +
                                            "network=${route.network != null}",
                                    )
                                    connectCallbacks?.onConnected?.invoke(
                                        route,
                                        group.networkName.orEmpty(),
                                    )
                                    connectCallbacks = null
                                }
                            }
                            return@requestGroupInfo
                        }
                        retryOrFail(peerName, attemptsLeft, "P2P 组主身份与所选车机不符")
                    }
                } else {
                    retryOrFail(peerName, attemptsLeft, "连接 $peerName 超时")
                }
            }
        }.onFailure {
            fail("读取 P2P 连接状态失败：${it.javaClass.simpleName}")
        }
    }

    private fun retryOrFail(peerName: String, attemptsLeft: Int, message: String) {
        if (attemptsLeft <= 1) {
            fail(message)
        } else {
            main.postDelayed({
                pollConnection(peerName, attemptsLeft - 1)
            }, 500L)
        }
    }

    private fun matchesGroup(peer: Peer, group: WifiP2pGroup): Boolean {
        val owner = group.owner ?: return false
        if (group.isGroupOwner) return false
        return owner.deviceAddress.equals(peer.address, ignoreCase = true) ||
            owner.deviceName.equals(peer.name, ignoreCase = true) ||
            group.networkName.equals(peer.name, ignoreCase = true)
    }

    private fun isVehiclePeer(device: WifiP2pDevice): Boolean =
        device.deviceName.isNotBlank() || device.deviceAddress.isNotBlank()

    private fun fail(message: String) {
        connecting = false
        busy = false
        main.removeCallbacksAndMessages(null)
        connectCallbacks?.onError?.invoke(message)
        connectCallbacks = null
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持"
        WifiP2pManager.BUSY -> "P2P 正忙"
        WifiP2pManager.ERROR -> "系统错误"
        else -> "错误码 $reason"
    }

    private fun hasP2pPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
}
