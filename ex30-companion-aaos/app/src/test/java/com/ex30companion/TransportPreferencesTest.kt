package com.ex30companion

import android.car.VehiclePropertyIds
import android.content.Intent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TransportPreferencesTest {
    @Test fun oldSettingsWorkAndKeepingAPairedKeyDoesNotTurnBleBackOn() {
        assertEquals(NetworkMode.WIFI, NetworkMode.saved(null, hasKey = false, legacyOnly = false))
        assertEquals(NetworkMode.BLE, NetworkMode.saved(null, hasKey = true, legacyOnly = true))
        assertEquals(NetworkMode.BOTH, NetworkMode.saved(null, hasKey = true, legacyOnly = false))
        for (mode in NetworkMode.entries) {
            assertEquals(mode, NetworkMode.saved(mode.wireName, hasKey = true, legacyOnly = true))
        }
    }

    @Test fun navPermissionDoesNotMakeBleModeSendAnythingElseOnWifi() {
        for (mode in NetworkMode.entries) {
            assertEquals(mode != NetworkMode.WIFI, mode.usesBle)
            assertEquals(mode != NetworkMode.BLE, mode.wifiTelemetry)
            assertEquals(mode.wifiTelemetry, mode.needsWifi(navigationEnabled = false))
            assertTrue(mode.needsWifi(navigationEnabled = true))
        }
        val field = VehiclePropertyIds.CURRENT_GEAR
        try {
            VehicleStateRepository.updateFromVehicle(field, 4)
            val navOnly = JSONObject(bridgeHello("1.0.15", wifiTelemetry = false, displayPrefs = 3))
            assertTrue(navOnly.getBoolean("nav_only"))
            assertFalse(navOnly.has("battery_return"))
            assertFalse(navOnly.has("display_prefs"))
            assertEquals(0, navOnly.getJSONArray("fields_subscribed").length())
            val normal = JSONObject(bridgeHello("1.0.15", wifiTelemetry = true, displayPrefs = 2))
            assertFalse(normal.has("nav_only"))
            assertEquals(1, normal.getInt("battery_return"))
            assertEquals(2, normal.getInt("display_prefs"))
            assertTrue(normal.getJSONArray("fields_subscribed").toString().contains("gear"))
        } finally {
            VehicleStateRepository.updateFromVehicle(field, null)
        }
    }

    @Test fun parkedDisplayChangesReachPiEvenWithoutNewSamples() = runBlocking {
        val queue = Channel<String>(2)
        val pending = PendingVehicleFields()
        pending.enqueueState(queue, null)
        assertTrue(queue.tryReceive().isFailure)
        for (prefs in listOf(displayPreferenceBits("bms"), displayPreferenceBits("aaos"))) {
            pending.enqueueState(queue, prefs)
            val state = JSONObject(queue.tryReceive().getOrThrow())
            assertEquals("state", state.getString("type"))
            assertEquals(0, state.getJSONObject("fields").length())
            assertEquals(prefs, state.getInt("display_prefs"))
        }
    }

    @Test fun chargeGaugeUsesAaosOnBothLinksIncludingTheFirstHello() {
        for ((consumption, expected) in listOf("bms" to 2, "aaos" to 0, "unknown" to 0)) {
            val prefs = displayPreferenceBits(consumption)
            val hello = JSONObject(bridgeHello(BuildConfig.VERSION_NAME, wifiTelemetry = true, displayPrefs = prefs))
            assertEquals(expected, hello.getInt("display_prefs"))
            val ble = JSONArray(String(BleProtocol.payload(prefs, tripSupported = true, precise = true)))
            assertEquals(expected, ble.getInt(17))
            assertEquals(1, ble.getJSONArray(18).getInt(0))
        }
    }

    @Test fun fieldDiagnosticsStayOutOfReleaseWithoutDisablingAutoJoin() {
        assertEquals(BuildConfig.DEBUG, BuildConfig.WIFI_SCAN_DIAGNOSTICS)
        assertTrue(BuildConfig.WIFI_TARGETED_RECONNECT)
    }

    @Test fun originalBlePiKeepsReceiving17SlotsEvenWithBmsAndPreciseSelected() {
        val peer = BlePeer()
        for (response in listOf("{}", """{"aux_v":14.2}""", """{"4801":"A2D2","bms_soc":83.364}""",
                """{"4803":"ABE4","bms_soc":83.364}""", """{"4801":123,"bms_soc":83.364}""",
                """{"bms_soc":-1}""", """{"bms_soc":"83.364"}""")) {
            peer.observe(JSONObject(response))
            assertEquals(17, JSONArray(String(peer.payload(2, true))).length())
        }
    }

    @Test fun bleExtensionsAreLearnedPerConnectionAndSurviveMissingSamples() {
        val older = BlePeer()
        assertEquals(17, JSONArray(String(older.payload(2, true))).length())
        older.observe(JSONObject("""{"bms_soc":83.364}"""))
        older.observe(JSONObject())
        val maskOnly = JSONArray(String(older.payload(2, true)))
        assertEquals(18, maskOnly.length())
        assertEquals(2, maskOnly.getInt(17))
        assertEquals(17, JSONArray(String(older.payload(0, true))).length())

        val current = BlePeer()
        assertEquals(17, JSONArray(String(current.payload(2, true))).length())
        current.observe(JSONObject("""{"_trip":1}"""))
        current.observe(JSONObject())
        for (mask in listOf(0, 2)) {
            val extended = JSONArray(String(current.payload(mask, true)))
            assertEquals(19, extended.length())
            assertEquals(mask, extended.getInt(17))
            assertEquals(1, extended.getJSONArray(18).getInt(0))
        }
    }

    @Test fun blePreferencesKeepTheLegacyLayoutAndFitTheMinimumMtu() {
        val samples = mapOf(
            VehiclePropertyIds.PERF_VEHICLE_SPEED to 29.312345f,
            VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY to 31.23456f,
            VehiclePropertyIds.EV_BATTERY_LEVEL to 24555.432f,
            VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE to 200123456f,
            VehiclePropertyIds.RANGE_REMAINING to 123456.789f,
            VehiclePropertyIds.CURRENT_GEAR to -1,
            VehiclePropertyIds.GEAR_SELECTION to -1,
            VehiclePropertyIds.PARKING_BRAKE_ON to false,
            VehiclePropertyIds.IGNITION_STATE to -1,
            VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED to true,
            VehiclePropertyIds.ENV_OUTSIDE_TEMPERATURE to -20.71873f,
            VehiclePropertyIds.NIGHT_MODE to false,
            VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY to 66000.5f,
            PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY to 65432.125f,
            PropertyCatalog.EV_CHARGE_TIME_REMAINING to Int.MAX_VALUE,
            PropertyCatalog.EV_CHARGE_PERCENT_LIMIT to 99.98123f,
            PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT to 123.74565f,
        )
        try {
            samples.forEach { (id, value) -> VehicleStateRepository.updateFromVehicle(id, value) }
            val original = JSONArray(String(BleProtocol.payload()))
            assertEquals(17, original.length())
            for ((consumption, expected) in listOf("aaos" to 0, "bms" to 2)) {
                val mask = displayPreferenceBits(consumption)
                assertEquals(expected, mask)
                val payload = BleProtocol.payload(mask)
                assertTrue(payload.size + 28 + 3 <= 247)
                val frame = JSONArray(String(payload))
                for (i in 0..16) assertEquals(original.get(i), frame.get(i))
                assertEquals(if (mask == 0) 17 else 18, frame.length())
                if (mask != 0) assertEquals(mask, frame.getInt(17))
            }
            assertThrows(IllegalArgumentException::class.java) { BleProtocol.payload(4) }
        } finally {
            samples.keys.forEach { VehicleStateRepository.updateFromVehicle(it, null) }
        }
    }

    @Test fun credentialProtectedPreferencesAreOnlyReadAfterUnlock() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED)) {
            assertFalse(shouldStartBridgeAtBoot(action, unlocked = false))
            assertTrue(shouldStartBridgeAtBoot(action, unlocked = true))
        }
        assertFalse(shouldStartBridgeAtBoot(null, unlocked = true))
        assertFalse(shouldStartBridgeAtBoot(Intent.ACTION_SCREEN_ON, unlocked = true))
    }

    @Test fun radioColdStartDoesNotConsumeScanRetries() {
        assertEquals(listOf(1000L, 2000L, 5000L, 10000L, 10000L), (1..5).map(::bleRadioDelayMs))
        assertEquals(listOf(1000L, 2000L, 3000L, 5000L, 5000L), (1..5).map(::bleRetryDelayMs))
    }
}
