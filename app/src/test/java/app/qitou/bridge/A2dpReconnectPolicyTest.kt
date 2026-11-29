package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A2dpReconnectPolicyTest {
    @Test
    fun mapsEveryAndroidA2dpStateAndUnknownValues() {
        assertEquals(A2dpLinkState.DISCONNECTED, A2dpReconnectPolicy.mapState(0))
        assertEquals(A2dpLinkState.CONNECTING, A2dpReconnectPolicy.mapState(1))
        assertEquals(A2dpLinkState.CONNECTED, A2dpReconnectPolicy.mapState(2))
        assertEquals(A2dpLinkState.DISCONNECTING, A2dpReconnectPolicy.mapState(3))
        assertEquals(A2dpLinkState.UNKNOWN, A2dpReconnectPolicy.mapState(null))
        assertEquals(A2dpLinkState.UNKNOWN, A2dpReconnectPolicy.mapState(99))
    }

    @Test
    fun onlyClearlyDisconnectedLinksAreRequested() {
        assertTrue(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.DISCONNECTED, 0, 100, 100))
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.CONNECTED, 0, 100, 0))
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.CONNECTING, 0, 100, 0))
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.DISCONNECTING, 0, 100, 0))
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.UNKNOWN, 0, 100, 0))
    }

    @Test
    fun requestIsThrottledAndStopsAfterThreeAttempts() {
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.DISCONNECTED, 1, 99_999, 100_000))
        assertTrue(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.DISCONNECTED, 1, 100_000, 100_000))
        assertFalse(A2dpReconnectPolicy.shouldRequest(A2dpLinkState.DISCONNECTED, 3, Long.MAX_VALUE, 0))
    }

    @Test
    fun retryDelayBacksOffAndThenStops() {
        assertEquals(15_000L, A2dpReconnectPolicy.delayAfterAttempt(1))
        assertEquals(60_000L, A2dpReconnectPolicy.delayAfterAttempt(2))
        assertEquals(Long.MAX_VALUE, A2dpReconnectPolicy.delayAfterAttempt(3))
    }
}
