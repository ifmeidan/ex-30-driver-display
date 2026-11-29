package com.ex30companion

/** Coalesces vehicle readings using the same baseline for live updates and reconnect snapshots. */
internal class PendingVehicleFields {
    private var previous = emptyMap<Int, PropertySample>()
    private val pending = mutableMapOf<Int, PropertySample>()

    @Synchronized
    fun stageLatest(resendAll: Boolean = false) {
        // Read under this lock so a delayed collector cannot roll back a newer reconnect seed.
        val current = VehicleStateRepository.state.value
        pending.keys.retainAll(current.keys)
        for ((id, sample) in current) {
            if (resendAll || previous[id]?.value != sample.value) pending[id] = sample
        }
        previous = current
    }

    @Synchronized
    fun drain(): Map<String, Any> {
        if (pending.isEmpty()) return emptyMap()
        val fields = mutableMapOf<String, Any>()
        for ((id, sample) in pending) {
            val wire = WireFieldMapper.map(id, sample.value) ?: continue
            fields[wire.field] = wire.value
        }
        pending.clear()
        return fields
    }
}
