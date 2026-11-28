package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PxcPortDiagnosticsTest {
    @Test
    fun parsesIpv4ListeningSocketForRequestedPort() {
        val rows = PxcPortDiagnostics.parse(
            sequenceOf(
                "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when " +
                    "retrnsmt   uid  timeout inode",
                "   0: 3200A8C0:2AA8 00000000:0000 0A 00000000:00000000 " +
                    "00:00000000 00000000 10123 0 424242 1 0000000000000000 100 0 0 10 0",
                "   1: 3200A8C0:2AAA 0100007F:1234 01 00000000:00000000 " +
                    "00:00000000 00000000 10123 0 424243 1 0000000000000000 20 4 30 10 -1",
            ),
            table = "tcp",
            targetPort = 10920,
        )

        assertEquals(1, rows.size)
        assertEquals("192.168.0.50", rows.single().localAddress)
        assertEquals(10920, rows.single().localPort)
        assertEquals("0.0.0.0", rows.single().remoteAddress)
        assertEquals("LISTEN", rows.single().state)
        assertEquals(10123, rows.single().uid)
        assertEquals(424242L, rows.single().inode)
    }

    @Test
    fun reportsTimeWaitRowsSeparately() {
        val rows = PxcPortDiagnostics.parse(
            sequenceOf(
                "   0: 3200A8C0:2AA9 0100007F:D431 06 00000000:00000000 " +
                    "03:00000000 00000000 10123 0 424244 1 0000000000000000 100 0 0 10 0",
            ),
            table = "tcp",
            targetPort = 10921,
        )

        assertEquals(1, rows.size)
        assertEquals("TIME_WAIT", rows.single().state)
        assertEquals("127.0.0.1", rows.single().remoteAddress)
    }

    @Test
    fun ignoresMalformedAndUnrelatedRows() {
        val rows = PxcPortDiagnostics.parse(
            sequenceOf(
                "garbage",
                "   0: 3200A8C0:2AA8 00000000:0000 0A",
                "   1: 3200A8C0:2AAB 00000000:0000 0A 0:0 0:0 0 0 0 0",
            ),
            table = "tcp",
            targetPort = 10920,
        )

        assertTrue(rows.isEmpty())
    }
}
