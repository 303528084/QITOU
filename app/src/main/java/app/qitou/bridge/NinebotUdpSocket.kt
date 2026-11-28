package app.qitou.bridge

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel

/** Bounded UDP I/O: a full send queue must not stop heartbeats and connection checks. */
internal class NinebotUdpSocket private constructor(
    private val channel: DatagramChannel,
) : Closeable {
    fun send(packet: DatagramPacket) {
        val written = channel.write(ByteBuffer.wrap(packet.data, packet.offset, packet.length))
        if (written != packet.length) throw SocketTimeoutException("UDP send queue full")
    }

    fun receive(packet: DatagramPacket) {
        val buffer = ByteBuffer.wrap(packet.data, packet.offset, packet.length)
        val start = buffer.position()
        if (channel.receive(buffer) == null) throw SocketTimeoutException("No UDP packet available")
        packet.length = buffer.position() - start
    }

    override fun close() = channel.close()

    companion object {
        fun open(
            local: InetSocketAddress,
            remote: InetSocketAddress,
            bindNetwork: (DatagramSocket) -> Unit = {},
        ): NinebotUdpSocket {
            val channel = DatagramChannel.open()
            try {
                val socket = channel.socket()
                bindNetwork(socket)
                socket.sendBufferSize = 256 * 1024
                socket.bind(local)
                channel.connect(remote)
                channel.configureBlocking(false)
                return NinebotUdpSocket(channel)
            } catch (error: Exception) {
                channel.close()
                throw error
            }
        }
    }
}
