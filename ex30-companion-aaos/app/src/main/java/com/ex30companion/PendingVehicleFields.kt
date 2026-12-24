package com.ex30companion

import kotlinx.coroutines.channels.SendChannel

/** Coalesces vehicle readings using the same baseline for live updates and reconnect snapshots. */
internal class PendingVehicleFields {
    private var previous = emptyMap<Int, PropertySample>()
    private var needsFull = false
    private var lastTrip: TripSample? = null
    private val pending = mutableMapOf<Int, WireFieldMapper.Wire>()

    @Synchronized
    fun stageLatest(resendAll: Boolean = false) {
        // Read under this lock so a delayed collector cannot roll back a newer reconnect seed.
        val current = VehicleStateRepository.wireSnapshot()
        // A dropped non-nullable property requires a fresh full snapshot. Older
        // receivers keep their v1 delta contract for optional energy withdrawals.
        if (resendAll || (previous.keys - current.keys).any {
                it !in PropertyCatalog.optionalEnergyFields && it != PropertyCatalog.EV_CHARGE_STATE
            }) needsFull = true
        if (needsFull) pending.clear()
        for (id in previous.keys - current.keys) {
            pending.remove(id)
            // An absent key in a delta means unchanged; actively withdraw these optional estimates.
            if (!needsFull) WireFieldMapper.map(id, null)?.let { pending[id] = it }
        }
        for ((id, sample) in current) {
            if (needsFull || previous[id]?.value != sample.value ||
                (sample.timestampNs > 0 && sample.timestampNs != previous[id]?.timestampNs)) {
                WireFieldMapper.map(id, sample.value)?.let { pending[id] = it }
            }
        }
        previous = current
    }

    suspend fun enqueueBatch(queue: SendChannel<String>, encode: (Map<String, Any?>) -> String) =
        enqueueBatch(queue, force = false, encode)

    suspend fun enqueueBatch(
        queue: SendChannel<String>, force: Boolean, encode: (Map<String, Any?>) -> String,
    ) {
        // drain() releases the monitor before waiting for the writer. New readings can still coalesce.
        val fields = drain()
        if (force || fields.isNotEmpty()) queue.send(encode(fields))
    }

    internal data class Batch(val fields: Map<String, Any?>, val full: Boolean, val speedNs: Long, val trip: TripSample)

    @Synchronized
    fun takeState(precise: Boolean, prefsChanged: Boolean): Batch? {
        val sample = TripSample.from(previous, precise)
        if (pending.isEmpty() && !(needsFull && lastTrip != null) && !prefsChanged && (lastTrip == sample || lastTrip == null)) return null
        lastTrip = sample
        val speed = previous[android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED]
        return Batch(fields = pending.values.associate { it.field to it.value }, full = needsFull,
            speedNs = speed?.timestampNs ?: 0L, trip = sample).also {
            pending.clear()
            needsFull = false
        }
    }

    @Synchronized
    fun drain(): Map<String, Any?> {
        needsFull = false
        if (pending.isEmpty()) return emptyMap()
        val fields = pending.values.associate { it.field to it.value }
        pending.clear()
        return fields
    }
}
