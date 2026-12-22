package com.ex30companion

import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream

data class BatterySnapshot(val source: String, val fields: Map<String, String>, val ageMs: Long)

/** A full snapshot replaces the old one. No cross-link or cross-session field merging. */
internal class BatteryCache(private val now: () -> Long) {
    private data class Entry(val at: Long, val data: Map<String, String>)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized fun replace(source: String, data: Map<String, String>) {
        entries[source] = Entry(now(), data)
    }
    @Synchronized fun clear(source: String) { entries.remove(source) }
    @Synchronized fun current(): BatterySnapshot? {
        val time = now()
        // Prefer the authenticated link for the dashboard. TCP remains the fast driving link.
        for (link in listOf("BLE", "Wi-Fi")) {
            val sample = entries[link] ?: continue
            val age = time - sample.at
            if (age in 0..4500) return BatterySnapshot(link, sample.data, age)
        }
        return null
    }
}

object BatteryFeed {
    private val cache = BatteryCache { SystemClock.elapsedRealtime() }
    fun current() = cache.current()
    fun clearWifi() = cache.clear("Wi-Fi")
    fun clearBle() = cache.clear("BLE")
    fun wifi(frame: String) {
        try {
            val json = JSONObject(frame)
            if (json.optString("type") == "battery" && json.optInt("v") == 1) {
                cache.replace("Wi-Fi", parse(json.getJSONObject("fields")))
            }
        } catch (_: org.json.JSONException) { /* drop malformed or unrelated lines */ }
    }
    fun ble(frame: String) = cache.replace("BLE", parse(JSONObject(frame)))

    private val did = Regex("[0-9A-F]{4}")
    private val hex = Regex("[0-9A-Fa-f]{2,24}")
    private val ranges = mapOf(
        "avg_c" to -50.0..150.0, "max_c" to -50.0..150.0, "sensor" to 0.0..254.0,
        "soh" to 0.0..110.0, "aux_v" to 5.0..20.0, "amps" to -1600.0..1600.0,
        "volts" to 100.0..600.0, "bms_soc" to 0.0..100.0, "kw" to -600.0..600.0,
        "cell_hi" to 1.5..5.0, "cell_lo" to 1.5..5.0, "hi_id" to 0.0..254.0,
        "lo_id" to 0.0..254.0, "delta_mv" to 0.0..3500.0, "coolant_c" to -50.0..150.0,
    )
    internal fun parse(obj: JSONObject): Map<String, String> = buildMap {
        for (name in obj.keys()) {
            val value = obj.opt(name)
            val range = ranges[name]
            if (range != null && value is Number && value.toDouble() in range) {
                put(name, value.toString())
            } else if (did.matches(name) && value is String && hex.matches(value) && value.length % 2 == 0) {
                put(name, value.uppercase())
            }
        }
    }
}

/** Bound input even when a peer never sends a newline. */
internal class BatteryFrames(private val emit: (String) -> Unit) {
    private val line = ByteArrayOutputStream()
    private var dropping = false
    fun accept(bytes: ByteArray, size: Int = bytes.size) {
        for (i in 0 until size) {
            val b = bytes[i].toInt()
            if (b == 10) {
                if (!dropping && line.size() > 0) emit(line.toString("UTF-8"))
                dropping = false
                line.reset()
            } else if (line.size() >= 2048) dropping = true
            else if (!dropping) line.write(b)
        }
    }
}
