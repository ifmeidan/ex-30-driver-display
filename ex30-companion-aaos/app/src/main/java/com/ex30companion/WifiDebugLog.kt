package com.ex30companion

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Local Wi-Fi diagnostics. Callers supply status text without network identifiers. */
internal object WifiDebugLog {
    private const val HISTORY = "recent_events"
    private const val MAX_EVENTS = 240
    private val timestamp = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss.SSS", Locale.ROOT)
    private val times = WakeMeasurements()

    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.createDeviceProtectedStorageContext()
            .getSharedPreferences("internal_wifi_diagnostics", Context.MODE_PRIVATE)

    @Synchronized
    fun wake(context: Context) {
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS && times.wake(SystemClock.elapsedRealtime())) {
            record(context, "Bridge awake · measuring first Wi-Fi TCP and BLE data")
        }
    }

    @Synchronized
    fun sleep(context: Context) {
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS && times.awake) {
            record(context, "Bridge inactive · connection timers stopped")
            times.sleep()
        }
    }

    @Synchronized
    fun bleConnected(context: Context) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        times.ble(SystemClock.elapsedRealtime())?.let { record(context, "BLE first data after wake · $it ms") }
    }

    @Synchronized
    fun tcpConnected(context: Context) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        val first = times.tcp(SystemClock.elapsedRealtime())
        val suffix = first?.let { " · first after wake $it ms" }.orEmpty()
        record(context, "Pi TCP connected and hello sent$suffix")
    }

    @Synchronized
    private fun summary(context: Context): String {
        fun display(ms: Long?) = ms?.let { "$it ms" } ?: "—"
        return context.getString(R.string.diagnostics_times, display(times.tcpMs), display(times.bleMs))
    }

    @Synchronized
    fun record(context: Context, message: String) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        val prefs = preferences(context)
        val previous = prefs.getString(HISTORY, "").orEmpty()
        val offset = times.elapsed(SystemClock.elapsedRealtime())?.let { "  +${it / 1_000}s" }.orEmpty()
        val entry = "${LocalDateTime.now().format(timestamp)}$offset  $message"
        val recent = previous.lineSequence().filter { it.isNotEmpty() }.take(MAX_EVENTS - 1)
        prefs.edit { putString(HISTORY, (sequenceOf(entry) + recent).joinToString("\n")) }
    }

    fun show(context: Context): AlertDialog {
        val prefs = preferences(context)
        val capture = VehicleStateRepository.distanceCheck
        val check = capture.result()
        fun timeline(): String {
            val history = prefs.getString(HISTORY, "").orEmpty()
            if (history.isEmpty()) return context.getString(R.string.wifi_diagnostics_empty)
            return context.getString(R.string.wifi_diagnostics_order, BuildConfig.VERSION_CODE) +
                "\n" + summary(context) +
                (if (check != null) "\n" + context.getString(if (check.stopped) R.string.distance_done
                    else R.string.distance_running) else "") + "\n\n" + history.replace("\n", "\n\n")
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.wifi_diagnostics_title)
            .setNegativeButton(R.string.distance_check) { _, _ ->
                val details = capture.result()
                val data = if (details == null) "" else context.getString(
                    R.string.distance_stats, details.count, details.metres, details.gaps, details.longestMs
                ) + "\n\n"
                AlertDialog.Builder(context)
                    .setTitle(R.string.distance_check)
                    .setMessage(data + context.getString(R.string.distance_check_scope))
                    .setPositiveButton(if (check == null) R.string.distance_start else R.string.distance_clear) { _, _ ->
                        if (check == null) capture.begin() else capture.clear()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .apply {
                if (BridgeSettings.host(context) != null &&
                    BridgeSettings.network(context).needsWifi(BridgeSettings.navEnabled(context))) {
                    setNeutralButton(R.string.wifi_diagnostics_retry) { _, _ ->
                        record(context, "Diagnostics · manual status refresh · no device picker")
                        BridgeService.connect(context)
                    }
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .create()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == HISTORY) dialog.setMessage(timeline())
        }
        dialog.setOnDismissListener { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        dialog.setMessage(timeline())
        dialog.show()
        return dialog
    }
}

/** The common start is service startup or an actual sleep-to-awake transition.
 * Changing transport preferences or opening Settings must not reset either time. */
internal class WakeMeasurements {
    private var start: Long? = null
    val awake get() = start != null
    var tcpMs: Long? = null
        private set
    var bleMs: Long? = null
        private set

    fun wake(now: Long): Boolean {
        if (awake) return false
        start = now
        tcpMs = null
        bleMs = null
        return true
    }

    fun sleep() { start = null }
    fun elapsed(now: Long) = start?.let { now - it }
    fun tcp(now: Long): Long? = if (tcpMs != null) null else elapsed(now)?.also { tcpMs = it }
    fun ble(now: Long): Long? = if (bleMs != null) null else elapsed(now)?.also { bleMs = it }
}
