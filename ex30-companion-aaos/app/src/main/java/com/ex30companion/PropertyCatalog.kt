package com.ex30companion

import android.car.Car
import android.car.VehiclePropertyIds

/**
 * Single source of truth for the v1 property cut. Mirrors
 * `docs/properties.md` (v1 freeze).
 *
 * If you change this list, change the doc. If you change the doc, change this.
 */
object PropertyCatalog {

    data class Entry(
        val propertyId: Int,
        val permission: String,
    )

    // Stable VHAL IDs; some supported head units predate these Car SDK constants.
    const val EV_CHARGE_STATE = 0x11400f41
    const val EV_CHARGE_PERCENT_LIMIT = 0x11600f40
    const val EV_CHARGE_TIME_REMAINING = 0x11400f43
    const val EV_CURRENT_BATTERY_CAPACITY = 0x1160030d

    const val EV_CHARGE_CURRENT_DRAW_LIMIT = 0x11600f3f

    internal val optionalEnergyFields = mapOf(
        EV_CHARGE_CURRENT_DRAW_LIMIT to "charge_current_limit_a",
        EV_CHARGE_PERCENT_LIMIT to "charge_percent_limit_pct",
        EV_CHARGE_TIME_REMAINING to "charge_time_remaining_s",
        EV_CURRENT_BATTERY_CAPACITY to "current_pack_capacity_wh",
    )

    val entries: List<Entry> = listOf(
        // --- Normal tier --------------------------------------------------
        Entry(VehiclePropertyIds.CURRENT_GEAR, Car.PERMISSION_POWERTRAIN),
        Entry(VehiclePropertyIds.ENV_OUTSIDE_TEMPERATURE, Car.PERMISSION_EXTERIOR_ENVIRONMENT),
        Entry(VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY, Car.PERMISSION_CAR_INFO),
        Entry(VehiclePropertyIds.EV_CHARGE_PORT_CONNECTED, Car.PERMISSION_ENERGY_PORTS),
        Entry(VehiclePropertyIds.GEAR_SELECTION, Car.PERMISSION_POWERTRAIN),
        Entry(VehiclePropertyIds.IGNITION_STATE, Car.PERMISSION_POWERTRAIN),
        Entry(VehiclePropertyIds.NIGHT_MODE, Car.PERMISSION_EXTERIOR_ENVIRONMENT),
        Entry(VehiclePropertyIds.PARKING_BRAKE_ON, Car.PERMISSION_POWERTRAIN),

        // --- Dangerous tier -----------------------------------------------
        Entry(VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE, Car.PERMISSION_ENERGY),
        Entry(EV_CHARGE_STATE, Car.PERMISSION_ENERGY),
        Entry(VehiclePropertyIds.EV_BATTERY_LEVEL, Car.PERMISSION_ENERGY),
        Entry(VehiclePropertyIds.PERF_VEHICLE_SPEED, Car.PERMISSION_SPEED),
        Entry(VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY, Car.PERMISSION_SPEED),
        Entry(VehiclePropertyIds.RANGE_REMAINING, Car.PERMISSION_ENERGY),
    ) + optionalEnergyFields.keys.map { Entry(it, Car.PERMISSION_ENERGY) }

    val dangerousPermissions = listOf(Car.PERMISSION_ENERGY, Car.PERMISSION_SPEED)
}
