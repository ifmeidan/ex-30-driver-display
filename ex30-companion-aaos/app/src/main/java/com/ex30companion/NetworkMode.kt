package com.ex30companion

/** Vehicle telemetry and the battery return channel follow the same user choice. */
enum class NetworkMode(val wireName: String) {
    WIFI("wifi"), BLE("ble"), BOTH("both");

    val usesBle: Boolean get() = this != WIFI
    val wifiTelemetry: Boolean get() = this != BLE

    // Google Maps still requires the separate Wi-Fi opt-in even in BLE mode.
    fun needsWifi(navigationEnabled: Boolean) = wifiTelemetry || navigationEnabled

    companion object {
        fun saved(value: String?, hasKey: Boolean, legacyOnly: Boolean): NetworkMode {
            // Before 1.0.15, the presence of a Pi key enabled both links unless BLE-only was checked.
            if (value == null && hasKey) return if (legacyOnly) BLE else BOTH
            return entries.firstOrNull { it.wireName == value } ?: WIFI
        }
    }
}

/** The same two bits are used in a TCP hello/state and in the optional last BLE field. */
internal fun displayPreferenceBits(socSource: String, consumptionSource: String): Int =
    (if (socSource == "bms") 1 else 0) or (if (consumptionSource == "bms") 2 else 0)
