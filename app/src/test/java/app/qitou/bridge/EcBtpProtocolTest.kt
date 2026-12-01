package app.qitou.bridge

import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EcBtpProtocolTest {
    @Test
    fun roundTripsFramingAndChecksum() {
        val frame = EcBtpProtocol.build(0x30, "hello".toByteArray(StandardCharsets.UTF_8))
        val parsed = EcBtpProtocol.parse(frame)

        assertEquals(0x30, parsed?.command?.toInt())
        assertArrayEquals("hello".toByteArray(StandardCharsets.UTF_8), parsed?.payload)
        val damaged = frame.copyOf()
        damaged[4] = (damaged[4].toInt() xor 0x01).toByte()
        assertNull(EcBtpProtocol.parse(damaged))
    }

    @Test
    fun reassemblesSplitFrames() {
        val first = EcBtpProtocol.build(0x30, "abc".toByteArray())
        val second = EcBtpProtocol.build(0x58, "{\"supportFunction\":2}".toByteArray())
        val combined = first + second
        val assembler = EcBtpNetProtocol.FrameAssembler()

        assertEquals(0, assembler.accept(combined.copyOfRange(0, 3)).size)
        val parsed = assembler.accept(combined.copyOfRange(3, combined.size))
        assertEquals(2, parsed.size)
        assertEquals(0x30, parsed[0].command.toInt())
        assertEquals(0x58, parsed[1].command.toInt())
    }

    @Test
    fun acceptsOnlySuccessfulProbeAcks() {
        val success = PxcFrame(
            PxcFrame.CMD_MDNS_RESPOND_ACK,
            """{"status":true}""".toByteArray(),
        )
        val rejected = PxcFrame(
            PxcFrame.CMD_MDNS_RESPOND_ACK,
            """{"status":false}""".toByteArray(),
        )
        val legacyEmpty = PxcFrame(PxcFrame.CMD_MDNS_RESPOND_ACK, ByteArray(0))

        assertTrue(isPxcProbeAccepted(success))
        assertFalse(isPxcProbeAccepted(rejected))
        assertTrue(isPxcProbeAccepted(legacyEmpty))
    }

    @Test
    fun validatesAndEnumeratesHostedSubnet() {
        val local = InetAddress.getByName("192.168.43.1") as Inet4Address
        val dashboard = InetAddress.getByName("192.168.43.42") as Inet4Address
        val outside = InetAddress.getByName("192.168.44.42") as Inet4Address
        val hosts = HostedSubnet.candidateHosts(local, 24)

        assertTrue(HostedSubnet.sharesSubnet(dashboard, local, 24))
        assertFalse(HostedSubnet.sharesSubnet(outside, local, 24))
        assertTrue(hosts.any { it.hostAddress == dashboard.hostAddress })
        assertFalse(hosts.any { it.hostAddress == local.hostAddress })
    }
}
