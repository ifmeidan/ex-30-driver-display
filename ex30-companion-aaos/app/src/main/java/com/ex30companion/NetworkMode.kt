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

/** Schema 1 keeps bit 0 clear so older Pi displays also use AAOS for the main gauge. */
internal fun displayPreferenceBits(consumptionSource: String): Int =
    if (consumptionSource == "bms") 2 else 0
