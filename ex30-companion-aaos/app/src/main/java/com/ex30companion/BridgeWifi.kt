package com.ex30companion

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android owns auto-join. The bridge holds Wi-Fi and selects a route on the main thread. */
class BridgeWifi(private val context: Context, private val closeSocket: () -> Unit) {
    enum class Status {
        IDLE, WAKING, REQUESTING, AVAILABLE, RECEIVER_CONNECTED, UNAVAILABLE, PERMISSION_REQUIRED,
        WIFI_OFF, LOCATION_REQUIRED, LOCATION_OFF, SSID_HIDDEN
    }

    class Route internal constructor(
        val network: Network, val host: String,
        internal val startupAttempts: BridgeStartupAttempts,
    )

    private val currentRoute = MutableStateFlow<Route?>(null)
    val route = currentRoute.asStateFlow()
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val radio = context.applicationContext.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val wakeAttempt = Runnable { attemptWhileWaking() }
    private val finishAttempt = Runnable { if (!establishedThisWake) releaseHold() }
    private var startupAttempts: BridgeStartupAttempts? = null
    private var establishedThisWake = false
    private var observer: ConnectivityManager.NetworkCallback? = null
    private var hold: ConnectivityManager.NetworkCallback? = null
    private var observedRequest: NetworkRequest? = null
    private var awake = false

    private val settingsChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!awake || isInitialStickyBroadcast || state.value == Status.WAKING) return
            when (intent.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> when (
                    intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                ) {
                    WifiManager.WIFI_STATE_DISABLED -> refreshSettings()
                    WifiManager.WIFI_STATE_ENABLED -> if (state.value == Status.WIFI_OFF) refreshSettings()
                }
                LocationManager.MODE_CHANGED_ACTION -> if (BridgeSettings.ssid(context) != null) refreshSettings()
            }
        }
    }

    fun start(active: Boolean, userInitiated: Boolean) {
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION).apply {
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(context, settingsChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        setAwake(active, userInitiated)
    }

    fun setAwake(active: Boolean, userInitiated: Boolean = false) {
        main.removeCallbacks(wakeAttempt)
        main.removeCallbacks(finishAttempt)
        startupAttempts = null
        establishedThisWake = false
        release()
        awake = active
        if (!awake || BridgeSettings.host(context) == null) return
        scheduleAttempts(userInitiated)
    }

    private fun scheduleAttempts(userInitiated: Boolean = false): BridgeStartupAttempts {
        main.removeCallbacks(wakeAttempt)
        main.removeCallbacks(finishAttempt)
        establishedThisWake = false
        val attempts = BridgeStartupAttempts(SystemClock.uptimeMillis(), userInitiated)
        startupAttempts = attempts
        if (userInitiated) attemptWhileWaking() else {
            if (currentRoute.value == null) state.value = Status.WAKING
            main.postAtTime(wakeAttempt, attempts.firstAtMs)
        }
        return attempts
    }

    private fun refreshSettings() {
        val attempts = startupAttempts ?: return
        val restart = establishedThisWake || attempts.hasExpired(SystemClock.uptimeMillis())
        if (restart) {
            release()
            scheduleAttempts()
        } else {
            request()
        }
    }

    private fun attemptWhileWaking() {
        val attempts = startupAttempts ?: return
        val registered = observedRequest
        // Android is already trying to satisfy a live request. Do not replace it mid-join.
        if (registered == null || state.value == Status.UNAVAILABLE) request()
        else if (hold == null) holdWifi(registered)
        val next = attempts.nextAfter(SystemClock.uptimeMillis())
        if (next != null) main.postAtTime(wakeAttempt, next)
        // Give the last request time to finish. Only passive observation remains on failure.
        else main.postDelayed(finishAttempt, FINAL_ATTEMPT_GRACE_MS)
    }

    /** Called on the main thread once the Pi accepted the socket and its hello was written. */
    internal fun connected(route: Route) {
        if (currentRoute.value !== route) return
        establishedThisWake = true
        state.value = Status.RECEIVER_CONNECTED
        main.removeCallbacks(wakeAttempt)
        main.removeCallbacks(finishAttempt)
        if (hold == null) observedRequest?.let(::holdWifi)
    }

    internal fun disconnected(route: Route) {
        if (currentRoute.value === route) state.value = Status.AVAILABLE
    }

    internal fun socketLost(route: Route): BridgeStartupAttempts? =
        if (currentRoute.value === route) scheduleAttempts() else null

    fun stop() {
        context.unregisterReceiver(settingsChanges)
        setAwake(false)
    }

    private fun request() {
        release()
        if (startupAttempts == null) return
        val host = BridgeSettings.host(context) ?: return
        if (radio?.isWifiEnabled != true) {
            state.value = Status.WIFI_OFF
            return
        }
        val ssid = BridgeSettings.ssid(context)
        if (ssid != null && !canReadSsid(context)) {
            state.value = Status.LOCATION_REQUIRED
            return
        }
        if (ssid != null && !locationEnabled(context)) {
            state.value = Status.LOCATION_OFF
            return
        }

        val passwordProtected = ssid != null && BridgeSettings.hasPassphrase(context)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val flags = if (ssid == null) 0 else ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
        val cb = object : ConnectivityManager.NetworkCallback(flags) {
            private val matching = linkedSetOf<Network>()

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (observer !== this) return
                // The best-match callback can switch straight to a higher-ranked network
                // without an onLost for the previous one. Host-only follows that switch.
                if (ssid == null) matching.clear()
                val info = caps.transportInfo as? WifiInfo
                val reported = info?.ssid
                val matches = ssid == null || (info != null &&
                    matchesSavedWifi(ssid, passwordProtected, reported, info.currentSecurityType))
                if (matches) matching.add(network) else matching.remove(network)
                val hidden = ssid != null && (reported == null || reported == WifiManager.UNKNOWN_SSID)
                updateRoute(if (hidden) Status.SSID_HIDDEN else Status.REQUESTING)
            }

            override fun onLost(network: Network) {
                if (observer !== this) return
                matching.remove(network)
                updateRoute(Status.REQUESTING)
            }

            private fun updateRoute(waiting: Status) {
                if (currentRoute.value?.network in matching) return
                dropRoute()
                if (establishedThisWake) scheduleAttempts()
                val network = matching.firstOrNull()
                if (network == null) {
                    state.value = waiting
                    return
                }
                // The retail EX30 Android 12L needs a process-bound plain Socket.
                if (Build.VERSION.SDK_INT == 32 && !cm.bindProcessToNetwork(network)) {
                    state.value = Status.UNAVAILABLE
                    return
                }
                val attempts = startupAttempts ?: return
                val newWindow = if (attempts.hasExpired(SystemClock.uptimeMillis())) scheduleAttempts() else attempts
                currentRoute.value = Route(network, host, newWindow)
                state.value = Status.AVAILABLE
                Log.d(TAG, "Bridge Wi-Fi route available")
            }
        }
        state.value = Status.REQUESTING
        try {
            if (ssid == null) {
                cm.registerBestMatchingNetworkCallback(request, cb, main)
            } else {
                // The named Pi can be an unvalidated, non-default Wi-Fi network.
                cm.registerNetworkCallback(request, cb, main)
            }
            observer = cb
            observedRequest = request
            Log.d(TAG, "Watching for bridge Wi-Fi")
            holdWifi(request)
        } catch (_: SecurityException) {
            release()
            state.value = Status.PERMISSION_REQUIRED
        } catch (_: RuntimeException) {
            release()
            state.value = Status.UNAVAILABLE
        }
    }

    private fun holdWifi(request: NetworkRequest) {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onUnavailable() {
                if (hold === this) hold = null
            }
        }
        try {
            cm.requestNetwork(request, cb, main)
            hold = cb
        } catch (_: RuntimeException) {
            // Some OEMs allow only passive observation. Keep the listener through the retry window.
        }
    }

    private fun dropRoute() {
        if (currentRoute.value == null) return
        currentRoute.value = null
        closeSocket()
        if (Build.VERSION.SDK_INT == 32) cm.bindProcessToNetwork(null)
    }

    private fun release() {
        val registered = observer
        observer = null
        observedRequest = null
        dropRoute()
        registered?.let(::unregister)
        releaseHold()
        state.value = Status.IDLE
    }

    private fun releaseHold() {
        val cb = hold ?: return
        hold = null
        unregister(cb)
    }

    private fun unregister(callback: ConnectivityManager.NetworkCallback) {
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Android may already have released the request.
        }
    }

    companion object {
        private const val TAG = "BridgeWifi"
        private const val FINAL_ATTEMPT_GRACE_MS = 5_000L
        private val state = MutableStateFlow(Status.IDLE)
        val status = state.asStateFlow()

        fun canReadSsid(context: Context): Boolean =
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION).all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }

        fun locationEnabled(context: Context): Boolean =
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }
}

// WifiInfo quotes UTF-8 SSIDs. The unquoted unknown sentinel and redacted security types must fail closed.
internal fun matchesSavedWifi(ssid: String, passwordProtected: Boolean, reported: String?, securityType: Int): Boolean {
    if (reported != "\"$ssid\"") return false
    return if (passwordProtected) {
        securityType == WifiInfo.SECURITY_TYPE_PSK || securityType == WifiInfo.SECURITY_TYPE_SAE
    } else {
        securityType == WifiInfo.SECURITY_TYPE_OPEN || securityType == WifiInfo.SECURITY_TYPE_OWE
    }
}
