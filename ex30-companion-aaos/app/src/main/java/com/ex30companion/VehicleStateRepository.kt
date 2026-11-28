package com.ex30companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Equal values received at different times are still distinct VHAL samples. */
class PropertySample(val value: Any)

object VehicleStateRepository {
    private val samples = MutableStateFlow<Map<Int, PropertySample>>(emptyMap())
    val state = samples.asStateFlow()

    /** Unavailable or failed properties must not be advertised or included in reconnect snapshots. */
    fun updateFromVehicle(propertyId: Int, value: Any?) {
        samples.update { current ->
            if (value == null) current - propertyId else current + (propertyId to PropertySample(value))
        }
    }
}
