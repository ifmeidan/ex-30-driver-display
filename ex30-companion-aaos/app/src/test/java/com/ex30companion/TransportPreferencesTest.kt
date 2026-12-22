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
        for (prefs in listOf(3, 0)) {
            pending.enqueueState(queue, prefs)
            val state = JSONObject(queue.tryReceive().getOrThrow())
            assertEquals("state", state.getString("type"))
            assertEquals(0, state.getJSONObject("fields").length())
            assertEquals(prefs, state.getInt("display_prefs"))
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
            val encodings = listOf("aaos" to "aaos", "bms" to "aaos", "aaos" to "bms", "bms" to "bms")
            encodings.forEachIndexed { index, (soc, consumption) ->
                val mask = displayPreferenceBits(soc, consumption)
                assertEquals(index, mask)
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
