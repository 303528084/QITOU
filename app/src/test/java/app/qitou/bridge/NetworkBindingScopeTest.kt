package app.qitou.bridge

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NetworkBindingScopeTest {
    @Test
    fun temporaryUnbindExposesNoBindingAndRestoresPreviousNetwork() {
        var bound: String? = "vehicle-p2p"
        var observed: String? = null
        val scope = NetworkBindingScope(
            read = { bound },
            write = { bound = it; true },
        )

        val result = scope.withoutBinding {
            observed = bound
            "connected"
        }

        assertEquals("connected", result)
        assertNull(observed)
        assertEquals("vehicle-p2p", bound)
    }

    @Test
    fun temporaryUnbindRestoresNetworkAfterFailure() {
        var bound: String? = "vehicle-p2p"
        val scope = NetworkBindingScope(
            read = { bound },
            write = { bound = it; true },
        )

        assertThrows(IOException::class.java) {
            scope.withoutBinding {
                assertEquals(null, bound)
                throw IOException("probe failed")
            }
        }
        assertEquals("vehicle-p2p", bound)
    }

    @Test
    fun restoreFailureDoesNotHideTheOriginalProbeFailure() {
        var bound: String? = "vehicle-p2p"
        val scope = NetworkBindingScope(
            read = { bound },
            write = {
                when (it) {
                    null -> {
                        bound = null
                        true
                    }
                    "vehicle-p2p" -> false
                    else -> {
                        bound = it
                        true
                    }
                }
            },
        )

        val error = assertThrows(IOException::class.java) {
            scope.withoutBinding { throw IOException("probe failed") }
        }

        assertEquals("probe failed", error.message)
        assertEquals(1, error.suppressed.size)
        assertNull(bound)
    }

    @Test
    fun nullBindingNeedsNoRestore() {
        var writes = 0
        val scope = NetworkBindingScope(
            read = { null },
            write = { writes++; true },
        )

        val result = scope.withoutBinding { 42 }

        assertEquals(42, result)
        assertEquals(0, writes)
    }
}
