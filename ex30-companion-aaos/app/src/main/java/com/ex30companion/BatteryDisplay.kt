package com.ex30companion

import android.car.VehiclePropertyIds

internal data class BatteryMetric(val key: String, val label: Int, val unit: String, val decimals: Int = 1) {
    companion object {
        val local = listOf(
            BatteryMetric("remain", R.string.battery_remain, "kWh", 2),
            BatteryMetric("usable", R.string.battery_usable, "kWh", 2),
            BatteryMetric("nominal", R.string.battery_nominal, "kWh", 2),
            BatteryMetric("target", R.string.battery_target, "%", 0),
            BatteryMetric("limit", R.string.battery_limit, "A"),
            BatteryMetric("power", R.string.battery_power, "kW", 2),
        )
        val pack = listOf(
            BatteryMetric("volts", R.string.battery_volts, "V", 2),
            BatteryMetric("amps", R.string.battery_amps, "A"),
            BatteryMetric("kw", R.string.battery_kw, "kW", 2),
            BatteryMetric("soh", R.string.battery_soh, "%"),
            BatteryMetric("aux_v", R.string.battery_aux, "V", 2),
            BatteryMetric("coolant_c", R.string.battery_coolant, "°C"),
        )
        val cells = listOf(
            BatteryMetric("cell_hi", R.string.battery_high, "V", 3),
            BatteryMetric("cell_lo", R.string.battery_low, "V", 3),
            BatteryMetric("delta_mv", R.string.battery_delta, "mV", 0),
            BatteryMetric("hi_id", R.string.battery_hid, "", 0),
            BatteryMetric("lo_id", R.string.battery_lid, "", 0),
            BatteryMetric("sensor", R.string.battery_sensor, "", 0),
            BatteryMetric("avg_c", R.string.battery_avg, "°C"),
            BatteryMetric("max_c", R.string.battery_max, "°C"),
        )
        val obd = pack + cells
    }
}

internal object BatteryDisplay {
    // VehicleGear.GEAR_PARK. Unknown gear, conflicting gear readings and motion all block this screen.
    fun inPark(state: Map<Int, PropertySample>): Boolean {
        val gears = listOfNotNull(state[VehiclePropertyIds.GEAR_SELECTION], state[VehiclePropertyIds.CURRENT_GEAR])
        return gears.isNotEmpty() && gears.all { it.value == 4 } &&
            listOfNotNull(state[VehiclePropertyIds.PERF_VEHICLE_SPEED],
                state[VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY]).all { (it.value as? Number)?.toDouble() == 0.0 }
    }

    fun read(state: Map<Int, PropertySample>, obd: Map<String, String>) = buildMap<String, Double> {
        fun vehicle(key: String, id: Int, scale: Double = 1.0, positive: Boolean = true) {
            val raw = (state[id]?.value as? Number)?.toDouble() ?: return
            if (raw.isFinite() && (!positive || raw >= 0)) put(key, raw / scale)
        }
        vehicle("remain", VehiclePropertyIds.EV_BATTERY_LEVEL, 1000.0)
        vehicle("usable", PropertyCatalog.EV_CURRENT_BATTERY_CAPACITY, 1000.0)
        vehicle("nominal", VehiclePropertyIds.INFO_EV_BATTERY_CAPACITY, 1000.0)
        vehicle("range", VehiclePropertyIds.RANGE_REMAINING, 1000.0)
        vehicle("power", VehiclePropertyIds.EV_BATTERY_INSTANTANEOUS_CHARGE_RATE, 1_000_000.0, false)
        vehicle("target", PropertyCatalog.EV_CHARGE_PERCENT_LIMIT)
        vehicle("limit", PropertyCatalog.EV_CHARGE_CURRENT_DRAW_LIMIT)
        obd["bms_soc"]?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.let { put("bms_soc", it) }
        for (item in BatteryMetric.obd) {
            val raw = obd[item.key]?.toDoubleOrNull() ?: continue
            if (raw.isFinite()) put(item.key, raw)
        }
    }

    fun percent(values: Map<String, Double>): Double? {
        val remaining = values["remain"] ?: return null
        val capacity = values["usable"]?.takeIf { it > 0 } ?: values["nominal"]?.takeIf { it > 0 } ?: return null
        return (remaining / capacity * 100).coerceIn(0.0, 100.0)
    }

    data class Charge(val useBms: Boolean, val primary: Double?, val secondary: Double?)

    // Match the Pi gauge. If the BMS sample has expired, label the fallback AAOS.
    fun charge(values: Map<String, Double>, source: String): Charge {
        val aaos = percent(values)
        val bms = values["bms_soc"]
        return if (source == "bms" && bms != null) Charge(true, bms, aaos)
        else Charge(false, aaos, bms)
    }
}
