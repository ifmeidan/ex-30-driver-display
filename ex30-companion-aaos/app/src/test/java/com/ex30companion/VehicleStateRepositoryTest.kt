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
