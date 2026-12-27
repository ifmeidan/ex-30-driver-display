package com.ex30companion

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.SystemClock

/** System scans have no request ID. A fresh result can precede our own wake scan. */
internal class WifiScanObservation(private val context: Context, private val main: Handler) {
    private var target: String? = null
    private var finish: Runnable? = null

    fun watch(ssid: String, connectionSnapshot: () -> String) {
        // The result callback still feeds automatic reconnection while lookingForPi.
        if (!BuildConfig.WIFI_SCAN_DIAGNOSTICS) return
        cancel()
        target = ssid
        val deadline = Runnable {
            val outcome = if (target == null) "results updated" else "no updated results"
            WifiDebugLog.record(context, "30 s after scan · $outcome · ${connectionSnapshot()}")
            target = null
            finish = null
        }
        finish = deadline
        main.postDelayed(deadline, 30_000L)
    }

    fun cancel() {
        finish?.let { main.removeCallbacks(it) }
        finish = null
        target = null
    }

    @Suppress("DEPRECATION") // ScanResult.SSID also works on the EX30's Android 12L head unit.
    fun onResults(
        intent: Intent, ssid: String, secured: Boolean, sinceMs: Long,
        lookingForPi: Boolean, snapshot: String,
    ): PiAccessPoint? {
        if (target == null && !lookingForPi) return null
        if (!intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) {
            if (target != null) WifiDebugLog.record(context, "System scan · results unchanged, still waiting")
            return null
        }
        target = null
        if (BridgeSettings.ssid(context) != ssid || BridgeSettings.host(context) == null) {
            WifiDebugLog.record(context, "Scan results skipped · Pi profile changed")
            return null
        }
        var ap: PiAccessPoint? = null
        val outcome = try {
            if (!BridgeWifi.canReadSsid(context) || !BridgeWifi.locationEnabled(context)) {
                "location access unavailable"
            } else {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                val results = wifi.scanResults
                val matching = results.filter { it.SSID == ssid }
                val nowMs = SystemClock.elapsedRealtime()
                val seenUs = matching.maxOfOrNull { it.timestamp }
                if (lookingForPi) {
                    val entries = matching.map { PiAccessPoint(it.BSSID, it.capabilities, it.timestamp, it.level) }
                    ap = selectPiAccessPoint(entries, secured, nowMs, sinceMs)
                }
                val note = when {
                    ap != null -> " · matched ${ap.rssi} dBm"
                    lookingForPi && seenUs != null -> " · no fresh AP with usable address and matching security"
                    else -> ""
                }
                describeScan(results.size, seenUs, nowMs) + note
            }
        } catch (_: SecurityException) {
            "scan results access denied"
        } catch (error: RuntimeException) {
            "read failed · ${error.javaClass.simpleName}"
        }
        WifiDebugLog.record(context, "System scan · $outcome · $snapshot")
        return ap
    }
}

internal fun describeScan(count: Int, seenUs: Long?, nowMs: Long): String {
    if (count == 0) return "empty result list"
    val aps = if (count == 1) "1 AP" else "$count APs"
    return when {
        seenUs == null -> "$aps · Pi name absent"
        seenUs <= 0 || seenUs / 1_000L > nowMs -> "$aps · Pi name seen, age unknown"
        else -> "$aps · Pi name seen ${(nowMs - seenUs / 1_000L) / 1_000L} s ago"
    }
}
