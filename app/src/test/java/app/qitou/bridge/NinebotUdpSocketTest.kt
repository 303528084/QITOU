package app.qitou.bridge

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class NinebotUdpSocketTest {
    @Test(timeout = 3_000)
    fun nonblockingIoPreservesHeartbeatAndCompleteJpegDatagrams() {
        val loopback = InetAddress.getByName("127.0.0.1")
        DatagramSocket(InetSocketAddress(loopback, 0)).use { instrument ->
            instrument.soTimeout = 1_000
            NinebotUdpSocket.open(
                InetSocketAddress(loopback, 0),
                InetSocketAddress(loopback, instrument.localPort),
            ).use { sender ->
                try {
                    sender.receive(DatagramPacket(ByteArray(2048), 2048))
                    fail("No-data receive must return without waiting for the peer")
                } catch (_: SocketTimeoutException) {
                    // Expected: the streaming loop can continue checking the route and heartbeat.
                }
                val heartbeat = NinebotJpegPacketizer.heartbeat(0)
                sender.send(DatagramPacket(heartbeat, heartbeat.size))
                val request = DatagramPacket(ByteArray(2048), 2048)
                instrument.receive(request)
                assertArrayEquals(heartbeat, request.data.copyOf(request.length))
                instrument.send(DatagramPacket(heartbeat, heartbeat.size, request.socketAddress))
                val deadline = System.nanoTime() + 1_000_000_000L
                var received = false
                while (!received && System.nanoTime() < deadline) {
                    try {
                        val reply = DatagramPacket(ByteArray(2048), 2048)
                        sender.receive(reply)
                        assertArrayEquals(heartbeat, reply.data.copyOf(reply.length))
                        received = true
                    } catch (_: SocketTimeoutException) {
                        Thread.sleep(1)
                    }
                }
                assertEquals(true, received)

                val jpeg = ByteArray(3_101) { (it % 251).toByte() }.apply {
                    this[0] = 0xff.toByte(); this[1] = 0xd8.toByte()
                    this[lastIndex - 1] = 0xff.toByte(); this[lastIndex] = 0xd9.toByte()
                }
                val packetizer = NinebotJpegPacketizer(0x12345678)
                assertEquals(3, packetizer.writeFrame(jpeg, 1234) {
                    sender.send(DatagramPacket(it, it.size))
                })
                val reconstructed = java.io.ByteArrayOutputStream()
                repeat(3) { index ->
                    val fragment = DatagramPacket(ByteArray(2048), 2048)
                    instrument.receive(fragment)
                    assertEquals(if (index == 2) 0xa0 else 0x20, fragment.data[1].toInt() and 0xff)
                    reconstructed.write(fragment.data, 20, fragment.length - 20)
                }
                assertArrayEquals(jpeg, reconstructed.toByteArray())
            }
        }
    }
}
