// SPDX-License-Identifier: AGPL-3.0-only
// Local-only hotspot workflow informed by the MOTO-HUB EasyConn implementation.
package app.qitou.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal class PhoneHostedHotspot(
    context: Context,
    private val log: (String) -> Unit,
) {
    data class Credentials(
        val ssid: String,
        val password: String,
        val auth: String,
        val localAddress: Inet4Address,
        val interfaceName: String,
        val prefixLength: Int,
    )

    private val appContext = context.applicationContext
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var callback: ((Result<Credentials>) -> Unit)? = null
    private var previousAddresses: Set<String> = emptySet()
    private var previousInterfaces: Set<String> = emptySet()
    private var attempts = 0

    private data class HostedAddress(
        val interfaceName: String,
        val address: Inet4Address,
        val prefixLength: Int,
    )

    @SuppressLint("MissingPermission")
    fun start(timeoutMs: Long = 20_000L, onResult: (Result<Credentials>) -> Unit) {
        if (closed.get()) {
            onResult(Result.failure(IllegalStateException("手机热点已释放")))
            return
        }
        val manager = wifi ?: run {
            onResult(Result.failure(IllegalStateException("手机不支持 Wi-Fi 热点")))
            return
        }
        callback = onResult
        previousAddresses = localIpv4Addresses().toSet()
        previousInterfaces = interfaceNames()
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(granted: WifiManager.LocalOnlyHotspotReservation) {
                reservation = granted
                if (closed.get()) {
                    runCatching { granted.close() }
                    finish(Result.failure(IllegalStateException("手机热点启动后被关闭")))
                    return
                }
                val creds = readCredentials(granted)
                if (creds == null) {
                    finish(Result.failure(IllegalStateException("无法读取手机热点名称或密码")))
                    return
                }
                log("[EC-BTP] 手机热点已启动：${creds.ssid}（${creds.auth}）")
                awaitHostedAddress(creds)
            }

            override fun onStopped() {
                log("[EC-BTP] 手机热点已停止")
            }

            override fun onFailed(reason: Int) {
                finish(
                    Result.failure(
                        IllegalStateException(
                            when (reason) {
                                ERROR_INCOMPATIBLE_MODE ->
                                    "手机当前无法创建热点，请先关闭系统热点或其他网络共享功能"
                                ERROR_TETHERING_DISALLOWED ->
                                    "系统或运营商禁止创建热点"
                                ERROR_NO_CHANNEL ->
                                    "没有可用的 Wi-Fi 信道，请关闭再打开 Wi-Fi 后重试"
                                else ->
                                    "手机热点启动失败（$reason）"
                            },
                        ),
                    ),
                )
            }
        }
        try {
            manager.startLocalOnlyHotspot(callback, handler)
            handler.postDelayed({
                if (reservation == null && !closed.get()) {
                    finish(Result.failure(IllegalStateException("手机热点启动超时")))
                }
            }, timeoutMs)
        } catch (error: Exception) {
            finish(
                Result.failure(
                    IllegalStateException(
                        "无法启动手机热点：${error.message ?: error.javaClass.simpleName}。" +
                            "请先关闭系统热点后重试",
                        error,
                    ),
                ),
            )
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        callback = null
        handler.removeCallbacksAndMessages(null)
        val active = reservation
        reservation = null
        if (active != null) log("[EC-BTP] 释放手机热点")
        runCatching { active?.close() }
    }

    private fun awaitHostedAddress(base: Credentials) {
        attempts = 0
        val poll = object : Runnable {
            override fun run() {
                if (closed.get()) return
                val found = newlyCreatedAddress()
                if (found != null) {
                    finish(Result.success(base.copy(
                        localAddress = found.address,
                        interfaceName = found.interfaceName,
                        prefixLength = found.prefixLength,
                    )))
                    return
                }
                if (++attempts >= 40) {
                    finish(Result.failure(IllegalStateException("手机热点已启动，但没有取得本机热点 IP")))
                    return
                }
                handler.postDelayed(this, 250L)
            }
        }
        handler.post(poll)
    }

    private fun newlyCreatedAddress(): HostedAddress? {
        val interfaces = runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())
        val uplinkAddresses = internetWifiAddresses()
        val candidates = interfaces.filter { iface ->
            runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
        }.flatMap { iface ->
            runCatching {
                iface.interfaceAddresses.mapNotNull { interfaceAddress ->
                    val ipv4 = interfaceAddress.address as? Inet4Address ?: return@mapNotNull null
                    if (!ipv4.isSiteLocalAddress && !ipv4.isLinkLocalAddress) return@mapNotNull null
                    HostedAddress(
                        interfaceName = iface.name ?: "network",
                        address = ipv4,
                        prefixLength = interfaceAddress.networkPrefixLength.toInt(),
                    )
                }
            }.getOrDefault(emptyList<HostedAddress>())
        }
        return candidates
            .filter { candidate ->
                val host = candidate.address.hostAddress
                host != null && host !in previousAddresses && host !in uplinkAddresses
            }
            .sortedWith(
                compareBy<HostedAddress> { addressPriority(it.interfaceName) }
                    .thenBy { it.address.hostAddress },
            )
            .firstOrNull()
    }

    private fun addressPriority(name: String): Int {
        val newInterfacePenalty = if (name in previousInterfaces) 2 else 0
        return newInterfacePenalty + when {
            name.startsWith("ap") ||
                name.startsWith("softap") ||
                name.startsWith("swlan") -> 0
            name.startsWith("p2p") -> 1
            WLAN_WITH_INDEX.matches(name) && name != "wlan0" -> 1
            name == "wlan0" -> 3
            else -> 4
        }
    }

    @Suppress("DEPRECATION")
    private fun internetWifiAddresses(): Set<String> =
        runCatching {
            val manager = connectivity ?: return@runCatching emptySet()
            manager.allNetworks.flatMap { network ->
                val capabilities = manager.getNetworkCapabilities(network)
                    ?: return@flatMap emptyList()
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    return@flatMap emptyList()
                }
                manager.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull {
                    (it.address as? Inet4Address)?.hostAddress
                }
            }.toSet()
        }.getOrDefault(emptySet())

    private fun localIpv4Addresses(): List<String> =
        runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                .flatMap { iface ->
                    java.util.Collections.list(iface.inetAddresses).mapNotNull {
                        (it as? Inet4Address)?.hostAddress
                    }
                }
        }.getOrDefault(emptyList())

    private fun interfaceNames(): Set<String> =
        runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .mapNotNull { it.name }
                .toSet()
        }.getOrDefault(emptySet())

    private fun finish(result: Result<Credentials>) {
        if (closed.get() && result.isSuccess) return
        val active = callback
        callback = null
        active?.invoke(result)
    }

    private fun readCredentials(
        reservation: WifiManager.LocalOnlyHotspotReservation,
    ): Credentials? {
        if (Build.VERSION.SDK_INT >= 30) {
            val configuration = runCatching { reservation.softApConfiguration }.getOrNull()
                ?: return null
            val ssid = if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    configuration.wifiSsid?.bytes?.toString(StandardCharsets.UTF_8)
                }.getOrNull()
            } else {
                @Suppress("DEPRECATION")
                runCatching { configuration.ssid }.getOrNull()
            }?.trim()?.removeSurrounding("\"")
                ?: return null
            val auth = when (runCatching { configuration.securityType }.getOrNull()) {
                SoftApConfiguration.SECURITY_TYPE_OPEN -> "NONE"
                SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "WPA3"
                else -> "WPA2"
            }
            return Credentials(
                ssid,
                configuration.passphrase.orEmpty(),
                auth,
                dummyLocal(),
                "",
                DEFAULT_PREFIX_LENGTH,
            )
        }
        @Suppress("DEPRECATION")
        val configuration = runCatching { reservation.wifiConfiguration }.getOrNull()
            ?: return null
        @Suppress("DEPRECATION")
        val ssid = configuration.SSID?.trim()?.removeSurrounding("\"") ?: return null
        @Suppress("DEPRECATION")
        val auth = if (
            configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)
        ) {
            "NONE"
        } else {
            "WPA2"
        }
        @Suppress("DEPRECATION")
        return Credentials(
            ssid,
            configuration.preSharedKey.orEmpty(),
            auth,
            dummyLocal(),
            "",
            DEFAULT_PREFIX_LENGTH,
        )
    }

    private fun dummyLocal(): Inet4Address =
        (java.net.InetAddress.getByName("192.168.43.1") as Inet4Address)

    private companion object {
        val WLAN_WITH_INDEX = Regex("""wlan\d+""")
        const val DEFAULT_PREFIX_LENGTH = 24
        const val ERROR_NO_CHANNEL = WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL
        const val ERROR_INCOMPATIBLE_MODE = WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE
        const val ERROR_TETHERING_DISALLOWED =
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED
    }
}
