// SPDX-License-Identifier: AGPL-3.0-only
// EasyConn EC-BTP provisioning adapted from MOTO-HUB.
package app.qitou.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Puts an EasyConn dashboard onto a phone-hosted network over EC-BTP.
 *
 * The QR can carry only modelid/sn/action/bm. For action bit 7 the dash creates no
 * access point; it waits for this Bluetooth exchange, joins the local-only hotspot,
 * and reports the address where the existing PXC transport can reach it.
 */
@SuppressLint("MissingPermission")
class EcBtpProvisioner(
    context: Context,
    private val expectedDashMac: String?,
    private val log: (String) -> Unit,
) {
    data class Provisioned(
        val route: MotoP2p.Route,
        val dashName: String,
        val modelId: String?,
    )

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val bluetooth =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private val hotspot = PhoneHostedHotspot(appContext, log)
    private val closed = AtomicBoolean(false)
    private val scanActive = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val discoveryStarted = AtomicBoolean(false)
    private val exchangeStarted = AtomicBoolean(false)
    private val buildNetRequested = AtomicBoolean(false)
    private val hotspotStarted = AtomicBoolean(false)
    private val sweepStarted = AtomicBoolean(false)
    private val assembler = EcBtpNetProtocol.FrameAssembler()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var inFlightFrame: ByteArray? = null
    private var inFlightAttempts = 0
    private var writeGeneration = 0L
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyUuid: UUID? = null
    private var callback: ((Result<Provisioned>) -> Unit)? = null
    private var dashName = "凯越 450RR"
    private var modelId: String? = null
    private var hotspotCredentials: PhoneHostedHotspot.Credentials? = null
    private var completed = false
    private var authRetries = 0
    private var handshakeNudged = false
    @Volatile private var sweepExecutor: ExecutorService? = null

    @SuppressLint("MissingPermission")
    fun start(timeoutMs: Long = 45_000L, onResult: (Result<Provisioned>) -> Unit) {
        if (callback != null || gatt != null) {
            onResult(Result.failure(IllegalStateException("EC-BTP 配网已经启动")))
            return
        }
        callback = onResult
        MiniState.setWifi("正在通过蓝牙连接凯越仪表", Stage.WAIT)
        val adapter = bluetooth
        if (adapter == null) {
            fail("手机不支持蓝牙")
            return
        }
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            fail("请先打开手机蓝牙")
            return
        }
        if (!hasPermissions()) {
            fail("需要蓝牙扫描和连接权限")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            fail("当前手机无法进行 BLE 扫描")
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (closed.get() || gatt != null) return
                if (!dashMatches(result)) return
                val device = result.device ?: return
                dashName = safeDeviceName(device)
                stopScan()
                connect(device)
            }

            override fun onScanFailed(errorCode: Int) {
                fail("BLE 扫描失败（$errorCode）")
            }
        }
        scanCallback = callback
        val filters = ADVERTISED_UUIDS.map {
            ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build()
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanActive.set(true)
            scanner.startScan(filters, settings, callback)
            log("[EC-BTP] 正在扫描凯越仪表蓝牙")
        } catch (error: Exception) {
            fail("无法开始蓝牙扫描：${error.message ?: error.javaClass.simpleName}")
            return
        }
        main.postDelayed({
            if (!connected.get() && !completed) {
                fail("未发现凯越仪表蓝牙，请保持仪表停留在车机互联页面")
            }
        }, timeoutMs)
        main.postDelayed({
            if (!completed) fail("凯越仪表蓝牙配网超时")
        }, timeoutMs + 20_000L)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        callback = null
        main.removeCallbacksAndMessages(null)
        sweepExecutor?.shutdownNow()
        sweepExecutor = null
        stopScan()
        hotspot.close()
        gatt?.let { active ->
            runCatching { active.disconnect() }
            runCatching { active.close() }
        }
        gatt = null
        writeCharacteristic = null
        writeQueue.clear()
        HostedNetworkRoute.clear(this)
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        log("[EC-BTP] 连接 ${safeDeviceName(device)} [${device.address}]")
        gatt = device.connectGatt(
            appContext,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(
                    active: BluetoothGatt,
                    status: Int,
                    newState: Int,
                ) {
                    if (closed.get()) return
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        connected.set(true)
                        log("[EC-BTP] 蓝牙已连接，协商 MTU")
                        if (!runCatching { active.requestMtu(PREFERRED_MTU) }.getOrDefault(false)) {
                            startDiscoveryOnce(active)
                        }
                        main.postDelayed(
                            { startDiscoveryOnce(active) },
                            MTU_TIMEOUT_MS,
                        )
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connected.set(false)
                        if (!completed) fail("凯越仪表蓝牙连接已断开（$status）")
                    }
                }

                override fun onMtuChanged(active: BluetoothGatt, mtu: Int, status: Int) {
                    log("[EC-BTP] MTU=$mtu")
                    startDiscoveryOnce(active)
                }

                override fun onServicesDiscovered(active: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        fail("凯越蓝牙服务发现失败（$status）")
                        return
                    }
                    val service = SERVICE_UUIDS.firstNotNullOfOrNull {
                        runCatching { active.getService(it) }.getOrNull()
                    }
                    if (service == null) {
                        val unsupported = UNSUPPORTED_SERVICE_UUIDS.any {
                            runCatching { active.getService(it) }.getOrNull() != null
                        }
                        fail(if (unsupported) "凯越蓝牙使用了尚未支持的 b364 变体" else "未找到 EC-BTP 服务")
                        return
                    }
                    prepareService(active, service)
                }

                override fun onDescriptorWrite(
                    active: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int,
                ) {
                    if (descriptor.uuid != CCC_UUID) return
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        log("[EC-BTP] 通知订阅失败 status=$status")
                    }
                    beginExchange()
                }

                override fun onCharacteristicWrite(
                    active: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        log("[EC-BTP] 蓝牙写入失败 status=$status")
                    }
                    finishWrite(retry = status != BluetoothGatt.GATT_SUCCESS)
                }

                @Deprecated("Android 12 notification callback")
                override fun onCharacteristicChanged(
                    active: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                ) {
                    @Suppress("DEPRECATION")
                    receive(characteristic.uuid, characteristic.value ?: return)
                }

                override fun onCharacteristicChanged(
                    active: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                ) {
                    receive(characteristic.uuid, value)
                }
            },
            BluetoothDevice.TRANSPORT_LE,
        )
        if (gatt == null) fail("无法建立蓝牙连接")
    }

    @SuppressLint("MissingPermission")
    private fun prepareService(active: BluetoothGatt, service: BluetoothGattService) {
        val writable = service.characteristics.firstOrNull {
            it.properties and (
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                ) != 0
        }
        val notifiable = service.characteristics.firstOrNull {
            it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        }
        if (writable == null || notifiable == null) {
            fail("凯越蓝牙服务缺少读写通道")
            return
        }
        writeCharacteristic = writable
        notifyUuid = notifiable.uuid
        runCatching {
            if (!active.setCharacteristicNotification(notifiable, true)) {
                fail("无法启用凯越蓝牙通知")
                return
            }
            val descriptor = notifiable.getDescriptor(CCC_UUID)
            if (descriptor != null) {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                val submitted = active.writeDescriptor(descriptor)
                if (!submitted) {
                    log("[EC-BTP] 通知订阅写入未提交，稍后继续交换")
                }
                main.postDelayed(
                    { beginExchange() },
                    if (submitted) DESCRIPTOR_TIMEOUT_MS else DESCRIPTOR_RETRY_MS,
                )
            } else {
                beginExchange()
            }
        }.onFailure {
            fail("无法订阅凯越蓝牙通知：${it.message}")
        }
    }

    private fun beginExchange() {
        if (!exchangeStarted.compareAndSet(false, true)) return
        if (writeCharacteristic == null) return
        send(EcBtpNetProtocol.clientInfo())
        log("[EC-BTP] 已发送手机信息")
        if (!handshakeNudged) {
            handshakeNudged = true
            main.postDelayed({
                if (!closed.get() && !completed && requestBuildNetOnce()) {
                    log("[EC-BTP] 仪表现主动请求建立网络")
                }
            }, 4_000L)
        }
    }

    private fun receive(characteristicUuid: UUID, chunk: ByteArray) {
        if (closed.get()) return
        if (notifyUuid != null && characteristicUuid != notifyUuid) return
        for (frame in assembler.accept(chunk)) {
            if (answerClock(frame)) continue
            when (frame.command) {
                EcBtpNetProtocol.CMD_CLIENT_INFO,
                EcBtpNetProtocol.CMD_HANDSHAKE_RESPONSE -> {
                    val handshake = EcBtpNetProtocol.parseHandshake(frame.payload)
                    if (handshake == null) {
                        requestBuildNetOnce()
                        continue
                    }
                    modelId = handshake.modelId ?: modelId
                    log(
                        "[EC-BTP] 仪表握手 supportFunction=${handshake.supportFunction}" +
                            (handshake.modelId?.let { " modelId=$it" } ?: ""),
                    )
                    if (!handshake.supportsBuildNet) {
                        fail("凯越仪表蓝牙不支持建立网络")
                        return
                    }
                    requestBuildNetOnce()
                }

                EcBtpNetProtocol.CMD_REQUEST_BUILD_NET -> handleBuildNet(frame.payload)
                EcBtpNetProtocol.CMD_NOTIFY_CAR_NET_INFO -> handleCarNet(frame.payload)
                else -> log(
                    "[EC-BTP] 收到命令 0x${(frame.command.toInt() and 0xFF).toString(16)}" +
                        " (${frame.payload.size} bytes)",
                )
            }
        }
    }

    private fun handleBuildNet(payload: ByteArray) {
        val status = EcBtpNetProtocol.parseBuildNet(payload) ?: return
        when (status.status) {
            EcBtpNetProtocol.STATUS_USE_PHONE_AP -> startHotspot(status.frequencyMhz)
            EcBtpNetProtocol.STATUS_ALREADY_BUILT ->
                MiniState.setWifi("仪表已连接网络，等待回报地址", Stage.WAIT)
            EcBtpNetProtocol.STATUS_PHONE_JOINS_DASH ->
                fail("仪表要求手机加入车机热点，与当前二维码模式不一致")
            EcBtpNetProtocol.STATUS_AUTH_FAILED -> fail("仪表拒绝了手机蓝牙授权")
            EcBtpNetProtocol.STATUS_AUTH_PENDING -> {
                if (authRetries++ >= 5) {
                    fail("仪表一直处于蓝牙授权中")
                } else {
                    main.postDelayed({ requestBuildNetOnce(force = true) }, 1_000L)
                }
            }
            else -> log("[EC-BTP] 未知建网状态 ${status.status}")
        }
    }

    private fun startHotspot(frequencyMhz: Int) {
        if (!hotspotStarted.compareAndSet(false, true)) return
        MiniState.setWifi("正在创建供仪表加入的手机热点", Stage.WAIT)
        log("[EC-BTP] 仪表请求手机热点${if (frequencyMhz > 0) " ($frequencyMhz MHz)" else ""}")
        hotspot.start { result ->
            result.onSuccess { credentials ->
                hotspotCredentials = credentials
                val localIp = credentials.localAddress.hostAddress
                if (localIp == null) {
                    fail("无法读取手机热点 IP")
                    return@onSuccess
                }
                val frame = EcBtpNetProtocol.phoneApInfo(
                    ssid = credentials.ssid,
                    password = credentials.password,
                    auth = credentials.auth,
                    ip = localIp,
                )
                if (frame == null) {
                    fail("热点参数过长，无法发送给仪表")
                } else {
                    send(frame)
                    MiniState.setWifi(
                        "手机热点 ${credentials.ssid} · 等待仪表加入",
                        Stage.WAIT,
                    )
                    main.postDelayed(
                        {
                            if (!completed) {
                                beginAddressSweep(credentials, "仪表未在时限内回报地址")
                            }
                        },
                        ADDRESS_REPORT_GRACE_MS,
                    )
                }
            }.onFailure { fail(it.message ?: "手机热点启动失败") }
        }
    }

    private fun handleCarNet(payload: ByteArray) {
        val entries = EcBtpNetProtocol.parseCarNetInterfaces(payload)
        val credentials = hotspotCredentials ?: return
        val reported = entries.mapNotNull { parseIpv4(it.ip) }
        val dashIp = reported.firstOrNull { address ->
            HostedSubnet.sharesSubnet(
                address,
                credentials.localAddress,
                credentials.prefixLength,
            )
        }
        if (dashIp == null) {
            log(
                "[EC-BTP] 仪表回报地址不在热点子网 entries=" +
                    entries.joinToString { "${it.name ?: "?"}=${it.ip}" },
            )
            beginAddressSweep(credentials, "仪表回报地址无效")
            return
        }
        completeProvisioning(credentials, dashIp)
    }

    private fun completeProvisioning(
        credentials: PhoneHostedHotspot.Credentials,
        dashIp: Inet4Address,
    ) {
        if (completed || closed.get()) return
        val route = MotoP2p.Route(
            interfaceName = credentials.interfaceName,
            localAddress = credentials.localAddress,
            remoteAddress = dashIp,
            network = null,
        )
        HostedNetworkRoute.set(this, route)
        send(EcBtpNetProtocol.buildNetFinished())
        complete(
            Result.success(
                Provisioned(
                    route = route,
                    dashName = dashName,
                    modelId = modelId,
                ),
            ),
        )
    }

    private fun beginAddressSweep(
        credentials: PhoneHostedHotspot.Credentials,
        reason: String,
    ) {
        if (completed || closed.get()) return
        if (!sweepStarted.compareAndSet(false, true)) return
        log("[EC-BTP] $reason，开始扫描热点子网 ${MotoLink.PORT_PROBE}")
        MiniState.setWifi("正在热点子网内查找仪表", Stage.WAIT)
        thread(name = "ec-btp-subnet-sweep", isDaemon = true) {
            val executor = Executors.newFixedThreadPool(SWEEP_THREADS)
            sweepExecutor = executor
            val found = try {
                findDashboardOnHostedNetwork(credentials, executor)
            } finally {
                executor.shutdownNow()
                if (sweepExecutor === executor) sweepExecutor = null
            }
            main.post {
                sweepStarted.set(false)
                if (completed || closed.get()) return@post
                if (found != null) {
                    log("[EC-BTP] 子网扫描发现仪表 ${found.hostAddress}")
                    completeProvisioning(credentials, found)
                } else {
                    fail("仪表已加入热点，但未发现车机互联服务")
                }
            }
        }
    }

    private fun findDashboardOnHostedNetwork(
        credentials: PhoneHostedHotspot.Credentials,
        executor: ExecutorService,
    ): Inet4Address? {
        val hosts = HostedSubnet.candidateHosts(
            credentials.localAddress,
            credentials.prefixLength,
        )
        if (hosts.isEmpty()) return null
        val found = AtomicReference<Inet4Address?>(null)
        val latch = CountDownLatch(hosts.size)
        hosts.forEach { host ->
            executor.execute {
                try {
                    if (closed.get() || completed || found.get() != null) return@execute
                    Socket().use { socket ->
                        socket.bind(InetSocketAddress(credentials.localAddress, 0))
                        socket.connect(
                            InetSocketAddress(host, MotoLink.PORT_PROBE),
                            SWEEP_CONNECT_TIMEOUT_MS,
                        )
                        found.compareAndSet(null, host)
                    }
                } catch (_: Exception) {
                } finally {
                    latch.countDown()
                }
            }
        }
        runCatching { latch.await(SWEEP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return found.get()
    }

    private fun answerClock(frame: EcBtpProtocol.Frame): Boolean {
        val reply = when (frame.command) {
            EcBtpProtocol.CMD_SYNC_TIME ->
                EcBtpProtocol.syncTimeReply(
                    System.currentTimeMillis(),
                    java.util.TimeZone.getDefault().rawOffset,
                )
            EcBtpProtocol.CMD_QUERY_TIME -> EcBtpProtocol.queryTimeReply()
            else -> return false
        }
        send(reply)
        return true
    }

    private fun requestBuildNetOnce(force: Boolean = false): Boolean {
        if (closed.get()) return false
        if (!force && !buildNetRequested.compareAndSet(false, true)) return false
        if (force) buildNetRequested.set(true)
        send(EcBtpNetProtocol.requestBuildNet())
        return true
    }

    private fun send(frame: ByteArray) {
        if (closed.get()) return
        synchronized(writeQueue) { writeQueue.addLast(frame) }
        pumpWrite()
    }

    @SuppressLint("MissingPermission")
    private fun pumpWrite() {
        val next: ByteArray
        val active: BluetoothGatt
        val characteristic: BluetoothGattCharacteristic
        val generation: Long
        synchronized(writeQueue) {
            if (writeInFlight || writeQueue.isEmpty()) return
            val g = gatt ?: return
            val c = writeCharacteristic ?: return
            next = writeQueue.removeFirst()
            writeInFlight = true
            inFlightFrame = next
            inFlightAttempts++
            generation = ++writeGeneration
            active = g
            characteristic = c
        }
        val type = if (
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        try {
            val submitted = if (Build.VERSION.SDK_INT >= 33) {
                active.writeCharacteristic(characteristic, next, type) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = type
                @Suppress("DEPRECATION")
                characteristic.value = next
                @Suppress("DEPRECATION")
                active.writeCharacteristic(characteristic)
            }
            if (!submitted) {
                log("[EC-BTP] 蓝牙写入未提交")
                finishWrite(retry = true, expectedGeneration = generation)
            }
        } catch (error: Exception) {
            log("[EC-BTP] 蓝牙写入异常：${error.message}")
            finishWrite(retry = true, expectedGeneration = generation)
        }
        if (
            characteristic.properties and
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 &&
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0
        ) {
            main.postDelayed(
                { finishWrite(expectedGeneration = generation) },
                WRITE_NO_RESPONSE_SETTLE_MS,
            )
        }
        main.postDelayed(
            {
                val stalled = synchronized(writeQueue) {
                    writeInFlight && writeGeneration == generation
                }
                if (stalled) {
                    log("[EC-BTP] 蓝牙写入回调超时，重试")
                    finishWrite(retry = true, expectedGeneration = generation)
                }
            },
            WRITE_CALLBACK_TIMEOUT_MS,
        )
    }

    private fun finishWrite(
        retry: Boolean = false,
        expectedGeneration: Long? = null,
    ) {
        var shouldFail = false
        synchronized(writeQueue) {
            if (!writeInFlight) return
            if (expectedGeneration != null && expectedGeneration != writeGeneration) return
            val frame = inFlightFrame
            if (retry && frame != null && inFlightAttempts < MAX_WRITE_ATTEMPTS) {
                writeQueue.addFirst(frame)
            } else if (retry && frame != null) {
                shouldFail = true
            }
            if (!retry) inFlightAttempts = 0
            writeInFlight = false
            inFlightFrame = null
            writeGeneration++
        }
        if (shouldFail) {
            fail("凯越蓝牙写入无响应")
            return
        }
        main.postDelayed({ pumpWrite() }, 60L)
    }

    @SuppressLint("MissingPermission")
    private fun startDiscoveryOnce(active: BluetoothGatt) {
        if (closed.get() || !discoveryStarted.compareAndSet(false, true)) return
        val started = runCatching { active.discoverServices() }
            .getOrElse {
                discoveryStarted.set(false)
                log("[EC-BTP] 服务发现启动失败：${it.message}")
                false
            }
        if (!started) {
            discoveryStarted.set(false)
            main.postDelayed({ startDiscoveryOnce(active) }, DESCRIPTOR_RETRY_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun dashMatches(result: ScanResult): Boolean {
        val name = result.scanRecord?.deviceName
            ?: runCatching { result.device.name }.getOrNull()
            ?: ""
        val suffix = expectedDashMac?.filter { it.isLetterOrDigit() }?.takeLast(6)
        return suffix == null ||
            result.device.address.filter { it.isLetterOrDigit() }.endsWith(suffix, true) ||
            name.startsWith("KY", true) ||
            name.startsWith("EC", true) ||
            name.startsWith("CQKY_", true)
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String =
        runCatching { device.name }.getOrNull()?.ifBlank { null } ?: "凯越仪表"

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanActive.compareAndSet(true, false)) return
        val cb = scanCallback ?: return
        scanCallback = null
        runCatching { bluetooth?.bluetoothLeScanner?.stopScan(cb) }
    }

    private fun complete(result: Result<Provisioned>) {
        if (completed || closed.get()) return
        completed = true
        stopScan()
        main.removeCallbacksAndMessages(null)
        sweepExecutor?.shutdownNow()
        sweepExecutor = null
        val cb = callback
        callback = null
        if (result.isFailure) {
            hotspot.close()
            gatt?.let {
                runCatching { it.disconnect() }
                runCatching { it.close() }
            }
            gatt = null
            HostedNetworkRoute.clear(this)
        }
        cb?.invoke(result)
    }

    private fun fail(message: String) {
        if (completed || closed.get()) return
        log("[EC-BTP] $message")
        MiniState.setWifi(message, Stage.ERROR)
        complete(Result.failure(IllegalStateException(message)))
    }

    private fun parseIpv4(value: String): Inet4Address? =
        runCatching { InetAddress.getByName(value) as? Inet4Address }.getOrNull()

    private fun hasPermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    private companion object {
        val ADVERTISED_UUIDS = listOf(
            UUID.fromString("00006967-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000b360-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc"),
        )
        val SERVICE_UUIDS = listOf(
            UUID.fromString("0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc"),
            UUID.fromString("0000b363-d6d8-c7ec-bdf0-eab1bfc6bcbc"),
        )
        val UNSUPPORTED_SERVICE_UUIDS = listOf(
            UUID.fromString("0000b364-d6d8-c7ec-bdf0-eab1bfc6bcbc"),
        )
        val CCC_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val PREFERRED_MTU = 185
        const val MTU_TIMEOUT_MS = 2_000L
        const val DESCRIPTOR_TIMEOUT_MS = 2_000L
        const val DESCRIPTOR_RETRY_MS = 250L
        const val WRITE_NO_RESPONSE_SETTLE_MS = 120L
        const val WRITE_CALLBACK_TIMEOUT_MS = 2_500L
        const val MAX_WRITE_ATTEMPTS = 3
        const val ADDRESS_REPORT_GRACE_MS = 12_000L
        const val SWEEP_THREADS = 24
        const val SWEEP_CONNECT_TIMEOUT_MS = 350
        const val SWEEP_TIMEOUT_MS = 8_000L
    }
}

internal object HostedSubnet {
    fun sharesSubnet(
        address: Inet4Address,
        localAddress: Inet4Address,
        prefixLength: Int,
    ): Boolean {
        val prefix = prefixForScan(prefixLength)
        val mask = -1 shl (32 - prefix)
        return (toInt(address.address) and mask) == (toInt(localAddress.address) and mask)
    }

    fun candidateHosts(
        localAddress: Inet4Address,
        prefixLength: Int,
    ): List<Inet4Address> {
        val prefix = prefixForScan(prefixLength)
        val mask = -1 shl (32 - prefix)
        val local = toInt(localAddress.address)
        val network = local and mask
        val broadcast = network or mask.inv()
        val hosts = ArrayList<Inet4Address>(minOf(254, (broadcast - network - 1).coerceAtLeast(0)))
        for (candidate in (network + 1) until broadcast) {
            if (candidate == local) continue
            val bytes = byteArrayOf(
                (candidate ushr 24).toByte(),
                (candidate ushr 16).toByte(),
                (candidate ushr 8).toByte(),
                candidate.toByte(),
            )
            hosts += InetAddress.getByAddress(bytes) as Inet4Address
            if (hosts.size >= MAX_SWEEP_HOSTS) break
        }
        return hosts
    }

    private fun prefixForScan(prefixLength: Int): Int =
        prefixLength.takeIf { it in 24..30 } ?: 24

    private fun toInt(octets: ByteArray): Int =
        ((octets[0].toInt() and 0xFF) shl 24) or
            ((octets[1].toInt() and 0xFF) shl 16) or
            ((octets[2].toInt() and 0xFF) shl 8) or
            (octets[3].toInt() and 0xFF)

    private const val MAX_SWEEP_HOSTS = 512
}

internal object HostedNetworkRoute {
    @Volatile private var route: MotoP2p.Route? = null
    @Volatile private var owner: EcBtpProvisioner? = null

    fun current(): MotoP2p.Route? = route

    fun set(owner: EcBtpProvisioner, route: MotoP2p.Route) {
        this.owner = owner
        this.route = route
    }

    fun clear(owner: EcBtpProvisioner) {
        if (this.owner === owner) {
            this.owner = null
            route = null
        }
    }
}
