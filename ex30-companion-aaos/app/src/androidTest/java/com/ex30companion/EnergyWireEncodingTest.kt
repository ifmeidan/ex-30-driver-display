package com.ex30companion

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EnergyWireEncodingTest {
    @Test fun stateJsonKeepsExplicitWithdrawalsDistinctFromZeroAndMissing() {
        val id = PropertyCatalog.EV_CHARGE_PERCENT_LIMIT
        val fields = PendingVehicleFields()
        val key = "charge_percent_limit_pct"
        try {
            VehicleStateRepository.updateFromVehicle(id, 0f)
            fields.stageLatest()
            assertEquals(0.0, JSONObject(fields.drain()).getDouble(key), 0.0)
            VehicleStateRepository.updateFromVehicle(id, null)
            fields.stageLatest()
            val cleared = JSONObject(JSONObject(fields.drain()).toString())
            assertTrue(cleared.has(key))
            assertTrue(cleared.isNull(key))
            fields.stageLatest(resendAll = true)
            assertFalse(JSONObject(fields.drain()).has(key))
        } finally {
            VehicleStateRepository.updateFromVehicle(id, null)
        }
    }
}
