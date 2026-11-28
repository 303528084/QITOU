package app.qitou.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleWifiPolicyTest {
    @Test
    fun rejectsAnUnrelatedWifiInsteadOfRelabellingItAsTheSavedVehicle() {
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "Home-WiFi"))
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "DIRECT-another-car"))
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "direct-9c4hOMHT"))
    }

    @Test
    fun unavailableSsidDoesNotProveAConnection() {
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", null))
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "<unknown ssid>"))
        assertFalse(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "\"\""))
    }

    @Test
    fun acceptsTheActualVehicleSsidWithAndroidQuotes() {
        assertTrue(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "\"DIRECT-9c4hOMHT\""))
        assertTrue(VehicleWifiPolicy.matchesSsid("DIRECT-9c4hOMHT", "DIRECT-9c4hOMHT"))
    }
}
