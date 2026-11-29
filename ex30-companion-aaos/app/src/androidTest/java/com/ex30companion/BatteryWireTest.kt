package com.ex30companion

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.property.CarPropertyManager
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatteryWireTest {
    @Test fun lossOfPackCapacitySurvivesAndroidJsonEncoding() {
        val id = VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY
        val pending = PendingVehicleFields()
        try {
            VehicleStateRepository.updateFromVehicle(id, 60000f)
            pending.stageLatest(resendAll = true)
            assertEquals(60000.0, JSONObject(pending.drain()).getDouble("pack_capacity_wh"), 0.0)

            VehicleStateRepository.updateFromVehicle(id, null)
            pending.stageLatest()
            val wire = JSONObject(JSONObject(pending.drain()).toString())
            assertTrue(wire.has("pack_capacity_wh"))
            assertTrue(wire.isNull("pack_capacity_wh"))
        } finally {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }

    @Test fun companionPublishesBatteryEnergyAndPackCapacityFromTheVehicle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.checkSelfPermission(Car.PERMISSION_ENERGY) == PackageManager.PERMISSION_GRANTED)
        val energy = VehiclePropertyIds.EV_BATTERY_LEVEL
        val capacity = VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY
        val car = Car.createCar(context)
        val service = CarPropertyService(context)
        try {
            val manager = car.getCarManager(Car.PROPERTY_SERVICE) as CarPropertyManager
            assumeTrue(manager.getCarPropertyConfig(energy) != null && manager.getCarPropertyConfig(capacity) != null)
            VehicleStateRepository.updateFromVehicle(energy, null)
            VehicleStateRepository.updateFromVehicle(capacity, null)
            service.start()
            val timeout = SystemClock.elapsedRealtime() + 5000
            while (!VehicleStateRepository.state.value.keys.containsAll(listOf(energy, capacity)) &&
                SystemClock.elapsedRealtime() < timeout) {
                SystemClock.sleep(50)
            }
            val pending = PendingVehicleFields().apply { stageLatest(resendAll = true) }
            val wire = JSONObject(pending.drain())
            assertTrue(wire.getDouble("soc_aaos") >= 0.0)
            val reportedCapacity = manager.getFloatProperty(capacity, 0).toDouble()
            assertTrue(reportedCapacity > 0.0)
            assertEquals(reportedCapacity, wire.getDouble("pack_capacity_wh"), 0.0)
        } finally {
            service.stop()
            car.disconnect()
        }
    }
}
