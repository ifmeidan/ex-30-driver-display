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
    private const val MAX_EVENTS = 160
    private val timestamp = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss.SSS", Locale.ROOT)
    private var awakeSince: Long? = null

    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.createDeviceProtectedStorageContext()
            .getSharedPreferences("internal_wifi_diagnostics", Context.MODE_PRIVATE)

    @Synchronized
    fun wake(context: Context) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        awakeSince = SystemClock.elapsedRealtime()
        record(context, "Bridge awake · scan check at +30 s")
    }

    @Synchronized
    fun sleep(context: Context) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        record(context, "Bridge asleep · pending timers cleared")
        awakeSince = null
    }

    @Synchronized
    fun record(context: Context, message: String) {
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        val prefs = preferences(context)
        val previous = prefs.getString(HISTORY, "").orEmpty()
        val offset = awakeSince?.let { "  +${(SystemClock.elapsedRealtime() - it) / 1_000}s" }.orEmpty()
        val entry = "${LocalDateTime.now().format(timestamp)}$offset  $message"
        val recent = previous.lineSequence().filter { it.isNotEmpty() }.take(MAX_EVENTS - 1)
        prefs.edit { putString(HISTORY, (sequenceOf(entry) + recent).joinToString("\n")) }
    }

    fun show(context: Context): AlertDialog {
        val prefs = preferences(context)
        fun timeline(): String {
            val history = prefs.getString(HISTORY, "").orEmpty()
            if (history.isEmpty()) return context.getString(R.string.wifi_diagnostics_empty)
            return context.getString(R.string.wifi_diagnostics_order, BuildConfig.VERSION_CODE) +
                "\n\n" + history.replace("\n", "\n\n")
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.wifi_diagnostics_title)
            .apply {
                if (BridgeSettings.host(context) != null &&
                    BridgeSettings.network(context).needsWifi(BridgeSettings.navEnabled(context))) {
                    setNeutralButton(R.string.wifi_diagnostics_retry) { _, _ ->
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
