package com.ex30companion

import android.car.Car
import android.car.VehiclePropertyIds.EV_BATTERY_LEVEL
import android.car.VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED
import android.car.VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY
import com.ex30companion.PropertyCatalog.EV_CHARGE_PERCENT_LIMIT
import com.ex30companion.PropertyCatalog.EV_CHARGE_TIME_REMAINING
import com.ex30companion.PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OptionalEnergyFieldsTest {
    private val pending = PendingVehicleFields()

    @After fun clearSamples() {
        for (id in PropertyCatalog.optionalEnergyFields.keys + listOf(EV_CHARGE_PORT_CONNECTED, EV_BATTERY_LEVEL, INFO_EV_BATTERY_CAPACITY)) {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }

    private fun update(id: Int, value: Any?) {
        VehicleStateRepository.updateFromVehicle(id, value)
        pending.stageLatest()
    }

    @Test fun probeUsesExistingEnergyPermissionAndRetainsTheLegacyCapacityAndEnergy() {
        assertEquals(4, PropertyCatalog.optionalEnergyFields.size)
        assertTrue(PropertyCatalog.optionalEnergyFields.keys.all { id ->
            PropertyCatalog.entries.single { it.propertyId == id }.permission == Car.PERMISSION_ENERGY
        })
        update(INFO_EV_BATTERY_CAPACITY, 66_000f)
        update(EV_BATTERY_LEVEL, 41_665f)
        pending.stageLatest(resendAll = true)
        val legacy = mapOf("pack_capacity_wh" to 66_000f, "soc_aaos" to 41_665f)
        assertEquals(legacy, pending.drain())
        update(EV_CURRENT_BATTERY_CAPACITY, 64_100f)
        assertEquals(mapOf("current_pack_capacity_wh" to 64_100f), pending.drain())
        update(EV_CURRENT_BATTERY_CAPACITY, 64_080f)
        assertEquals(mapOf("current_pack_capacity_wh" to 64_080f), pending.drain())
        pending.stageLatest(resendAll = true)
        assertEquals(legacy + ("current_pack_capacity_wh" to 64_080f), pending.drain())
    }

    @Test fun nominalCapacityAlwaysComesFromTheVehicleOnBothLinks() {
        update(EV_CURRENT_BATTERY_CAPACITY, 49_900f)
        for (bad in listOf(null, -1f, 0f, Float.NaN, Float.POSITIVE_INFINITY, "51000")) {
            update(INFO_EV_BATTERY_CAPACITY, 51_000f)
            val active = pending.takeState(precise = false, prefsChanged = false)!!
            assertEquals(51_000f, active.fields["pack_capacity_wh"])
            assertEquals(51_000.0, JSONArray(String(BleProtocol.payload())).getDouble(12), 0.0)
            update(INFO_EV_BATTERY_CAPACITY, bad)
            val withdrawn = pending.takeState(precise = false, prefsChanged = false)!!
            assertTrue(withdrawn.full)
            assertFalse(withdrawn.fields.containsKey("pack_capacity_wh"))
            assertEquals(49_900f, withdrawn.fields["current_pack_capacity_wh"])
            assertTrue(JSONArray(String(BleProtocol.payload())).isNull(12))
        }
    }

    @Test fun unusableOptionalReadingsClearOnceAndNeverContaminateReconnectSeeds() {
        for (bad in listOf(null, -1f, 0f, Float.NaN, Float.POSITIVE_INFINITY, "64000")) {
            update(EV_CURRENT_BATTERY_CAPACITY, 64_100f)
            assertEquals(64_100f, pending.drain()["current_pack_capacity_wh"])
            update(EV_CURRENT_BATTERY_CAPACITY, bad)
            update(EV_BATTERY_LEVEL, 41_665f)
            val cleared = pending.drain()
            assertTrue(cleared.containsKey("current_pack_capacity_wh"))
            assertEquals(null, cleared["current_pack_capacity_wh"])
            pending.stageLatest(resendAll = true)
            assertFalse(pending.drain().containsKey("current_pack_capacity_wh"))
        }
    }

    @Test fun estimateCanPrecedePortAndCannotOutliveAnUnplug() {
        update(EV_CHARGE_TIME_REMAINING, 0)
        assertEquals(0, pending.drain()["charge_time_remaining_s"])
        update(EV_CHARGE_TIME_REMAINING, 3600)
        assertFalse(VehicleStateRepository.wireSnapshot().containsKey(EV_CHARGE_TIME_REMAINING))
        update(EV_CHARGE_PORT_CONNECTED, true)
        assertEquals(mapOf("charge_port_connected" to true, "charge_time_remaining_s" to 3600), pending.drain())
        update(EV_CHARGE_TIME_REMAINING, 3600)
        assertTrue(pending.drain().isEmpty())
        pending.stageLatest(resendAll = true)
        assertEquals(3600, pending.drain()["charge_time_remaining_s"])
        update(EV_CHARGE_PORT_CONNECTED, false)
        update(EV_CHARGE_TIME_REMAINING, 3550)
        assertEquals(mapOf("charge_port_connected" to false, "charge_time_remaining_s" to null), pending.drain())
        update(EV_CHARGE_PORT_CONNECTED, true)
        assertEquals(mapOf("charge_port_connected" to true), pending.drain())
        update(EV_CHARGE_TIME_REMAINING, 2800)
        update(EV_CHARGE_TIME_REMAINING, -20)
        assertEquals(mapOf("charge_time_remaining_s" to null), pending.drain())
    }

    @Test fun acCurrentLimitIsASettingAndCanBeWithdrawn() {
        update(PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT, 32f)
        assertEquals(mapOf("charge_current_limit_a" to 32f), pending.drain())
        update(PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT, Float.NaN)
        assertEquals(mapOf("charge_current_limit_a" to null), pending.drain())
    }

    @Test fun chargeTargetIsIndependentOfThePortAndPreservesFractionalAndZeroSettings() {
        update(EV_CHARGE_PORT_CONNECTED, false)
        pending.drain()
        for (valid in listOf(0f, 80.5f, 100f)) {
            update(EV_CHARGE_PERCENT_LIMIT, valid)
            assertEquals(mapOf("charge_percent_limit_pct" to valid), pending.drain())
        }
        update(EV_CHARGE_PERCENT_LIMIT, Float.NaN)
        assertEquals(mapOf("charge_percent_limit_pct" to null), pending.drain())
        for (bad in listOf(Float.NEGATIVE_INFINITY, -1f, 100.1f)) {
            update(EV_CHARGE_PERCENT_LIMIT, bad)
            assertTrue(pending.drain().isEmpty())
        }
        update(EV_CHARGE_PERCENT_LIMIT, 0f)
        pending.stageLatest(resendAll = true)
        assertEquals(0f, pending.drain()["charge_percent_limit_pct"])
    }
}
