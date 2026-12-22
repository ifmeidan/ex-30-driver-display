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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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

/** A parked, read-only view. Never publishes examples to the repository or the bridge. */
class BatteryActivity : AppCompatActivity() {
    private lateinit var ui: ActivityBatteryBinding
    private val handler = Handler(Looper.getMainLooper())
    private var car: Car? = null
    private var restrictions: CarUxRestrictionsManager? = null
    private var demo = false
    private var test = false
    private val readings = mutableListOf<Pair<BatteryMetric, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityBatteryBinding.inflate(layoutInflater)
        ui.root.visibility = View.INVISIBLE
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ui.back.setOnClickListener { finish() }
        ui.liveTab.setOnClickListener { selectTab(false) }
        ui.testTab.setOnClickListener { selectTab(true) }
        ui.bluetooth.setOnClickListener { BleSetup.show(this) }
        ui.demo.setOnClickListener {
            demo = !demo
            selectTab(test)
        }
        buildGrid(ui.aaosValues, BatteryMetric.local)
        buildGrid(ui.obdValues, BatteryMetric.confirmed)
        buildGrid(ui.testValues, BatteryMetric.comparison)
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
                selectTab(test)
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
        demo = false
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

    private fun selectTab(showTest: Boolean) {
        test = showTest
        ui.liveTab.setText(if (demo) R.string.battery_sample else R.string.battery_live)
        ui.liveTab.isSelected = !test
        ui.testTab.isSelected = test
        ui.liveTab.setTextColor(getColor(if (test) R.color.battery_label else R.color.battery_accent))
        ui.testTab.setTextColor(getColor(if (test) R.color.battery_warning else R.color.battery_label))
        ui.energy.isVisible = !test
        ui.pack.isVisible = !test
        ui.candidates.isVisible = test
        ui.hex.isVisible = test
        ui.demo.setText(if (demo) R.string.battery_demo_end else R.string.battery_demo)
        ui.demoNotice.isVisible = demo
        ui.status.isVisible = !demo
        ui.grant.isVisible = !demo && !test &&
            checkSelfPermission(Car.PERMISSION_ENERGY) != PackageManager.PERMISSION_GRANTED
        ui.bluetooth.isEnabled = !demo
        ui.bluetooth.alpha = if (demo) 0.4f else 1f
        ui.scroll.scrollTo(0, 0)
        render()
    }

    private fun render() {
        val snapshot = if (demo) null else BatteryFeed.current()
        val values = if (demo) {
            BatteryDisplay.example
        } else {
            val link = if (snapshot == null || snapshot.fields.isEmpty()) getString(R.string.battery_offline) else
                getString(R.string.battery_received, snapshot.source, snapshot.ageMs / 1000L)
            ui.status.text = getString(R.string.battery_links, BleSetup.status(this), link)
            BatteryDisplay.read(VehicleStateRepository.state.value, snapshot?.fields.orEmpty())
        }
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
        val percent = BatteryDisplay.percent(values)
        ui.soc.text = format(percent, 1, "%")
        ui.range.text = format(values["range"], 0, "km")
        ui.bar.isVisible = percent != null
        ui.bar.progress = ((percent ?: 0.0) * 10).roundToInt()
        readings.forEach { (metric, view) ->
            val number = if (metric.key == "percent") percent else values[metric.key]
            view.text = format(number, metric.decimals, metric.unit)
            view.setTextColor(getColor(if (number == null) R.color.battery_label else R.color.battery_text))
        }
        ui.hexValues.text = when {
            !test -> ""
            demo -> BatteryDisplay.hex(BatteryDisplay.rawExample)
            else -> BatteryDisplay.hex(snapshot?.fields.orEmpty()).ifEmpty { getString(R.string.battery_no_raw) }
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
        val confirmed = listOf(
            BatteryMetric("avg_c", R.string.battery_avg, "°C"),
            BatteryMetric("max_c", R.string.battery_max, "°C"),
            BatteryMetric("sensor", R.string.battery_sensor, "", 0),
            BatteryMetric("soh", R.string.battery_soh, "%"),
            BatteryMetric("aux_v", R.string.battery_aux, "V", 2),
            BatteryMetric("amps", R.string.battery_amps, "A"),
        )
        val candidates = listOf(
            BatteryMetric("volts", R.string.battery_volts, "V", 2),
            BatteryMetric("bms_soc", R.string.battery_bms, "%", 2),
            BatteryMetric("kw", R.string.battery_kw, "kW", 2),
            BatteryMetric("cell_hi", R.string.battery_high, "V", 3),
            BatteryMetric("cell_lo", R.string.battery_low, "V", 3),
            BatteryMetric("delta_mv", R.string.battery_delta, "mV", 0),
            BatteryMetric("hi_id", R.string.battery_hid, "", 0),
            BatteryMetric("lo_id", R.string.battery_lid, "", 0),
            BatteryMetric("coolant_c", R.string.battery_coolant, "°C"),
        )
        // Compare V × A with AAOS power and BMS SoC with the local energy estimate.
        // Keep reference fields outside the list of values accepted from the Pi.
        val comparison = candidates.take(3) + listOf(
            BatteryMetric("amps", R.string.battery_amps, "A"),
            BatteryMetric("percent", R.string.battery_aaos_soc, "%", 2),
            BatteryMetric("power", R.string.battery_aaos_kw, "kW", 2),
        ) + candidates.drop(3)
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
        for (item in BatteryMetric.confirmed + BatteryMetric.candidates) {
            val raw = obd[item.key]?.toDoubleOrNull() ?: continue
            if (raw.isFinite()) put(item.key, raw)
        }
    }

    fun percent(values: Map<String, Double>): Double? {
        val remaining = values["remain"] ?: return null
        val capacity = values["usable"]?.takeIf { it > 0 } ?: values["nominal"]?.takeIf { it > 0 } ?: return null
        return (remaining / capacity * 100).coerceIn(0.0, 100.0)
    }

    private val did = Regex("[0-9A-Fa-f]{4}")
    private val bytes = Regex("(?:[0-9A-Fa-f]{2}){1,12}")
    fun hex(fields: Map<String, String>) = fields.entries.filter { (k, v) ->
        did.matches(k) && bytes.matches(v)
    }.sortedBy { it.key }.joinToString("\n") { (key, value) -> "$key   ${value.chunked(2).joinToString(" ")}" }

    val example = mapOf(
        "remain" to 41.024, "usable" to 64.1, "nominal" to 66.0, "target" to 90.0,
        "range" to 229.0, "limit" to 32.0, "power" to -18.86,
        "avg_c" to 25.0, "max_c" to 27.0, "sensor" to 12.0, "soh" to 98.0,
        "aux_v" to 13.72, "amps" to -49.5, "volts" to 381.0, "bms_soc" to 62.4,
        "kw" to -18.86, "cell_hi" to 3.904, "cell_lo" to 3.891, "delta_mv" to 13.0,
        "hi_id" to 28.0, "lo_id" to 42.0, "coolant_c" to 22.0,
    )
    val rawExample = mapOf(
        "4801" to "79E0", "4802" to "3E11", "4803" to "94D4",
        "4907" to "1C0F40", "4908" to "2A0F33", "4804" to "48",
    )
}
