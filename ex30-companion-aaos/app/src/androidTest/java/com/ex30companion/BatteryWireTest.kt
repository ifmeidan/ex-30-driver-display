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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatteryWireTest {
    @Test fun lossOfUsableCapacitySurvivesAndroidJsonEncoding() {
        val id = VehiclePropertyIds.EV_CURRENT_BATTERY_CAPACITY
        val pending = PendingVehicleFields()
        try {
            VehicleStateRepository.updateFromVehicle(id, 60000f)
            pending.stageLatest(resendAll = true)
            assertEquals(60000.0, JSONObject(pending.drain()).getDouble("usable_capacity_wh"), 0.0)

            VehicleStateRepository.updateFromVehicle(id, null)
            pending.stageLatest()
            val wire = JSONObject(JSONObject(pending.drain()).toString())
            assertTrue(wire.has("usable_capacity_wh"))
            assertTrue(wire.isNull("usable_capacity_wh"))
        } finally {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }

    @Test fun companionPublishesUsableCapacityFromASupportedVehicle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.checkSelfPermission(Car.PERMISSION_ENERGY) == PackageManager.PERMISSION_GRANTED)
        val id = VehiclePropertyIds.EV_CURRENT_BATTERY_CAPACITY
        val car = Car.createCar(context)
        val service = CarPropertyService(context)
        try {
            val manager = car.getCarManager(Car.PROPERTY_SERVICE) as CarPropertyManager
            assumeTrue(manager.getCarPropertyConfig(id) != null)
            VehicleStateRepository.updateFromVehicle(id, null)
            service.start()
            val timeout = SystemClock.elapsedRealtime() + 5000
            while (id !in VehicleStateRepository.state.value && SystemClock.elapsedRealtime() < timeout) {
                SystemClock.sleep(50)
            }
            val sample = VehicleStateRepository.state.value[id]
            assertNotNull("No usable capacity sample received", sample)
            val pending = PendingVehicleFields().apply { stageLatest(resendAll = true) }
            val wire = JSONObject(pending.drain())
            assertEquals((sample!!.value as Number).toDouble(), wire.getDouble("usable_capacity_wh"), 0.0)
        } finally {
            service.stop()
            car.disconnect()
        }
    }
}
