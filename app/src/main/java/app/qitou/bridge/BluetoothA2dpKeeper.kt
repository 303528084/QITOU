package app.qitou.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * Reuses an existing A2DP link whenever possible and only makes a small,
 * backed-off number of connection requests while the bike is clearly disconnected.
 */
class BluetoothA2dpKeeper(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    @Volatile private var proxy: BluetoothProfile? = null
    @Volatile private var profileRequested = false
    private var connectionAttempts = 0
    private var nextAttemptAt = 0L
    private var lastReportedState: A2dpLinkState? = null
    private val adapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter
    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            proxy = service
            connectionAttempts = 0
            nextAttemptAt = 0L
            lastReportedState = null
            if (AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH) {
                MiniState.setBluetooth("正在检查车机蓝牙", Stage.WAIT)
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            proxy = null
            profileRequested = false
            connectionAttempts = 0
            nextAttemptAt = 0L
            lastReportedState = null
            if (AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH) {
                MiniState.setBluetooth("蓝牙服务已断开", Stage.ERROR)
            }
        }
    }

    fun start() {
        if (running) return
        AudioVolumeStore.attach(context)
        running = true
        val useBikeAudio =
            AudioVolumeStore.current.outputRoute == AudioOutputRoute.BIKE_BLUETOOTH
        MiniState.setBluetooth(
            if (useBikeAudio) "正在检查车机蓝牙" else "手机音频模式，不主动连接车机蓝牙",
            if (useBikeAudio) Stage.WAIT else Stage.OFF,
        )
        worker = thread(name = "a2dp-keeper", isDaemon = true) {
            while (running) {
                try {
                    if (AudioVolumeStore.current.outputRoute != AudioOutputRoute.BIKE_BLUETOOTH) {
                        connectionAttempts = 0
                        nextAttemptAt = 0L
                        lastReportedState = null
                        MiniState.setBluetooth("手机音频模式，不主动连接车机蓝牙", Stage.OFF)
                        Thread.sleep(5_000)
                        continue
                    }
                    if (!hasBluetoothPermission()) {
                        MiniState.setBluetooth("需要蓝牙权限", Stage.ERROR)
                        Thread.sleep(5_000)
                        continue
                    }
                    val a = adapter
                    if (a == null) {
                        MiniState.setBluetooth("手机不支持蓝牙", Stage.ERROR)
                        Thread.sleep(5_000)
                        continue
                    }
                    if (!a.isEnabled) {
                        MiniState.setBluetooth("蓝牙未开启", Stage.ERROR)
                        Thread.sleep(5_000)
                        continue
                    }
                    if (!profileRequested) {
                        profileRequested = true
                        val requested = runCatching {
                            a.getProfileProxy(context, listener, BluetoothProfile.A2DP)
                        }.getOrElse {
                            profileRequested = false
                            log("[BT] A2DP profile unavailable: ${it.javaClass.simpleName}")
                            false
                        }
                        if (!requested) {
                            profileRequested = false
                            log("[BT] A2DP profile request was rejected")
                        }
                    }
                    val bike = findPairedBike(a)
                    if (bike == null) {
                        MiniState.setBluetooth("未找到已配对的车机", Stage.ERROR)
                    } else {
                        reconcileConnection(bike)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (error: Exception) {
                    log("[BT] A2DP check failed: ${error.javaClass.simpleName}")
                    MiniState.setBluetooth("蓝牙检查失败", Stage.ERROR)
                }
                try {
                    Thread.sleep(5_000)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun reconcileConnection(device: BluetoothDevice) {
        val service = proxy
        if (service == null) {
            MiniState.setBluetooth("A2DP 服务未就绪", Stage.WAIT)
            return
        }
        val connected = runCatching {
            service.connectedDevices.orEmpty().any { it.address == device.address }
        }.getOrDefault(false)
        val rawState = if (connected) {
            BluetoothProfile.STATE_CONNECTED
        } else {
            runCatching { service.getConnectionState(device) }.getOrNull()
        }
        val state = A2dpReconnectPolicy.mapState(rawState)
        val name = safeDeviceName(device) ?: "车机"
        if (state != lastReportedState) {
            lastReportedState = state
            log("[BT] A2DP $name state=${state.name.lowercase()} raw=${rawState ?: "unknown"}")
        }
        val now = SystemClock.elapsedRealtime()
        when (state) {
            A2dpLinkState.CONNECTED -> {
                connectionAttempts = 0
                nextAttemptAt = 0L
                MiniState.setBluetooth("A2DP 已连接 · $name", Stage.OK)
            }
            A2dpLinkState.CONNECTING -> {
                MiniState.setBluetooth("A2DP 连接中 · 等待系统完成", Stage.WAIT)
            }
            A2dpLinkState.DISCONNECTING -> {
                MiniState.setBluetooth("A2DP 正在断开，等待系统状态稳定", Stage.WAIT)
            }
            A2dpLinkState.UNKNOWN -> {
                MiniState.setBluetooth("正在读取 A2DP 状态", Stage.WAIT)
            }
            A2dpLinkState.DISCONNECTED -> {
                if (A2dpReconnectPolicy.shouldRequest(
                        state = state,
                        attempts = connectionAttempts,
                        now = now,
                        nextAttemptAt = nextAttemptAt,
                    )
                ) {
                    connectionAttempts++
                    val accepted = connect(device, state)
                    nextAttemptAt = if (connectionAttempts >= A2dpReconnectPolicy.MAX_ATTEMPTS) {
                        Long.MAX_VALUE
                    } else {
                        now + A2dpReconnectPolicy.delayAfterAttempt(connectionAttempts)
                    }
                    MiniState.setBluetooth(
                        if (accepted) {
                            "A2DP 未连接，已请求系统连接"
                        } else {
                            "A2DP 请求未被系统接受"
                        },
                        Stage.WAIT,
                    )
                } else if (connectionAttempts >= A2dpReconnectPolicy.MAX_ATTEMPTS) {
                    MiniState.setBluetooth(
                        "A2DP 未连接，请在系统蓝牙中手动连接",
                        Stage.ERROR,
                    )
                } else {
                    MiniState.setBluetooth("A2DP 未连接，等待系统状态", Stage.WAIT)
                }
            }
        }
    }

    private fun connect(device: BluetoothDevice, state: A2dpLinkState): Boolean {
        if (!hasBluetoothPermission()) {
            MiniState.setBluetooth("蓝牙权限已撤销", Stage.ERROR)
            return false
        }
        val service = proxy ?: return false
        try {
            val result = service.javaClass.getMethod("connect", BluetoothDevice::class.java)
                .invoke(service, device)
            val accepted = result !is Boolean || result as Boolean
            log(
                "[BT] A2DP request attempt=$connectionAttempts " +
                    "state=${state.name.lowercase()} accepted=$accepted " +
                    "device=${safeDeviceName(device) ?: "车机"}",
            )
            return accepted
        } catch (error: Exception) {
            log("[BT] A2DP connect unavailable: ${error.javaClass.simpleName}")
            MiniState.setBluetooth("A2DP 无法自动连接，请在系统蓝牙中连接", Stage.ERROR)
            return false
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun findPairedBike(adapter: BluetoothAdapter): BluetoothDevice? {
        if (!hasBluetoothPermission()) return null
        return runCatching {
            val savedName = MotoVehiclePrefs.load(context)?.displayName
            adapter.bondedDevices.orEmpty()
                .map { device ->
                    device to DashboardBluetoothMatcher.score(
                        safeDeviceName(device),
                        savedName,
                    )
                }
                .filter { it.second > 0 }
                .maxByOrNull { it.second }
                ?.first
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String? {
        if (!hasBluetoothPermission()) return null
        return runCatching { device.name }.getOrNull()
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
        val a = adapter
        val p = proxy
        if (a != null && p != null) {
            runCatching { a.closeProfileProxy(BluetoothProfile.A2DP, p) }
        }
        proxy = null
        profileRequested = false
        if (!running) MiniState.setBluetooth("未连接", Stage.OFF)
    }
}
