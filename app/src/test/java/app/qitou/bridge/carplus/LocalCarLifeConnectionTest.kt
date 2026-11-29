package app.qitou.bridge.carplus

import java.io.IOException
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCarLifeConnectionTest {
    @Test
    fun candidatesStayOnLocalWifiAddressesAndCapProbeCount() {
        val candidates = LocalCarLifeAddresses.candidates(
            wifiAddresses = listOf("192.168.31.24", "192.168.31.24", "10.42.0.1", "0.0.0.0"),
            interfaceAddresses = listOf("172.16.0.2", "169.254.4.5", "127.0.0.1"),
        )

        assertEquals(
            listOf("127.0.0.1", "192.168.31.24", "10.42.0.1", "172.16.0.2"),
            candidates,
        )
        assertEquals(LocalCarLifeAddresses.MAX_ADDRESSES, candidates.size)
    }

    @Test
    fun candidatesRejectInvalidAndPublicAddresses() {
        val candidates = LocalCarLifeAddresses.candidates(
            wifiAddresses = listOf("8.8.8.8", "not-an-ip", "192.168.1.256"),
            interfaceAddresses = listOf("10.0.0.2"),
        )

        assertEquals(listOf("127.0.0.1", "10.0.0.2"), candidates)
    }

    @Test
    fun onlyWifiAndP2pInterfaceNamesAreEnumerated() {
        assertTrue(LocalCarLifeAddresses.isWifiInterface("wlan0"))
        assertTrue(LocalCarLifeAddresses.isWifiInterface("p2p-wlan0-0"))
        assertTrue(LocalCarLifeAddresses.isWifiInterface("swlan1"))
        assertTrue(LocalCarLifeAddresses.isWifiInterface("ap0"))
        assertFalse(LocalCarLifeAddresses.isWifiInterface("rmnet_data0"))
        assertFalse(LocalCarLifeAddresses.isWifiInterface("tun0"))
    }

    @Test
    fun probeBudgetShrinksTimeoutAndExpiresAtDeadline() {
        var now = 1_000L
        val budget = CarLifeProbeBudget(10_000L) { now }

        assertEquals(600, budget.timeoutMs(600))
        now += 9_800L
        assertEquals(200, budget.timeoutMs(600))
        now += 200L
        assertEquals(0L, budget.remainingMs())
        assertThrows(SocketTimeoutException::class.java) { budget.timeoutMs(600) }
    }

    @Test
    fun failedConnectClosesTheSocket() {
        val socket = TrackingSocket()

        assertThrows(IOException::class.java) {
            connectLocalCarLifeSocket(
                address = "127.0.0.1",
                port = 7240,
                timeoutMs = 50,
                prepare = {},
                socketFactory = { socket },
            )
        }
        assertTrue(socket.closed)
    }

    private class TrackingSocket : Socket() {
        var closed = false

        override fun setTcpNoDelay(on: Boolean) = Unit

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            throw IOException("expected test failure")
        }

        override fun close() {
            closed = true
        }
    }
}
