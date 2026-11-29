package app.qitou.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper

/**
 * Owns the motorcycle SoftAP association and keeps trying to restore it while the
 * foreground service is alive. WifiNetworkSpecifier requests are terminal after a loss,
 * so re-requesting the same network is required when the dash sleeps or reboots.
 */
object MotoWifi {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var desired: MotoVehicle? = null
    @Volatile private var readyCallback: (() -> Unit)? = null
    @Volatile private var errorCallback: ((String) -> Unit)? = null
    @Volatile private var shouldMaintain = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var reconnectScheduled = false
    @Volatile private var connecting = false
    @Volatile private var p2pSsid: String? = null
    @Volatile private var requestedNetworkSsid: String? = null
    @Volatile private var maintainGeneration = 0
    private var p2pRecovery: Runnable? = null
    private var wifiMonitor: Runnable? = null

    @Volatile var network: Network? = null
        private set

    fun connect(
        context: Context,
        vehicle: MotoVehicle,
        onReady: () -> Unit,
        onError: (String) -> Unit,
    ) {
        MiniState.attach(context)
        if (connecting && desired?.ssid == vehicle.ssid) {
            readyCallback = onReady
            errorCallback = onError
            shouldMaintain = true
            return
        }
        val generation = ++maintainGeneration
        p2pRecovery?.let { main.removeCallbacks(it) }
        p2pRecovery = null
        connecting = false
        synchronized(lock) {
            desired = vehicle
            readyCallback = onReady
            errorCallback = onError
            shouldMaintain = true
        }
        MiniState.setVehicle(vehicle.displayName)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val reusable = findVehicleWifi(context, vehicle.ssid)
        if (reusable != null && !connecting) {
            network = reusable
            p2pSsid = null
            MiniState.setWifi("Wi-Fi 已连接 ${vehicle.ssid}", Stage.OK)
            monitorWifi(context.applicationContext, vehicle.ssid, reusable)
            main.post(onReady)
            return
        }
        network = null
        if (connecting) return
        if (MotoP2p.isP2pSsid(vehicle.ssid)) {
            connecting = true
            MiniState.setWifi("正在恢复 ${vehicle.ssid} · P2P", Stage.WAIT)
            MotoP2p.recoverExisting(
                context = context.applicationContext,
                expectedSsid = vehicle.ssid,
                onConnected = { route, ssid ->
                    if (!shouldMaintain || desired?.ssid != vehicle.ssid) return@recoverExisting
                    network = route.network
                    p2pSsid = ssid
                    connecting = false
                    reconnectAttempts = 0
                    reconnectScheduled = false
                    route.network?.let { runCatching { ProcessNetworkBinding.set(cm, it) } }
                    MiniState.setWifi("P2P 直连 · $ssid", Stage.OK)
                    main.post { readyCallback?.invoke() }
                },
                onUnavailable = {
                    if (shouldMaintain && desired?.ssid == vehicle.ssid) {
                        connecting = false
                        requestJoin(context.applicationContext)
                    }
                },
                isStillWanted = {
                    generation == maintainGeneration && shouldMaintain && desired?.ssid == vehicle.ssid
                },
            )
            return
        }
        requestJoin(context.applicationContext)
    }

    private fun requestJoin(context: Context) {
        val vehicle = desired ?: return
        if (!shouldMaintain) return
        if (MotoP2p.isBusy()) {
            connecting = false
            MiniState.setWifi("正在等待 P2P 搜索完成", Stage.WAIT)
            return
        }
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val existing = findVehicleWifi(app, vehicle.ssid)
        if (existing != null) {
            network = existing
            p2pSsid = null
            connecting = false
            reconnectAttempts = 0
            runCatching { ProcessNetworkBinding.set(cm, existing) }
            MiniState.setWifi("Wi-Fi 已连接 ${vehicle.ssid}", Stage.OK)
            monitorWifi(app, vehicle.ssid, existing)
            main.post { readyCallback?.invoke() }
            return
        }

        unregister(cm, preserveState = true)
        connecting = true
        MiniState.setWifi(
            if (reconnectAttempts == 0) {
                "正在连接 ${vehicle.ssid}"
            } else {
                "正在重连 ${vehicle.ssid} · 第 ${reconnectAttempts + 1} 次"
            },
            Stage.WAIT,
        )

        val specifier = WifiNetworkSpecifier.Builder().apply {
            setSsid(vehicle.ssid)
            if (vehicle.password.isNotBlank()) setWpa2Passphrase(vehicle.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                if (!shouldMaintain || callback !== this || desired?.ssid != vehicle.ssid) return
                network = net
                requestedNetworkSsid = vehicle.ssid
                p2pSsid = null
                connecting = false
                reconnectAttempts = 0
                reconnectScheduled = false
                runCatching { ProcessNetworkBinding.set(cm, net) }
                MiniState.setWifi("Wi-Fi 已连接 ${vehicle.ssid}", Stage.OK)
                MiniState.log("[WIFI] joined ${vehicle.ssid}")
                main.post { readyCallback?.invoke() }
            }

            override fun onUnavailable() {
                if (!shouldMaintain || callback !== this || desired?.ssid != vehicle.ssid) return
                connecting = false
                network = null
                requestedNetworkSsid = null
                MiniState.setWifi("未检测到 ${vehicle.ssid}", Stage.ERROR)
                MiniState.log("[WIFI] ${vehicle.ssid} unavailable")
                failAndStop("车机 Wi-Fi 未连接")
            }

            override fun onLost(net: Network) {
                if (callback !== this || network != net) return
                network = null
                requestedNetworkSsid = null
                connecting = false
                runCatching { ProcessNetworkBinding.set(cm, null) }
                MiniState.setWifi("车机 Wi-Fi 已断开", Stage.ERROR)
                MiniState.log("[WIFI] ${vehicle.ssid} lost")
                scheduleReconnect(app, "lost")
            }
        }

        callback = cb
        try {
            cm.requestNetwork(request, cb, 60_000)
        } catch (error: Exception) {
            connecting = false
            MiniState.setWifi("无法请求车机 Wi-Fi", Stage.ERROR)
            failAndStop(
                "无法发起车机 Wi-Fi 连接：" +
                    (error.message ?: error.javaClass.simpleName),
            )
        }
    }

    private fun scheduleReconnect(context: Context, reason: String) {
        if (!shouldMaintain) return
        if (reconnectAttempts >= 1) {
            failAndStop("车机 Wi-Fi 已断开")
            return
        }
        if (reconnectScheduled) return
        reconnectScheduled = true
        reconnectAttempts++
        val delay = 1_500L
        MiniState.log("[WIFI] reconnect in ${delay}ms ($reason)")
        main.postDelayed({
            reconnectScheduled = false
            if (shouldMaintain && network == null && !connecting) {
                requestJoin(context)
            }
        }, delay)
    }

    private fun failAndStop(message: String) {
        shouldMaintain = false
        connecting = false
        reconnectScheduled = false
        errorCallback?.invoke(message)
    }

    fun release(cm: ConnectivityManager? = null) {
        maintainGeneration++
        shouldMaintain = false
        connecting = false
        reconnectScheduled = false
        reconnectAttempts = 0
        main.removeCallbacksAndMessages(null)
        unregister(cm, preserveState = false)
        readyCallback = null
        errorCallback = null
        desired = null
        p2pSsid = null
        requestedNetworkSsid = null
        network = null
        wifiMonitor = null
        p2pRecovery = null
        runCatching { ProcessNetworkBinding.set(cm, null) }
    }

    fun adoptExternalNetwork(
        context: Context,
        route: MotoP2p.Route,
        ssid: String,
    ): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (MotoP2p.retainedUsableRoute(ssid) == null) return false
        val external = route.network
        if (external != null) {
            val caps = cm.getNetworkCapabilities(external) ?: return false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        }
        unregister(cm, preserveState = true)
        requestedNetworkSsid = null
        network = external
        p2pSsid = ssid
        connecting = false
        reconnectAttempts = 0
        reconnectScheduled = false
        if (external != null) runCatching { ProcessNetworkBinding.set(cm, external) }
        MiniState.setWifi("P2P 直连 · $ssid", Stage.OK)
        MiniState.log("[P2P] network adopted for $ssid")
        return true
    }

    /** Ordinary Wi-Fi and Wi-Fi Direct can be active independently. */
    fun isConnectedToVehicle(context: Context, expectedSsid: String): Boolean {
        if (MotoP2p.retainedUsableRoute(expectedSsid) != null) return true
        if (p2pSsid.equals(expectedSsid, ignoreCase = true)) return false
        return findVehicleWifi(context, expectedSsid) != null
    }

    internal fun onP2pConnectionUnavailable(context: Context?, ssid: String, confirmedLost: Boolean) {
        if (!p2pSsid.equals(ssid, ignoreCase = true)) return
        network = null
        connecting = false
        val text = if (confirmedLost) "P2P 已断开" else "P2P 连接待确认"
        MiniState.setWifi(text, if (confirmedLost) Stage.ERROR else Stage.WAIT)
        // Do not tear down the phone-side CarLife session merely because a group query timed out.
        if (context != null) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            runCatching { ProcessNetworkBinding.set(cm, null) }
            scheduleP2pRecovery(context.applicationContext, ssid, maintainGeneration)
        }
    }

    private fun scheduleP2pRecovery(context: Context, ssid: String, generation: Int) {
        if (p2pRecovery != null || !shouldMaintain || generation != maintainGeneration ||
            !desired?.ssid.equals(ssid, ignoreCase = true)
        ) return
        fun wanted(): Boolean = shouldMaintain && generation == maintainGeneration &&
            desired?.ssid.equals(ssid, ignoreCase = true) && p2pSsid.equals(ssid, ignoreCase = true)
        val recovery = Runnable {
            p2pRecovery = null
            if (!wanted()) return@Runnable
            MotoP2p.recoverExisting(
                context = context,
                expectedSsid = ssid,
                onConnected = { route, actualSsid ->
                    if (wanted()) {
                        network = route.network
                        val cm = context.getSystemService(ConnectivityManager::class.java)
                        route.network?.let { runCatching { ProcessNetworkBinding.set(cm, it) } }
                        MiniState.setWifi("P2P 直连 · $actualSsid", Stage.OK)
                        MiniState.log("[P2P] existing vehicle group confirmed again")
                    }
                },
                onUnavailable = {
                    if (wanted()) scheduleP2pRecovery(context, ssid, generation)
                },
                isStillWanted = ::wanted,
            )
        }
        p2pRecovery = recovery
        main.postDelayed(recovery, 3_000L)
    }

    private fun findVehicleWifi(context: Context, expectedSsid: String): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // An active SSID-specific request is evidence even if Android redacts WifiInfo.ssid.
        network?.takeIf { current ->
            callback != null && requestedNetworkSsid.equals(expectedSsid, ignoreCase = true) &&
                cm.getNetworkCapabilities(current)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }?.let { return it }
        val candidates = cm.allNetworks.filter { candidate ->
            cm.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                cm.getLinkProperties(candidate)?.interfaceName?.startsWith("p2p") != true
        }
        val wifi = context.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val ordinarySsid = if (candidates.size == 1 && wifi?.isWifiEnabled == true) {
            runCatching { wifi.connectionInfo?.ssid }.getOrNull()
        } else {
            null
        }
        return candidates.firstOrNull { candidate ->
            val info = cm.getNetworkCapabilities(candidate)?.transportInfo as? WifiInfo
            val reported = info?.ssid
            val observed = reported?.takeIf {
                it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true)
            } ?: ordinarySsid
            VehicleWifiPolicy.matchesSsid(expectedSsid, observed)
        }
    }

    private fun monitorWifi(context: Context, ssid: String, expectedNetwork: Network) {
        wifiMonitor?.let { main.removeCallbacks(it) }
        val poll = object : Runnable {
            override fun run() {
                if (!shouldMaintain || desired?.ssid != ssid || network != expectedNetwork) return
                if (findVehicleWifi(context, ssid) != expectedNetwork) {
                    network = null
                    connecting = false
                    MiniState.setWifi("车机 Wi-Fi 连接待确认", Stage.WAIT)
                    MiniState.log("[WIFI] current SSID or network no longer matches $ssid")
                    scheduleReconnect(context, "network verification")
                } else {
                    main.postDelayed(this, 2_000L)
                }
            }
        }
        wifiMonitor = poll
        main.postDelayed(poll, 2_000L)
    }

    private fun unregister(cm: ConnectivityManager?, preserveState: Boolean) {
        callback?.let { cb -> cm?.let { runCatching { it.unregisterNetworkCallback(cb) } } }
        callback = null
        if (!preserveState) connecting = false
    }
}

internal object VehicleWifiPolicy {
    fun matchesSsid(expected: String, observed: String?): Boolean {
        val current = observed?.trim('"')?.takeIf {
            it.isNotBlank() && !it.equals("<unknown ssid>", ignoreCase = true)
        } ?: return false
        return expected.isNotBlank() && expected == current
    }
}
