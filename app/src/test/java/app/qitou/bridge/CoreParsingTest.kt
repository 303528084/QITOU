package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreParsingTest {
    @Test
    fun parsesClassicCarLinkQr() {
        val vehicle = MotoVehicle.parse(
            "http://www.carbit.com.cn/?modelid=450mt&action=9&" +
                "ssid=CFMOTO-4e5bc0&pwd=secret&auth=wpa2-psk&name=CarLink",
        )

        assertNotNull(vehicle)
        assertEquals("CFMOTO-4e5bc0", vehicle!!.ssid)
        assertEquals("secret", vehicle.password)
        assertEquals("450mt", vehicle.modelId)
        assertEquals(9, vehicle.action)
    }

    @Test
    fun parsesMotoMoriniHashSeparatedQr() {
        val vehicle = MotoVehicle.parse(
            "http://admin.motomorini.com/app.html?Wifi=ML174167#12345678#dc0d30da1b6c" +
                "&MachineID=dc0d30da1b6c&ProductID=00297",
        )

        assertNotNull(vehicle)
        assertEquals("ML174167", vehicle!!.ssid)
        assertEquals("12345678", vehicle.password)
        assertEquals("00297", vehicle.modelId)
        assertEquals("dc:0d:30:da:1b:6c", vehicle.mac)
    }

    @Test
    fun treatsExplicitEmptyPasswordAsOpenNetwork() {
        val vehicle = MotoVehicle.parse(
            "https://pair.local/?ssid=OpenDash&pwd=",
        )

        assertNotNull(vehicle)
        assertTrue(vehicle!!.isOpenNetwork)
    }

    @Test
    fun parsesCarBitPhoneHostedHotspotQr() {
        val vehicle = MotoVehicle.parse(
            "http://www.carbit.com.cn/down6/642/643/_ylqx" +
                "?modelid=21318&sn=test&action=128&bm=DD%3A0D%3A30%3A24%3A97%3A67",
        )

        assertNotNull(vehicle)
        assertEquals(VehicleConnectionMode.BLE_PROVISIONED, vehicle!!.connectionMode)
        assertEquals("EC30249767", vehicle.ssid)
        assertEquals("dd:0d:30:24:97:67", vehicle.mac)
        assertEquals("21318", vehicle.modelId)
        assertEquals("凯越 450RR（亿联仪表）", vehicle.displayName)
    }

    @Test
    fun recognizesGenericDashboardBluetoothNames() {
        assertTrue(DashboardBluetoothMatcher.score("KOVE 450RR") > 0)
        assertTrue(DashboardBluetoothMatcher.score("EC30249767") > 0)
        assertTrue(DashboardBluetoothMatcher.score("CFMOTO 450MT") > 0)
        assertEquals(0, DashboardBluetoothMatcher.score("WH-1000XM5"))
    }

    @Test
    fun defaultsAudioToPhoneAndPersistsUnknownAsPhone() {
        assertEquals(AudioOutputRoute.PHONE, AudioOutputRoute.fromStorage(null))
        assertEquals(AudioOutputRoute.PHONE, AudioOutputRoute.fromStorage("unknown"))
        assertEquals(AudioOutputRoute.BIKE_BLUETOOTH, AudioOutputRoute.fromStorage("bike"))
        assertFalse(
            AudioVolumeSettings().outputRoute == AudioOutputRoute.BIKE_BLUETOOTH,
        )
    }
}
