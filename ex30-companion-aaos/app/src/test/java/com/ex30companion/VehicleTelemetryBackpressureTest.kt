package com.ex30companion

import com.ex30companion.PropertyCatalog.EV_CHARGE_PERCENT_LIMIT
import com.ex30companion.PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleTelemetryBackpressureTest {
    private val pending = PendingVehicleFields()

    @After fun clearSamples() {
        VehicleStateRepository.updateFromVehicle(EV_CHARGE_PERCENT_LIMIT, null)
        VehicleStateRepository.updateFromVehicle(EV_CURRENT_BATTERY_CAPACITY, null)
    }

    private fun update(id: Int, value: Float?) {
        VehicleStateRepository.updateFromVehicle(id, value)
        pending.stageLatest()
    }

    private fun encode(fields: Map<String, Any?>): String = fields.toString()

    @Test(timeout = 5000) fun blockedWriterKeepsCapacityWithdrawalAndLatestTarget() = runBlocking {
        val queue = Channel<String>(1)
        update(EV_CURRENT_BATTERY_CAPACITY, 64_100f)
        pending.enqueueBatch(queue, ::encode)
        update(EV_CURRENT_BATTERY_CAPACITY, null)
        val withdrawal = launch(start = CoroutineStart.UNDISPATCHED) { pending.enqueueBatch(queue, ::encode) }
        assertTrue(withdrawal.isActive)

        // The VHAL collector must still be able to stage the newest per-field samples.
        update(EV_CHARGE_PERCENT_LIMIT, 80f)
        update(EV_CHARGE_PERCENT_LIMIT, 90f)
        assertEquals("{current_pack_capacity_wh=64100.0}", queue.receive())
        withdrawal.join()
        val target = launch(start = CoroutineStart.UNDISPATCHED) { pending.enqueueBatch(queue, ::encode) }
        assertTrue(target.isActive)
        assertEquals("{current_pack_capacity_wh=null}", queue.receive())
        target.join()
        assertEquals("{charge_percent_limit_pct=90.0}", queue.receive())
    }

    @Test(timeout = 5000) fun disconnectCancelsBlockedProducerAndSeedsLatestOnNewSocket() = runBlocking {
        val oldQueue = Channel<String>(1)
        update(EV_CHARGE_PERCENT_LIMIT, 80f)
        pending.enqueueBatch(oldQueue, ::encode)
        update(EV_CHARGE_PERCENT_LIMIT, 90f)
        val producer = launch(start = CoroutineStart.UNDISPATCHED) { pending.enqueueBatch(oldQueue, ::encode) }
        assertTrue(producer.isActive)
        producer.cancelAndJoin()
        oldQueue.cancel()

        val newQueue = Channel<String>(1)
        val reconnected = PendingVehicleFields()
        reconnected.stageLatest(resendAll = true)
        reconnected.enqueueBatch(newQueue, ::encode)
        assertEquals("{charge_percent_limit_pct=90.0}", newQueue.receive())
    }
}
