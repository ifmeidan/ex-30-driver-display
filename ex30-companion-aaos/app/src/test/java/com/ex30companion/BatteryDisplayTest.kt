package com.ex30companion

import android.car.VehiclePropertyIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryDisplayTest {
    @Test fun parkedGateRejectsMissingGearMotionAndGearConflicts() {
        val parked = mapOf(VehiclePropertyIds.GEAR_SELECTION to PropertySample(4))
        assertTrue(BatteryDisplay.inPark(parked))
        assertTrue(BatteryDisplay.inPark(parked + (VehiclePropertyIds.PERF_VEHICLE_SPEED to PropertySample(0f))))
        assertFalse(BatteryDisplay.inPark(emptyMap()))
        assertFalse(BatteryDisplay.inPark(parked + (VehiclePropertyIds.CURRENT_GEAR to PropertySample(8))))
        assertFalse(BatteryDisplay.inPark(parked + (VehiclePropertyIds.PERF_VEHICLE_SPEED to PropertySample(-0.1f))))
        assertFalse(BatteryDisplay.inPark(parked + (VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY to PropertySample(1f))))
    }

    @Test fun vehicleEnergyUsesCurrentCapacityAndNeverDerivesHealthFromCapacity() {
        val state = mapOf(
            VehiclePropertyIds.EV_BATTERY_LEVEL to PropertySample(41024f),
            VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY to PropertySample(66000f),
            VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE to PropertySample(-18860000f),
            PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY to PropertySample(64100f),
            PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT to PropertySample(32f),
        )
        val readings = BatteryDisplay.read(state, mapOf("power" to "50", "usable" to "40"))
        assertEquals(64.0, BatteryDisplay.percent(readings)!!, 0.0001)
        assertEquals(62.15758, BatteryDisplay.percent(readings - "usable")!!, 0.0001)
        assertEquals(-18.86, readings.getValue("power"), 0.0001)
        assertEquals(32.0, readings.getValue("limit"), 0.0001)
        assertEquals(listOf("volts", "bms_soc", "kw", "amps", "percent", "power"),
            BatteryMetric.comparison.take(6).map { it.key })
        assertNull(readings["soh"])
        assertNull(BatteryDisplay.percent(readings - "remain"))
        assertNull(BatteryDisplay.percent(readings - "usable" - "nominal"))
    }

    @Test fun livePageUsesOnlyConfirmedKeysAndNeverSubstitutesDemoSamples() {
        val live = BatteryMetric.confirmed.map { it.key }.toSet()
        assertEquals(setOf("avg_c", "max_c", "sensor", "soh", "aux_v", "amps"), live)
        assertFalse(BatteryMetric.candidates.any { it.key in live })
        assertTrue(BatteryDisplay.read(emptyMap(), emptyMap()).isEmpty())
        val values = BatteryDisplay.read(emptyMap(), mapOf("soh" to "NaN", "avg_c" to "0", "volts" to "391.8"))
        assertEquals(mapOf("avg_c" to 0.0, "volts" to 391.8), values)
    }

    @Test fun testPageShowsOnlySortedHexDids() {
        val sample = mapOf("E303" to "FF01", "4801" to "79E0", "4802" to "DE3", "soh" to "99")
        assertEquals("4801   79 E0\nE303   FF 01", BatteryDisplay.hex(sample))
    }
}
