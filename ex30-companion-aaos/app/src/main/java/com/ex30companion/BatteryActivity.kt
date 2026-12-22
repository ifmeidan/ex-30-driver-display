package com.ex30companion

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.drivingstate.CarUxRestrictionsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ex30companion.databinding.ActivityBatteryBinding
import com.ex30companion.databinding.BatteryMetricBinding
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** Read-only vehicle dashboard. Fail closed when Park cannot be verified. */
class BatteryActivity : AppCompatActivity() {
    private lateinit var ui: ActivityBatteryBinding
    private val handler = Handler(Looper.getMainLooper())
    private var car: Car? = null
    private var restrictions: CarUxRestrictionsManager? = null
    private val readings = mutableListOf<Pair<BatteryMetric, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityBatteryBinding.inflate(layoutInflater)
        ui.root.visibility = View.INVISIBLE
        setContentView(ui.root)
        ui.root.keepClearOfSystemBars()
        ui.back.setOnClickListener { finish() }
        ui.settings.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        buildGrid(ui.aaosValues, BatteryMetric.local)
        buildGrid(ui.obdValues, BatteryMetric.pack)
        buildGrid(ui.cellValues, BatteryMetric.cells)
        ui.grant.setOnClickListener { startActivity(Intent(this, RationaleActivity::class.java)) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val states = VehicleStateRepository.state
                // When opened from the host on a first install the bridge may be starting cold.
                val first = withTimeoutOrNull(3000) {
                    states.first { VehiclePropertyIds.GEAR_SELECTION in it || VehiclePropertyIds.CURRENT_GEAR in it }
                }
                if (first == null || !BatteryDisplay.inPark(first)) {
                    closeForDriving()
                    return@repeatOnLifecycle
                }
                if (isFinishing) return@repeatOnLifecycle
                ui.grant.isVisible = checkSelfPermission(Car.PERMISSION_ENERGY) != PackageManager.PERMISSION_GRANTED
                render()
                ui.root.visibility = View.VISIBLE
                handler.postDelayed(tick, 1000)
                states.map(BatteryDisplay::inPark).distinctUntilChanged().collect {
                    if (!it) closeForDriving()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!allowParkedUi()) {
            closeForDriving()
            return
        }
        try {
            BridgeService.start(this)
        } catch (_: IllegalStateException) {
            finish()
        } catch (_: SecurityException) {
            finish()
        }
    }

    private fun allowParkedUi(): Boolean {
        return try {
            val service = Car.createCar(this) ?: return false
            car = service
            val manager = service.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE)
                as? CarUxRestrictionsManager ?: return false
            restrictions = manager
            manager.registerListener { rules ->
                if (rules.isRequiresDistractionOptimization) closeForDriving()
            }
            manager.currentCarUxRestrictions?.isRequiresDistractionOptimization == false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun closeForDriving() {
        if (isFinishing || isDestroyed) return
        ui.root.visibility = View.INVISIBLE
        Toast.makeText(this, R.string.battery_parked, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onStop() {
        ui.root.visibility = View.INVISIBLE
        handler.removeCallbacks(tick)
        runCatching { restrictions?.unregisterListener() }
        restrictions = null
        runCatching { car?.disconnect() }
        car = null
        super.onStop()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (isFinishing) return
            render()
            handler.postDelayed(this, 1000)
        }
    }

    private fun buildGrid(grid: LinearLayout, items: List<BatteryMetric>) {
        val config = resources.configuration
        val columns = ((config.screenWidthDp - 68) / (153 * config.fontScale)).toInt().coerceIn(1, 3)
        for (cells in items.chunked(columns)) {
            val row = LinearLayout(this).apply { weightSum = columns.toFloat() }
            grid.addView(row)
            cells.forEach { metric ->
                val cell = BatteryMetricBinding.inflate(layoutInflater, row, true)
                cell.label.setText(metric.label)
                readings += metric to cell.reading
            }
        }
    }

    private fun render() {
        val snapshot = BatteryFeed.current()
        val link = if (snapshot == null || snapshot.fields.isEmpty()) getString(R.string.battery_offline) else
            getString(R.string.battery_received, snapshot.source, snapshot.ageMs / 1000L)
        ui.status.text = if (BleSetup.enabled(this)) getString(R.string.battery_links, BleSetup.status(this), link) else link
        val values = BatteryDisplay.read(VehicleStateRepository.state.value, snapshot?.fields.orEmpty())
        val locale = resources.configuration.locales[0]
        fun format(number: Double?, digits: Int, unit: String): String {
            if (number == null) return "—"
            val text = String.format(locale, "%.${digits}f", number)
            return when (unit) {
                "" -> text
                "%" -> if (locale.language == "tr") "%$text" else "$text%"
                else -> "$text $unit"
            }
        }
        val charge = BatteryDisplay.charge(values, BridgeSettings.socSource(this))
        ui.chargeLabel.text = getString(R.string.battery_energy, if (charge.useBms) "BMS" else "AAOS")
        ui.soc.text = format(charge.primary, if (charge.useBms) 2 else 0, "%")
        val otherLabel = if (charge.useBms) R.string.battery_aaos_soc else R.string.battery_bms
        ui.secondaryCharge.text = getString(R.string.battery_secondary, getString(otherLabel),
            format(charge.secondary, if (charge.useBms) 0 else 2, "%"))
        ui.range.text = format(values["range"], 0, "km")
        ui.bar.isVisible = charge.primary != null
        ui.bar.progress = ((charge.primary ?: 0.0) * 10).roundToInt()
        readings.forEach { (metric, view) ->
            val number = values[metric.key]
            view.text = format(number, metric.decimals, metric.unit)
            view.setTextColor(getColor(if (number == null) R.color.battery_label else R.color.battery_text))
        }
    }
}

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
