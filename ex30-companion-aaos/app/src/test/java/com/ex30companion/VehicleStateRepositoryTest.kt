package com.ex30companion

import android.car.VehiclePropertyIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Test

class VehicleStateRepositoryTest {
    @Test fun reconnectOmitsUnavailableFieldAndSendsItsFirstEqualRecovery() {
        val id = VehiclePropertyIds.PERF_VEHICLE_SPEED
        val fields = PendingVehicleFields()
        try {
            VehicleStateRepository.updateFromVehicle(id, 0f)
            fields.stageLatest()
            assertEquals(0f, fields.drain()["speed_aaos"])

            // The reconnect snapshot observes an outage before the usual collector runs.
            VehicleStateRepository.updateFromVehicle(id, null)
            fields.stageLatest(resendAll = true)
            assertFalse(fields.drain().containsKey("speed_aaos"))

            VehicleStateRepository.updateFromVehicle(id, 0f)
            fields.stageLatest()
            assertEquals(0f, fields.drain()["speed_aaos"])
            VehicleStateRepository.updateFromVehicle(id, 0f)
            fields.stageLatest()
            assertFalse(fields.drain().containsKey("speed_aaos"))

            fields.stageLatest(resendAll = true)
            assertEquals(0f, fields.drain()["speed_aaos"])
        } finally {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }

    @Test fun batteryCapacityAndEnergyHaveIndependentDeltasAndExplicitLoss() {
        val usable = VehiclePropertyIds.EV_CURRENT_BATTERY_CAPACITY
        val energy = VehiclePropertyIds.EV_BATTERY_LEVEL
        val nominal = VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY
        val fields = PendingVehicleFields()
        try {
            VehicleStateRepository.updateFromVehicle(usable, 60000f)
            VehicleStateRepository.updateFromVehicle(energy, 52200f)
            VehicleStateRepository.updateFromVehicle(nominal, 63000f)
            fields.stageLatest(resendAll = true)
            assertEquals(mapOf("soc_aaos" to 52200f, "usable_capacity_wh" to 60000f,
                "pack_capacity_wh" to 63000f), fields.drain())

            VehicleStateRepository.updateFromVehicle(usable, null)
            VehicleStateRepository.updateFromVehicle(energy, 0f)
            fields.stageLatest()
            assertEquals(mapOf("soc_aaos" to 0f, "usable_capacity_wh" to null), fields.drain())
            fields.stageLatest(resendAll = true)
            assertFalse(fields.drain().containsKey("usable_capacity_wh"))
            assertEquals(null, WireFieldMapper.map(usable, 0f))
            assertEquals(null, WireFieldMapper.map(energy, Float.NaN))
        } finally {
            for (id in listOf(usable, energy, nominal)) VehicleStateRepository.updateFromVehicle(id, null)
        }
    }

    @Test fun repeatedSamplesAreFreshAndFailedSamplesAreExcludedUntilRecovery() {
        val id = 123
        try {
            VehicleStateRepository.updateFromVehicle(id, 0f)
            val first = VehicleStateRepository.state.value.getValue(id)
            VehicleStateRepository.updateFromVehicle(id, 0f)
            val second = VehicleStateRepository.state.value.getValue(id)
            assertNotSame(first, second)
            assertEquals(first.value, second.value)

            VehicleStateRepository.updateFromVehicle(id, null)
            assertFalse(VehicleStateRepository.state.value.containsKey(id))
            VehicleStateRepository.updateFromVehicle(id, 0f)
            assertEquals(0f, VehicleStateRepository.state.value.getValue(id).value)
        } finally {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }
}
