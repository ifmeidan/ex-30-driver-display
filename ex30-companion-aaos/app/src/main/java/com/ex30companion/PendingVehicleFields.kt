package com.ex30companion

import kotlinx.coroutines.channels.SendChannel

/** Coalesces vehicle readings using the same baseline for live updates and reconnect snapshots. */
internal class PendingVehicleFields {
    private var previous = emptyMap<Int, PropertySample>()
    private val pending = mutableMapOf<Int, WireFieldMapper.Wire>()

    @Synchronized
    fun stageLatest(resendAll: Boolean = false) {
        // Read under this lock so a delayed collector cannot roll back a newer reconnect seed.
        val current = VehicleStateRepository.wireSnapshot()
        if (resendAll) pending.clear()
        for (id in previous.keys - current.keys) {
            pending.remove(id)
            // An absent key in a delta means unchanged; actively withdraw these optional estimates.
            if (!resendAll) WireFieldMapper.map(id, null)?.let { pending[id] = it }
        }
        for ((id, sample) in current) {
            if (resendAll || previous[id]?.value != sample.value) {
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

    @Synchronized
    fun drain(): Map<String, Any?> {
        if (pending.isEmpty()) return emptyMap()
        val fields = pending.values.associate { it.field to it.value }
        pending.clear()
        return fields
    }
}
