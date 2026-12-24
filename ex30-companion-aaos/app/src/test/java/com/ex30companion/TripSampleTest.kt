package com.ex30companion

import android.car.VehiclePropertyIds.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TripSampleTest {
    @Test fun integrationUsesEventTimeSplitsDirectionAndSkipsMissingCoverage() {
        val meter = RawSpeedMeter { 41 }
        val sec = 1_000_000_000L
        assertEquals(Travel(41, 1, 0, 0), meter.sample(10.0, sec))
        assertEquals(Travel(41, 2, 10000, 0), meter.sample(10.0, 2 * sec))
        assertNull(meter.sample(null, sec + sec / 2))
        assertNull(meter.sample(-99.0, 2 * sec))
        assertEquals(Travel(41, 3, 15000, 0), meter.sample(-10.0, 3 * sec))
        assertEquals(Travel(41, 4, 25000, 0), meter.sample(-10.0, 4 * sec))
        assertEquals(Travel(41, 5, 25000, 1), meter.sample(10.0, 9 * sec))
        assertNull(meter.sample(Double.NaN, 10 * sec))
        assertNull(meter.sample(101.0, 11 * sec))
        assertEquals(Travel(41, 6, 25000, 2), meter.sample(0.0, 12 * sec))
        assertEquals(Travel(41, 7, 25000, 2), meter.sample(0.0, 13 * sec))
    }

    @Test fun diagnosticTraceIsOptionalBoundedAndDeletable() {
        val check = DistanceCheck(4)
        val meter = RawSpeedMeter { 1 }
        assertNull(check.result())
        check.begin()
        for (i in 1L..5L) {
            val ns = i * 1_000_000_000L
            val speed = if (i == 3L) null else 12.5
            check.record(ns, speed, meter.sample(speed, ns))
        }
        assertEquals(DistanceCheck.Result(3, 12.5, 1, 2000, true), check.result())
        check.clear()
        assertNull(check.result())
    }

    @Test fun manualConsentRejectsMovementOrConflictingGear() {
        val p = mapOf(GEAR_SELECTION to PropertySample(4))
        assertTrue(BridgeWifi.inPark(p))
        assertFalse(BridgeWifi.inPark(p + (CURRENT_GEAR to PropertySample(8))))
        assertFalse(BridgeWifi.inPark(p + (PERF_VEHICLE_SPEED to PropertySample(8f))))
    }

    @Test fun bothChannelsCarrySameCumulativeCounterAndLegacyNeverGetsIt() = runBlocking {
        val state = VehicleStateRepository
        val pending = PendingVehicleFields()
        val queue = Channel<String>(4)
        val raw = PERF_VEHICLE_SPEED
        val display = PERF_VEHICLE_SPEED_DISPLAY
        val epochNs = 100_000_000_000L
        try {
            state.updateFromVehicle(display, 20f)
            state.updateFromVehicle(raw, 10f, epochNs)
            state.updateFromVehicle(PropertyCatalog.EV_CHARGE_STATE, 3)
            pending.stageLatest(true)
            pending.enqueueState(queue, null, true)
            val seed = JSONObject(queue.receive())
            assertTrue(seed.getBoolean("full"))
            val start = seed.getJSONArray("trip").getInt(4)
            state.updateFromVehicle(raw, 10f, epochNs + 1_000_000_000L)
            state.updateFromVehicle(raw, null, epochNs + 100L)
            pending.stageLatest()
            pending.enqueueState(queue, null, true)
            val delta = JSONObject(queue.receive())
            assertFalse(delta.has("full"))
            assertEquals(10.0, delta.getJSONObject("fields").getDouble("speed_aaos"), 0.0)
            assertEquals(20.0, delta.getJSONObject("fields").getDouble("speed_display_aaos"), 0.0)
            assertEquals(epochNs + 1_000_000_000L, delta.getLong("speed_ns"))
            assertEquals(10_000, delta.getJSONArray("trip").getInt(4) - start)
            assertEquals(17, JSONArray(String(BleProtocol.payload())).length())
            assertEquals(18, JSONArray(String(BleProtocol.payload(3))).length())
            val packet = BleProtocol.payload(3, tripSupported = true, precise = true)
            assertTrue(packet.size <= 216)
            val ble = JSONArray(String(packet))
            assertEquals(19, ble.length())
            assertEquals(1, ble.getJSONArray(18).getInt(0))
            assertEquals(3, ble.getJSONArray(18).getInt(1))
            assertEquals(delta.getJSONArray("trip").toString(), ble.getJSONArray(18).toString())
            state.updateFromVehicle(raw, null)
            pending.stageLatest()
            val withdrawn = pending.takeState(true, false)!!
            assertNull(withdrawn.trip.travel)
            assertTrue(withdrawn.full)
            assertTrue("speed_display_aaos" in withdrawn.fields)
        } finally {
            listOf(raw, display, PropertyCatalog.EV_CHARGE_STATE).forEach { state.updateFromVehicle(it, null) }
        }
    }

    @Test fun withdrawingLastFieldProducesExplicitEmptyFullSnapshot() {
        val pending = PendingVehicleFields()
        VehicleStateRepository.updateFromVehicle(CURRENT_GEAR, 8)
        pending.stageLatest(true)
        assertEquals("D", pending.takeState(false, false)?.fields?.get("gear"))
        VehicleStateRepository.updateFromVehicle(CURRENT_GEAR, null)
        pending.stageLatest()
        assertTrue(pending.takeState(false, false)!!.full)
        assertNull(pending.takeState(false, false))
    }
}
