package com.ex30companion

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.drivingstate.CarUxRestrictionsManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Current device readings only. Each template keeps its row count and titles across refreshes. */
internal class BatteryScreen(context: CarContext, private val section: Section? = null) : Screen(context) {
    enum class Section(val title: Int, val metrics: List<BatteryMetric>) {
        ENERGY(R.string.energy_group, BatteryMetric.local),
        PACK(R.string.battery_pack, BatteryMetric.pack),
        CELLS(R.string.battery_cells, BatteryMetric.cells),
    }
    private var permitted = false
    private var blocked = false

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var car: Car? = null
                var manager: CarUxRestrictionsManager? = null
                try {
                    // The host renders templates on a virtual display. Ask the vehicle
                    // for the restrictions of the physical AAOS user display.
                    val service = runCatching { Car.createCar(carContext.applicationContext) }.getOrNull()
                    car = service
                    manager = runCatching { service?.getCarManager(Car.CAR_UX_RESTRICTION_SERVICE)
                        as? CarUxRestrictionsManager }.getOrNull()
                    val allowed = runCatching {
                        manager?.registerListener { rules ->
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                rules.isRequiresDistractionOptimization) closeForMotion()
                        }
                        manager?.currentCarUxRestrictions?.isRequiresDistractionOptimization == false
                    }.getOrDefault(false)
                    if (!allowed || blocked || !inPark()) {
                        closeForMotion()
                        return@repeatOnLifecycle
                    }
                    permitted = true
                    invalidate()
                    launch {
                        VehicleStateRepository.state.map(BatteryDisplay::inPark).distinctUntilChanged().collect {
                            if (!it) closeForMotion()
                        }
                    }
                    while (isActive && !blocked) {
                        delay(2_000)
                        invalidate()
                    }
                } finally {
                    permitted = false
                    runCatching { manager?.unregisterListener() }
                    runCatching { car?.disconnect() }
                }
            }
        }
    }

    private fun closeForMotion() {
        permitted = false
        if (blocked) return
        blocked = true
        invalidate()
        if (screenManager.top === this) screenManager.popToRoot()
    }

    private fun inPark() = BatteryDisplay.inPark(VehicleStateRepository.state.value)

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        if (blocked || !inPark()) {
            return MessageTemplate.Builder(carContext.getString(R.string.battery_parked))
                .setHeaderAction(Action.BACK).build()
        }
        val title = carContext.getString(section?.title ?: R.string.battery_title)
        val result = ListTemplate.Builder().setHeaderAction(Action.BACK).setTitle(title)
        if (!permitted) return result.setLoading(true).build()
        val snapshot = BatteryFeed.current()
        val values = BatteryDisplay.read(VehicleStateRepository.state.value, snapshot?.fields.orEmpty())
        val charge = BatteryDisplay.charge(values, BridgeSettings.socSource(carContext))
        val locale = carContext.resources.configuration.locales[0]
        fun number(value: Double?, digits: Int, unit: String): String {
            val formatted = value?.let { String.format(locale, "%.${digits}f", it) } ?: return "—"
            return when (unit) {
                "" -> formatted
                "%" -> if (locale.language == "tr") "%$formatted" else "$formatted%"
                else -> "$formatted $unit"
            }
        }
        fun item(metric: BatteryMetric) = carContext.getString(metric.label) + " " +
            number(values[metric.key], metric.decimals, metric.unit)
        val rows = ItemList.Builder()
        if (section == null) {
            val status = if (snapshot == null || snapshot.fields.isEmpty()) carContext.getString(BatteryFeed.waitingLabel())
                else carContext.getString(R.string.battery_received, snapshot.source, snapshot.ageMs / 1000)
            val primary = if (charge.useBms) "BMS" else "AAOS"
            val secondary = if (charge.useBms) "AAOS" else "BMS"
            val percent = number(charge.primary, if (charge.useBms) 2 else 0, "%")
            val other = number(charge.secondary, if (charge.useBms) 0 else 2, "%")
            rows.addItem(Row.Builder().setTitle(carContext.getString(R.string.link_readings)).addText(status).build())
            for (group in Section.entries) {
                val text = when (group) {
                    Section.ENERGY -> "$primary $percent   ·   $secondary $other   ·   " + number(values["range"], 0, "km")
                    Section.PACK -> listOf("volts" to "V", "amps" to "A", "kw" to "kW")
                        .joinToString("   ·   ") { (key, unit) -> number(values[key], 2, unit) }
                    Section.CELLS -> item(group.metrics[2]) + "   ·   " + item(group.metrics[6])
                }
                rows.addItem(Row.Builder().setTitle(carContext.getString(group.title)).addText(text)
                    .setOnClickListener(ParkedOnlyOnClickListener.create {
                        if (permitted && inPark()) screenManager.push(BatteryScreen(carContext, group))
                    }).build())
            }
        } else {
            for ((one, two) in section.metrics.chunked(2)) {
                rows.addItem(Row.Builder().setTitle(carContext.getString(one.label))
                    .addText(number(values[one.key], one.decimals, one.unit) + "   ·   " + item(two)).build())
            }
            if (section == Section.PACK || section == Section.ENERGY) {
                rows.addItem(Row.Builder().setTitle(carContext.getString(R.string.power_flow))
                    .addText(carContext.getString(R.string.battery_polarity)).build())
            }
        }
        return result.setSingleList(rows.build()).build()
    }
}
