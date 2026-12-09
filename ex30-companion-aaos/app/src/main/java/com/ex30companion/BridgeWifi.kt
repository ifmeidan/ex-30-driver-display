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
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android owns auto-join. All route, request and socket status changes run on the main thread. */
class BridgeWifi(private val context: Context, private val closeSocket: () -> Unit) {
    enum class Status {
        IDLE, REQUESTING, AVAILABLE, RECEIVER_CONNECTED, UNAVAILABLE, PERMISSION_REQUIRED,
        WIFI_OFF, LOCATION_REQUIRED, LOCATION_OFF, SSID_HIDDEN
    }

    class Route internal constructor(val network: Network, val host: String)
    private data class Profile(val host: String, val ssid: String?, val secured: Boolean)

    private val currentRoute = MutableStateFlow<Route?>(null)
    val route = currentRoute.asStateFlow()
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val radio = context.applicationContext.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val wifiRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    private val wakeScan = WakeScanTimer(
        schedule = { task, delay -> main.postDelayed(task, delay) },
        remove = { task -> main.removeCallbacks(task) },
        onDue = ::scanForPiIfNeeded,
    )
    private var observer: WifiObserver? = null
    private var hold: ConnectivityManager.NetworkCallback? = null
    private val retryMonitor = Runnable { refresh() }

    private val settingsChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (wakeScan.awake && !isInitialStickyBroadcast) refresh()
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
        wakeScan.setAwake(active)
        refresh(userInitiated)
    }

    fun stop() {
        context.unregisterReceiver(settingsChanges)
        setAwake(false)
    }

    @Suppress("DEPRECATION") // Best-effort Wi-Fi discovery on AAOS when the saved Pi is still missing.
    private fun scanForPiIfNeeded() {
        val ssid = BridgeSettings.ssid(context) ?: return
        if (BridgeSettings.host(context) == null || observer?.isJoinedTo(ssid) == true) return
        val wifi = radio ?: return
        try {
            if (wifi.isWifiEnabled && canReadSsid(context) && locationEnabled(context)) {
                wifi.startScan()
            }
        } catch (_: RuntimeException) {
            // AAOS can reject a scan. Keep observing normal auto-join in either case.
        }
    }

    private fun refresh(userInitiated: Boolean = false) {
        main.removeCallbacks(retryMonitor)
        val host = if (wakeScan.awake) BridgeSettings.host(context) else null
        if (host == null) {
            release()
            state.value = Status.IDLE
            return
        }
        val ssid = BridgeSettings.ssid(context)
        val waiting = when {
            radio?.isWifiEnabled != true -> Status.WIFI_OFF
            ssid != null && !canReadSsid(context) -> Status.LOCATION_REQUIRED
            ssid != null && !locationEnabled(context) -> Status.LOCATION_OFF
            else -> null
        }
        if (waiting != null) {
            release()
            state.value = waiting
            // Permission can be granted in Android settings without a Wi-Fi or location-mode broadcast.
            if (waiting == Status.LOCATION_REQUIRED) scheduleMonitorRetry()
            return
        }
        val profile = Profile(host, ssid, ssid != null && BridgeSettings.hasPassphrase(context))
        val existing = observer
        if (existing?.profile == profile) {
            // Repeated service starts and settings broadcasts preserve a healthy session.
            if (userInitiated && state.value != Status.RECEIVER_CONNECTED) {
                dropRoute()
            }
            holdWifi()
            existing.updateRoute()
            return
        }

        release()
        val callback = WifiObserver(profile)
        try {
            if (ssid == null) {
                cm.registerBestMatchingNetworkCallback(wifiRequest, callback, main)
            } else {
                // A named Pi can be an unvalidated, non-default Wi-Fi network.
                cm.registerNetworkCallback(wifiRequest, callback, main)
            }
            observer = callback
            state.value = Status.REQUESTING
            holdWifi()
        } catch (_: SecurityException) {
            state.value = Status.PERMISSION_REQUIRED
            scheduleMonitorRetry()
        } catch (_: RuntimeException) {
            state.value = Status.UNAVAILABLE
            scheduleMonitorRetry()
        }
    }

    private inner class WifiObserver(val profile: Profile) : ConnectivityManager.NetworkCallback(
        if (profile.ssid == null) 0 else ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
    ) {
        private val candidates = WifiRouteCandidates<Network>(bestOnly = profile.ssid == null)

        fun isJoinedTo(ssid: String) = profile.ssid == ssid && candidates.hasMatchingNetwork()

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (observer !== this) return
            val ssid = profile.ssid
            val info = caps.transportInfo as? WifiInfo
            val reported = info?.ssid
            val status = when {
                ssid == null -> Status.AVAILABLE
                info == null || reported == null || reported == WifiManager.UNKNOWN_SSID -> Status.SSID_HIDDEN
                matchesSavedWifi(ssid, profile.secured, reported, info.currentSecurityType) -> Status.AVAILABLE
                else -> Status.REQUESTING
            }
            candidates.observed(network, status)
            updateRoute()
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (observer !== this) return
            candidates.blocked(network, blocked)
            updateRoute()
        }

        override fun onLost(network: Network) {
            if (observer !== this) return
            candidates.lost(network)
            updateRoute()
        }

        fun updateRoute() {
            val current = currentRoute.value?.network
            val network = candidates.select(current)
            if (network != null && network == current) return
            dropRoute()
            if (network == null) {
                state.value = candidates.waitingStatus()
                return
            }
            // The retail EX30 Android 12L needs a process-bound plain Socket.
            if (!bindRetailWifi(network)) {
                state.value = Status.UNAVAILABLE
                scheduleMonitorRetry()
                return
            }
            joinedProfile = profile
            state.value = Status.AVAILABLE
            currentRoute.value = Route(network, profile.host)
            Log.d(TAG, "Bridge Wi-Fi route available")
        }
    }

    // Keep one silent request while awake. The independent observer also works on OEMs that reject it.
    private fun holdWifi() {
        if (hold != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onUnavailable() {
                if (hold !== this) return
                hold = null
                scheduleMonitorRetry()
            }
        }
        try {
            cm.requestNetwork(wifiRequest, cb, main)
            hold = cb
        } catch (_: SecurityException) {
            Log.d(TAG, "Active Wi-Fi request unavailable, observing joined networks")
        } catch (_: RuntimeException) {
            scheduleMonitorRetry()
        }
    }

    private fun scheduleMonitorRetry() {
        main.removeCallbacks(retryMonitor)
        main.postDelayed(retryMonitor, MONITOR_RETRY_MS)
    }

    /** Called after TCP connect and a successful hello write on this exact route. */
    internal fun connected(route: Route) {
        if (currentRoute.value !== route) return
        state.value = Status.RECEIVER_CONNECTED
    }

    internal fun disconnected(route: Route) {
        if (currentRoute.value !== route || state.value != Status.RECEIVER_CONNECTED) return
        state.value = Status.AVAILABLE
    }

    private fun dropRoute() {
        if (currentRoute.value == null) return
        joinedProfile = null
        currentRoute.value = null
        closeSocket()
        bindRetailWifi(null)
    }

    private fun bindRetailWifi(network: Network?): Boolean {
        if (Build.VERSION.SDK_INT != 32) return true
        return try {
            cm.bindProcessToNetwork(network)
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun release() {
        val previous = observer
        observer = null
        previous?.let(::unregister)
        dropRoute()
        val request = hold
        hold = null
        request?.let(::unregister)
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
        private const val MONITOR_RETRY_MS = 30_000L
        private val state = MutableStateFlow(Status.IDLE)
        val status = state.asStateFlow()
        private var joinedProfile: Profile? = null

        /** Main-thread snapshot for the foreground join flow, including a non-default Pi Wi-Fi. */
        fun hasJoinedProfile(ssid: String?, passwordProtected: Boolean): Boolean {
            val joined = joinedProfile ?: return false
            return ssid == null || (ssid == joined.ssid && passwordProtected == joined.secured)
        }

        fun canReadSsid(context: Context): Boolean =
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION).all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }

        fun locationEnabled(context: Context): Boolean =
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }
}

/** Keep a verified usable route until it is lost, blocked or no longer matches the profile. */
internal class WifiRouteCandidates<T : Any>(private val bestOnly: Boolean) {
    private val profiles = linkedMapOf<T, BridgeWifi.Status>()
    private val unblocked = mutableSetOf<T>()

    fun observed(network: T, status: BridgeWifi.Status) {
        // Host-only follows Android's best Wi-Fi. Its callback can switch without onLost for the old network.
        if (bestOnly && network !in profiles) {
            profiles.clear()
            unblocked.clear()
        }
        profiles[network] = status
    }

    fun blocked(network: T, blocked: Boolean) {
        if (network !in profiles) return
        if (blocked) unblocked.remove(network) else unblocked.add(network)
    }

    fun lost(network: T) {
        profiles.remove(network)
        unblocked.remove(network)
    }

    fun select(current: T?): T? {
        fun usable(network: T) = profiles[network] == BridgeWifi.Status.AVAILABLE && network in unblocked
        return current?.takeIf(::usable) ?: profiles.keys.firstOrNull(::usable)
    }

    fun hasMatchingNetwork() = BridgeWifi.Status.AVAILABLE in profiles.values

    fun waitingStatus(): BridgeWifi.Status =
        if (BridgeWifi.Status.SSID_HIDDEN in profiles.values) BridgeWifi.Status.SSID_HIDDEN else BridgeWifi.Status.REQUESTING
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
