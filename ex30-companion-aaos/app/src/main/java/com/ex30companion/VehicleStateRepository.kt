package com.ex30companion

import android.car.VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED
import android.car.VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY
import com.ex30companion.PropertyCatalog.EV_CHARGE_PERCENT_LIMIT
import com.ex30companion.PropertyCatalog.EV_CHARGE_TIME_REMAINING
import com.ex30companion.PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Equal values received at different times are still distinct VHAL samples. */
class PropertySample(val value: Any) {
    internal var travel: Travel? = null
        private set
    internal var timestampNs: Long = 0
        private set
    internal constructor(value: Any, travel: Travel, ns: Long) : this(value) {
        this.travel = travel
        timestampNs = ns
    }
}

object VehicleStateRepository {
    private val meter = RawSpeedMeter()
    internal val distanceCheck by lazy { DistanceCheck() }
    private val samples = MutableStateFlow<Map<Int, PropertySample>>(emptyMap())
    val state = samples.asStateFlow()

    /** A positive estimate may arrive just before the initial port reading. Publish them together. */
    internal fun wireSnapshot(): Map<Int, PropertySample> {
        val current = state.value
        val seconds = current[EV_CHARGE_TIME_REMAINING]?.value as? Int
        return if (seconds != null && seconds > 0 && current[EV_CHARGE_PORT_CONNECTED]?.value != true) {
            current - EV_CHARGE_TIME_REMAINING
        } else current
    }

    /** Unavailable or failed properties must not be advertised or included in reconnect snapshots. */
    @Synchronized
    fun updateFromVehicle(propertyId: Int, value: Any?, timestampNs: Long = 0L) {
        val isSpeed = propertyId == android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED
        if (isSpeed && meter.outdated(timestampNs)) return
        val travel = if (isSpeed) meter.sample((value as? Number)?.toDouble(), timestampNs) else null
        if (isSpeed && BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
            distanceCheck.record(timestampNs, (value as? Number)?.toDouble(), travel)
        }
        samples.update { current ->
            val sample = when (propertyId) {
                PropertyCatalog.EV_CHARGE_STATE -> (value as? Int)?.takeIf { it in 0..4 }
                android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED,
                android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY ->
                    (value as? Number)?.takeIf { it.toDouble() in -100.0..100.0 }
                PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT -> (value as? Float)?.takeIf { it in 0f..200f }
                EV_CHARGE_PERCENT_LIMIT -> (value as? Float)?.takeIf { it in 0f..100f }
                INFO_EV_BATTERY_CAPACITY, EV_CURRENT_BATTERY_CAPACITY -> (value as? Float)?.takeIf { it.isFinite() && it > 0f }
                EV_CHARGE_TIME_REMAINING -> (value as? Int)?.takeIf {
                    it >= 0 && (it == 0 || current[EV_CHARGE_PORT_CONNECTED]?.value != false)
                }
                else -> value
            }
            val next = if (sample == null) current - propertyId else current + (propertyId to
                if (travel == null) PropertySample(sample) else PropertySample(sample, travel, timestampNs))
            // An unplug or lost port reading ends the previous charge session.
            if (propertyId == EV_CHARGE_PORT_CONNECTED && value != true &&
                next[EV_CHARGE_TIME_REMAINING]?.value != 0) {
                next - EV_CHARGE_TIME_REMAINING
            } else next
        }
    }
}
