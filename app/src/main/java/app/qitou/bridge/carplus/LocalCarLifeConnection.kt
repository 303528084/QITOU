package app.qitou.bridge.carplus

import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Probe only addresses owned by the phone; never scan peers or resolve hostnames. */
internal object LocalCarLifeAddresses {
    const val MAX_ADDRESSES = 4

    fun candidates(wifiAddresses: List<String>, interfaceAddresses: List<String>): List<String> =
        (listOf("127.0.0.1") + wifiAddresses + interfaceAddresses)
            .filter(::usableIpv4).distinct().take(MAX_ADDRESSES)

    fun isWifiInterface(name: String): Boolean =
        name.lowercase().let { it.startsWith("wlan") || it.startsWith("p2p") ||
            it.startsWith("swlan") || it.matches(Regex("ap\\d+")) || it.startsWith("wifi") }

    private fun usableIpv4(address: String): Boolean {
        if (address == "127.0.0.1") return true
        val parts = address.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return false
        val numbers = parts.map { it.toIntOrNull() ?: return false }
        if (!numbers.all { it in 0..255 }) return false
        return when {
            numbers[0] == 10 -> true
            numbers[0] == 172 && numbers[1] in 16..31 -> true
            numbers[0] == 192 && numbers[1] == 168 -> true
            numbers[0] == 169 && numbers[1] == 254 -> true
            numbers[0] == 100 && numbers[1] in 64..127 -> true
            else -> false
        }
    }
}

internal class CarLifeProbeBudget(
    durationMs: Long,
    private val now: () -> Long,
) {
    private val deadline = now() + durationMs
    fun remainingMs(): Long = (deadline - now()).coerceAtLeast(0)
    fun timeoutMs(maxMs: Int): Int {
        if (remainingMs() == 0L) throw SocketTimeoutException("CarLife discovery deadline reached")
        return remainingMs().coerceAtMost(maxMs.toLong()).coerceAtLeast(1).toInt()
    }
}

/** Close on both bind and connect failure, including sockets not yet owned by a session. */
internal fun connectLocalCarLifeSocket(
    address: String,
    port: Int,
    timeoutMs: Int,
    prepare: (Socket) -> Unit,
    socketFactory: () -> Socket = { Socket() },
): Socket {
    val socket = socketFactory()
    try {
        socket.tcpNoDelay = true
        prepare(socket)
        socket.connect(InetSocketAddress(address, port), timeoutMs)
        return socket
    } catch (error: Exception) {
        runCatching { socket.close() }
        throw error
    }
}
