package com.ex30companion

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeLinksTest {
    private val tcp = BridgeWifi.Status.RECEIVER_CONNECTED

    @Test fun indicatorsRequireTwoWayBleAndAConnectedPiReceiver() {
        for (wifi in BridgeWifi.Status.entries) {
            for (ble in listOf(R.string.ble_idle, R.string.ble_search, R.string.ble_handshake,
                R.string.ble_retry, R.string.ble_auth, R.string.ble_ok)) {
                val actual = HomeLinks.from(NetworkMode.BOTH, false, ble, wifi)
                assertEquals(HomeLinks(ble == R.string.ble_ok, wifi == tcp), actual)
            }
        }
    }

    @Test fun disabledLinksCannotKeepAnOldConnectedIndicator() {
        assertEquals(HomeLinks(false, true), HomeLinks.from(NetworkMode.WIFI, false, R.string.ble_ok, tcp))
        assertEquals(HomeLinks(true, false), HomeLinks.from(NetworkMode.BLE, false, R.string.ble_ok, tcp))
        assertEquals(HomeLinks(false, false), HomeLinks.from(NetworkMode.BOTH, true, null, null))
        assertEquals(HomeLinks(true, false), HomeLinks.from(NetworkMode.BOTH, true, R.string.ble_ok, null))
        assertEquals(HomeLinks(false, true), HomeLinks.from(NetworkMode.BOTH, true, null, tcp))
    }

    @Test fun navigationCanUseWifiEvenWhenTelemetryIsBleOnly() {
        assertEquals(HomeLinks(true, true), HomeLinks.from(NetworkMode.BLE, true, R.string.ble_ok, tcp))
        assertEquals(HomeLinks(false, true), HomeLinks.from(NetworkMode.BLE, true, R.string.ble_search, tcp))
        assertEquals(HomeLinks(true, false), HomeLinks.from(NetworkMode.BLE, true, R.string.ble_ok, BridgeWifi.Status.AVAILABLE))
    }
}
