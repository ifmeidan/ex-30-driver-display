package com.ex30companion

import android.car.Car
import android.car.hardware.CarPropertyConfig
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Wraps the per-property Car/CarPropertyManager wiring. Owns one Car instance,
 * inspects each entry in [PropertyCatalog], and registers a callback for every
 * property whose config is non-null and whose permission is granted. Results
 * land in [VehicleStateRepository] — this class never reads back from it.
 *
 * Read-only by construction: there is no setProperty path. The verifyReadOnly
 * Gradle task enforces it across the whole module.
 */
class CarPropertyService(private val context: Context) {

    private var car: Car? = null
    private var manager: CarPropertyManager? = null
    private var parked = false
    private val waitingForPermission = mutableSetOf<PropertyCatalog.Entry>()

    fun start() {
        if (car != null) return
        val created = Car.createCar(context.applicationContext)
        car = created
        val mgr = created.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
        manager = mgr ?: return
        for (entry in PropertyCatalog.entries) {
            register(mgr, entry)
        }
    }

    /**
     * Parked (driver left): drop every subscription except the ones that can
     * end parked mode — ignition and the charge port. The 30 Hz power feed
     * in particular must not keep ticking for a locked, empty car. Unparked:
     * re-register the full catalog (STATIC entries just re-read once).
     */
    fun setParked(nowParked: Boolean) {
        if (nowParked == parked) return
        parked = nowParked
        val mgr = manager ?: return
        for (entry in PropertyCatalog.entries) {
            if (entry.propertyId in KEEP_WHILE_PARKED) continue
            if (nowParked) {
                try { mgr.unregisterCallback(callback, entry.propertyId) } catch (_: Throwable) {}
                if (entry.propertyId in PropertyCatalog.optionalEnergyFields || entry.propertyId in TRANSIENT_FIELDS) {
                    VehicleStateRepository.updateFromVehicle(entry.propertyId, null)
                }
            } else {
                register(mgr, entry)
            }
        }
    }

    fun refreshPermissions() {
        val mgr = manager ?: return
        for (entry in waitingForPermission.toList()) {
            if (!parked || entry.propertyId in KEEP_WHILE_PARKED) register(mgr, entry)
        }
    }

    fun stop() {
        manager?.let { mgr ->
            try { mgr.unregisterCallback(callback) } catch (_: Throwable) {}
        }
        try { car?.disconnect() } catch (_: Throwable) {}
        car = null
        manager = null
        waitingForPermission.clear()
        TRANSIENT_FIELDS.forEach { VehicleStateRepository.updateFromVehicle(it, null) }
        VehicleStateRepository.updateFromVehicle(android.car.VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED, null)
        PropertyCatalog.optionalEnergyFields.keys.forEach { VehicleStateRepository.updateFromVehicle(it, null) }
    }

    private fun register(mgr: CarPropertyManager, entry: PropertyCatalog.Entry) {
        val id = entry.propertyId
        if (ContextCompat.checkSelfPermission(context, entry.permission) != PackageManager.PERMISSION_GRANTED) {
            waitingForPermission.add(entry)
            VehicleStateRepository.updateFromVehicle(id, null)
            return
        }
        waitingForPermission.remove(entry)

        val config = try {
            mgr.getCarPropertyConfig(id)
        } catch (_: RuntimeException) {
            null
        }
        if (config == null) {
            VehicleStateRepository.updateFromVehicle(id, null)
            return
        }

        // A STATIC property supplies one reading and does not need a callback.
        if (config.changeMode == CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_STATIC) {
            val sample = try {
                mgr.getProperty<Any>(id, 0)
            } catch (_: RuntimeException) {
                null
            }
            val value = sample?.takeIf { it.status == CarPropertyValue.STATUS_AVAILABLE }?.value
            VehicleStateRepository.updateFromVehicle(id, value)
            return
        }

        val rate = when (config.changeMode) {
            CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_CONTINUOUS -> {
                val cap = CONTINUOUS_RATE_CAP_HZ[id] ?: DEFAULT_CONTINUOUS_RATE_HZ
                config.maxSampleRate
                    .coerceAtMost(cap)
                    .coerceAtLeast(config.minSampleRate)
            }
            else -> CarPropertyManager.SENSOR_RATE_ONCHANGE
        }
        val registered = try {
            mgr.registerCallback(callback, id, rate)
        } catch (_: RuntimeException) {
            false
        }
        if (!registered) VehicleStateRepository.updateFromVehicle(id, null)
    }

    private val callback = object : CarPropertyManager.CarPropertyEventCallback {
        override fun onChangeEvent(value: CarPropertyValue<*>) {
            if (manager == null || (parked && value.propertyId !in KEEP_WHILE_PARKED)) return
            val sample = if (value.status == CarPropertyValue.STATUS_AVAILABLE) value.value else null
            VehicleStateRepository.updateFromVehicle(value.propertyId, sample, value.timestamp)
        }

        override fun onErrorEvent(propId: Int, zone: Int) {
            if (manager == null || (parked && propId !in KEEP_WHILE_PARKED)) return
            VehicleStateRepository.updateFromVehicle(propId, null)
        }
    }

    companion object {
        private val TRANSIENT_FIELDS = setOf(
            android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED,
            android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY,
            android.car.VehiclePropertyIds.CURRENT_GEAR,
            android.car.VehiclePropertyIds.GEAR_SELECTION,
            android.car.VehiclePropertyIds.RANGE_REMAINING,
            android.car.VehiclePropertyIds.EV_BATTERY_LEVEL,
            android.car.VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE,
            PropertyCatalog.EV_CHARGE_STATE,
        )
        // Subscriptions that survive parked mode: the exit conditions.
        private val KEEP_WHILE_PARKED = setOf(
            android.car.VehiclePropertyIds.IGNITION_STATE,
            android.car.VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED,
        )

        // Per-property cap for CONTINUOUS properties. The VHAL reports
        // maxSampleRate values far higher than the bridge needs — cap each
        // property to the rate the Pi UI can actually consume.
        private const val DEFAULT_CONTINUOUS_RATE_HZ = 1f
        private val CONTINUOUS_RATE_CAP_HZ = mapOf(
            android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED to 10f,
            android.car.VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY to 10f,
            // 30Hz so the power/regen gauges move smoothly with pedal input;
            // pair with the 33ms coalescer tick in BridgeClient.
            android.car.VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE to 30f,
            android.car.VehiclePropertyIds.EV_BATTERY_LEVEL to 0.5f,
            android.car.VehiclePropertyIds.RANGE_REMAINING to 0.5f,
            PropertyCatalog.EV_CHARGE_TIME_REMAINING to 0.5f,
            android.car.VehiclePropertyIds.ENV_OUTSIDE_TEMPERATURE to 0.5f,
        )
    }
}
