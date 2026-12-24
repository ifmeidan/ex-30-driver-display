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
        assertNull(readings["soh"])
        assertNull(BatteryDisplay.percent(readings - "remain"))
        assertNull(BatteryDisplay.percent(readings - "usable" - "nominal"))
    }

    @Test fun dashboardAcceptsLiveReadingsAndNeverExposesRawReplies() {
        assertTrue(BatteryDisplay.read(emptyMap(), emptyMap()).isEmpty())
        val values = BatteryDisplay.read(emptyMap(), mapOf(
            "soh" to "NaN", "avg_c" to "0", "volts" to "391.8", "4801" to "1234",
            "cell_hi" to "3.644", "cell_lo" to "3.641", "delta_mv" to "3", "bms_soc" to "101",
        ))
        assertEquals(mapOf("avg_c" to 0.0, "volts" to 391.8, "cell_hi" to 3.644,
            "cell_lo" to 3.641, "delta_mv" to 3.0), values)
    }

    @Test fun bmsMeasurementsNeverReplaceOrChangeTheVehiclePercentage() {
        val vehicle = mapOf(
            VehiclePropertyIds.EV_BATTERY_LEVEL to PropertySample(55_182f),
            PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY to PropertySample(64_920f),
            VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY to PropertySample(66_000f),
        )
        val values = BatteryDisplay.read(vehicle, mapOf("bms_soc" to "83.204"))
        assertEquals(85.0, BatteryDisplay.percent(values)!!, 0.001)
        assertFalse(values.containsKey("bms_soc"))
        assertEquals(values, BatteryDisplay.read(vehicle, emptyMap()))
        assertNull(BatteryDisplay.percent(values - "remain"))
        assertNull(BatteryDisplay.percent(mapOf("bms_soc" to 0.0)))
    }
}
