package com.ex30companion

import android.Manifest
import android.app.ActivityManager
import android.car.VehiclePropertyIds
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.GeneralSecurityException

/** Keep auto-join available alongside one saved-network request. All network changes are serialized on main. */
class BridgeWifi(private val context: Context, private val closeSocket: () -> Unit) {
    enum class Status {
        IDLE, REQUESTING, AVAILABLE, RECEIVER_CONNECTED, UNAVAILABLE, PERMISSION_REQUIRED,
        WIFI_OFF, LOCATION_REQUIRED, LOCATION_OFF, SSID_HIDDEN
    }

    class Route internal constructor(val network: Network, val host: String)
    private data class Profile(val host: String, val ssid: String?, val secured: Boolean, val revision: Long)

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
    private var awakeSince: Long? = null
    private var missingSince = 0L
    private var firstProfileInWake = true
    private var recovery: PiReconnect? = null
    private var exact: PiRequest? = null
    private var stopFailureMonitor: (() -> Unit)? = null
    private var deferredForPark = false
    private var approvedAp: String? = null
    private var profileRevision = BridgeSettings.profileRevision
    private var hold: ConnectivityManager.NetworkCallback? = null
    private val retryMonitor = Runnable { refresh() }
    private val scans = if (BuildConfig.WIFI_TARGETED_RECONNECT || BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
        WifiScanObservation(context, main)
    } else null

    private fun log(message: String) = WifiDebugLog.record(context, message)

    private fun connectionSnapshot(): String {
        val request = when {
            exact != null -> "exact Pi request held"
            hold != null -> "general Wi-Fi request held"
            else -> "no active request"
        }
        return "$request · ${state.value}"
    }

    private val settingsChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (awakeSince == null || isInitialStickyBroadcast) return
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                onParkChanged(inPark(VehicleStateRepository.state.value))
                return
            }
            if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                val profile = observer?.profile ?: return
                val ssid = profile.ssid ?: return
                val ap = scans?.onResults(
                    intent, ssid, profile.secured, missingSince,
                    recovery?.lookingForPi == true, connectionSnapshot(),
                )
                if (ap != null) recovery?.found(ap)
                return
            }
            log(if (intent.action == WifiManager.WIFI_STATE_CHANGED_ACTION) "Wi-Fi state changed" else "Location mode changed")
            refresh()
        }
    }

    fun start(active: Boolean, userInitiated: Boolean) {
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION).apply {
            addAction(LocationManager.MODE_CHANGED_ACTION)
            if (scans != null) addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            if (BuildConfig.WIFI_TARGETED_RECONNECT) addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, settingsChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (!active) log("Bridge started asleep · no scan scheduled")
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
            stopFailureMonitor = watchWifiFailures(context, radio) { log("Pi connection failure · $it") }
        }
        setAwake(active, userInitiated)
    }

    fun setAwake(active: Boolean, userInitiated: Boolean = false) {
        if (active != (awakeSince != null)) {
            firstProfileInWake = true
            awakeSince = if (active) SystemClock.elapsedRealtime() else null
        }
        if (userInitiated) {
            log("Setup requested a connection refresh")
        }
        if (!BuildConfig.WIFI_TARGETED_RECONNECT) wakeScan.setAwake(active)
        refresh(userInitiated)
    }

    fun stop() {
        stopFailureMonitor?.invoke()
        stopFailureMonitor = null
        context.unregisterReceiver(settingsChanges)
        setAwake(false)
    }

    @Suppress("DEPRECATION") // Best-effort Wi-Fi discovery on AAOS when the saved Pi is still missing.
    private fun scanForPiIfNeeded() {
        if (awakeSince == null) return
        val ssid = BridgeSettings.ssid(context)
        if (ssid == null || BridgeSettings.host(context) == null) {
            log("Scan skipped · no named Pi profile")
            return
        }
        try {
            val skip = when {
                observer?.isJoinedTo(ssid) == true -> "already on Pi Wi-Fi"
                radio?.isWifiEnabled != true -> "Wi-Fi off or unavailable"
                !canReadSsid(context) -> "precise or background location permission missing"
                !locationEnabled(context) -> "Location off"
                else -> null
            }
            if (skip != null) {
                log("Scan skipped · $skip")
                if (BuildConfig.WIFI_TARGETED_RECONNECT) refresh()
                return
            }
            val process = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(process)
            val background = process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
            if (!scanBudget.reserve(SystemClock.elapsedRealtime(), background)) {
                log("Scan quota guard · background=$background · keeping connection request")
                return
            }
            if (radio.startScan()) {
                log("startScan accepted · background=$background · ${connectionSnapshot()}")
                scans?.watch(ssid, ::connectionSnapshot)
            } else {
                log("startScan returned false · Android declined · ${connectionSnapshot()}")
            }
        } catch (error: RuntimeException) {
            // AAOS can reject a scan. Keep observing normal auto-join in either case.
            log("Scan failed · ${error.javaClass.simpleName}")
        }
    }

    private fun refresh(userInitiated: Boolean = false) {
        main.removeCallbacks(retryMonitor)
        val host = if (awakeSince != null) BridgeSettings.host(context) else null
        if (profileRevision != BridgeSettings.profileRevision) {
            profileRevision = BridgeSettings.profileRevision
            approvedAp = null
        }
        if (host == null) {
            if (awakeSince != null) firstProfileInWake = false
            release(if (awakeSince == null) "bridge inactive" else "host cleared")
            state.value = Status.IDLE
            if (awakeSince != null) log("Wi-Fi idle · Pi host missing")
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
            release("waiting for $waiting")
            if (state.value != waiting) log("Wi-Fi waiting · $waiting")
            state.value = waiting
            // Permission can be granted in Android settings without a Wi-Fi or location-mode broadcast.
            if (waiting == Status.LOCATION_REQUIRED) scheduleMonitorRetry()
            return
        }
        val profile = Profile(host, ssid, ssid != null && BridgeSettings.hasPassphrase(context), profileRevision)
        val existing = observer
        if (existing?.profile == profile) {
            // Repeated service starts and settings broadcasts preserve a healthy session.
            if (userInitiated && state.value != Status.RECEIVER_CONNECTED) {
                dropRoute()
            }
            holdWifi()
            existing.updateRoute()
            if (userInitiated && currentRoute.value == null) {
                if (exact != null) log("Refresh · preserving active Pi request")
                recovery?.resumeDiscovery()
            }
            return
        }

        release("profile changed")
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
            log(if (ssid == null) "Watching best Wi-Fi · host only" else "Watching Wi-Fi · checking Pi name and security")
            holdWifi()
            if (BuildConfig.WIFI_TARGETED_RECONNECT && ssid != null) {
                missingSince = SystemClock.elapsedRealtime()
                val elapsed = if (firstProfileInWake) missingSince - checkNotNull(awakeSince) else 0L
                firstProfileInWake = false
                recovery = PiReconnect(
                    schedule = { task, delay -> main.postDelayed(task, delay) },
                    remove = { task -> main.removeCallbacks(task) },
                    scan = ::scanForPiIfNeeded,
                    request = { requestPi(callback, it) },
                    log = ::log,
                    nowMs = SystemClock::elapsedRealtime,
                ).also { it.start((PiReconnect.FIRST_SCAN_MS - elapsed).coerceAtLeast(0L)) }
            }
        } catch (_: SecurityException) {
            log("Network observer denied")
            state.value = Status.PERMISSION_REQUIRED
            scheduleMonitorRetry()
        } catch (error: RuntimeException) {
            log("Observer failed · ${error.javaClass.simpleName}")
            state.value = Status.UNAVAILABLE
            scheduleMonitorRetry()
        }
    }

    private inner class WifiObserver(val profile: Profile) : ConnectivityManager.NetworkCallback(
        if (profile.ssid == null) 0 else ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
    ) {
        private val capabilities = mutableMapOf<Network, String>()
        private val matchingAps = mutableMapOf<Network, String>()

        fun matchedAp(network: Network?): String? = matchingAps[network]
        private val candidates = WifiRouteCandidates<Network>(bestOnly = profile.ssid == null)

        fun isJoinedTo(ssid: String) = profile.ssid == ssid && candidates.select(null) != null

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
            if (candidates.observed(network, status) && BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
                log(when {
                    ssid == null -> "Wi-Fi available · host only"
                    status == Status.AVAILABLE -> "AAOS joined Pi Wi-Fi · name and security match"
                    status == Status.SSID_HIDDEN -> "AAOS hid the Wi-Fi name"
                    reported == "\"$ssid\"" -> "Pi name matches · security mismatch"
                    else -> "AAOS joined a different Wi-Fi network"
                })
            }
            // A saved-SSID request may have no BSSID until onCapabilitiesChanged.
            // Retain it in memory only, for the same verified AP on a subsequent loss.
            val bssid = info?.bssid
            if (status == Status.AVAILABLE && ssid != null && bssid != null && usableAccessPoint(bssid)) {
                matchingAps[network] = bssid
            } else matchingAps.remove(network)
            if (status == Status.AVAILABLE && BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
                val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val portal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                val flags = "internet=$internet validated=$validated portal=$portal"
                if (capabilities.put(network, flags) != flags) log("Pi Wi-Fi · $flags · internet not required")
            } else capabilities.remove(network)
            updateRoute()
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
            if (observer === this && network == currentRoute.value?.network)
                log("Android may drop Pi Wi-Fi · within $maxMsToLive ms")
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (observer !== this) return
            candidates.blocked(network, blocked)
            if (blocked) log("AAOS blocked access to a Wi-Fi network")
            updateRoute()
        }

        override fun onLost(network: Network) {
            if (observer !== this) return
            log(if (network == currentRoute.value?.network) "Selected Wi-Fi lost" else "Observed Wi-Fi lost")
            candidates.lost(network)
            capabilities.remove(network)
            matchingAps.remove(network)
            updateRoute()
        }

        fun updateRoute() {
            val current = currentRoute.value?.network
            val network = candidates.select(current)
            recovery?.associationChanged(network != null)
            if (network != null) scans?.cancel()
            if (network != null && network == current) return
            dropRoute()
            if (network == null) {
                if (current != null) missingSince = SystemClock.elapsedRealtime()
                state.value = candidates.waitingStatus()
                return
            }
            // The retail EX30 Android 12L needs a process-bound plain Socket.
            if (!bindRetailWifi(network)) {
                log("Wi-Fi route binding failed")
                state.value = Status.UNAVAILABLE
                scheduleMonitorRetry()
                return
            }
            joinedProfile = profile
            state.value = Status.AVAILABLE
            currentRoute.value = Route(network, profile.host)
            exact?.checkRoute()
            log(if (profile.ssid == null) "Wi-Fi route ready" else "Pi Wi-Fi route ready")
            Log.d(TAG, "Bridge Wi-Fi route available")
        }
    }

    // Only reuse an AP outside Park after this service verified an exact request for it.
    private fun canTarget(bssid: String?): Boolean {
        if (bssid != null && approvedAp == bssid) return true
        val interactive = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        if (!interactive || !inPark(VehicleStateRepository.state.value)) {
            if (!deferredForPark) log("Pi request deferred · requires Park and active screen")
            deferredForPark = true
            return false
        }
        deferredForPark = false
        return true
    }

    internal fun onParkChanged(inPark: Boolean) {
        if (awakeSince == null) return
        if (!inPark) {
            exact?.cancelPendingConsent()
        } else if (deferredForPark) {
            deferredForPark = false
            recovery?.resumeDiscovery()
        }
    }

    private fun requestPi(owner: WifiObserver, ap: PiAccessPoint?): PiReconnect.Result {
        val profile = owner.profile
        val ssid = profile.ssid ?: return PiReconnect.Result.DEFERRED
        if (awakeSince == null || observer !== owner || currentRoute.value != null ||
            exact != null || owner.isJoinedTo(ssid)) return PiReconnect.Result.DEFERRED
        if (BridgeSettings.isWifiSetupActive()) {
            log("Pi request waiting · Android Wi-Fi setup still open")
            return PiReconnect.Result.FAILED
        }
        // The saved SSID and its original security mode are sufficient before a scan.
        // Pin a fresh matching AP when available. Keep addresses out of persistent state.
        val bssid = ap?.bssid ?: approvedAp
        if (!canTarget(bssid)) return PiReconnect.Result.DEFERRED
        if (radio?.isWifiEnabled != true || !canReadSsid(context) || !locationEnabled(context) ||
            profile.revision != BridgeSettings.profileRevision || BridgeSettings.host(context) != profile.host) {
            refresh()
            return PiReconnect.Result.FAILED
        }
        try {
            val saved = BridgeSettings.wifi(context) ?: return PiReconnect.Result.FAILED
            if (saved.ssid != ssid || (saved.passphrase != null) != profile.secured)
                return PiReconnect.Result.FAILED
            val specifier = WifiNetworkSpecifier.Builder().setSsid(saved.ssid)
            if (bssid != null) specifier.setBssid(MacAddress.fromString(bssid))
            saved.passphrase?.let { specifier.setWpa2Passphrase(it) }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier.build())
                .build()
            val cb = PiRequest(bssid)
            val target = if (bssid == null) "saved SSID" else "SSID + BSSID"
            cm.requestNetwork(request, cb, main, REQUEST_TIMEOUT_MS)
            exact = cb
            log("Exact Pi request submitted · $target · local only · timeout ${REQUEST_TIMEOUT_MS / 1000} s")
            return PiReconnect.Result.SUBMITTED
        } catch (_: GeneralSecurityException) {
            log("Exact Pi request skipped · cannot read saved credential")
        } catch (error: RuntimeException) {
            log("Exact Pi request failed · ${error.javaClass.simpleName}")
        }
        return PiReconnect.Result.FAILED
    }

    // One active targeted request. The independent observer remains the authority for SSID, security,
    // blocked state and binding even if its events arrive before this callback.
    private inner class PiRequest(private val bssid: String?) : ConnectivityManager.NetworkCallback() {
        private val started = SystemClock.elapsedRealtime()
        private var acquired: Network? = null
        private var verified = false
        private var everVerified = false
        private val verify = Runnable {
            if (exact === this && !verified) {
                log("Exact Pi request · no verified route")
                end(lost = everVerified, reason = "verification timeout")
            }
        }

        override fun onAvailable(network: Network) {
            if (exact !== this) return
            acquired = network
            log("Exact Pi request · Wi-Fi available")
            checkRoute()
        }

        fun checkRoute() {
            main.removeCallbacks(verify)
            val step = piRouteStep(acquired, currentRoute.value?.network)
            verified = step == PiRouteStep.VERIFIED
            when (step) {
                PiRouteStep.PENDING -> log("Pi route changed · waiting for Android selection")
                PiRouteStep.VERIFIED -> {
                    everVerified = true
                    approvedAp = observer?.matchedAp(acquired) ?: bssid
                    log("Exact Pi request · verified route held")
                }
                PiRouteStep.VERIFY -> main.postDelayed(verify, 10_000L)
            }
        }

        override fun onLost(network: Network) {
            if (exact !== this || acquired != network) return
            log("Exact Pi request · Wi-Fi lost")
            end(lost = true, reason = "network lost")
        }

        override fun onUnavailable() {
            if (exact !== this) return
            val duration = SystemClock.elapsedRealtime() - started
            val timing = if (duration < REQUEST_TIMEOUT_MS) "early failure or refusal" else "timeout or refusal"
            val other = when {
                state.value == Status.RECEIVER_CONNECTED -> "Pi TCP still connected"
                currentRoute.value != null -> "Wi-Fi route still available"
                else -> "no Pi route"
            }
            log("Exact Pi unavailable · ${duration} ms · $timing · $other")
            end(lost = false, reason = "Android onUnavailable", frameworkEnded = true)
        }

        fun cancelPendingConsent() {
            if (acquired != null || (bssid != null && approvedAp == bssid)) return
            log("Left Park · cancel pending first Pi request")
            deferredForPark = true
            releaseRequest("Park no longer confirmed")
            recovery?.requestEnded(lost = false, waitForPark = true)
            holdWifi()
        }

        private fun end(lost: Boolean, reason: String, frameworkEnded: Boolean = false) {
            releaseRequest(reason, frameworkEnded)
            if (!lost) approvedAp = null
            recovery?.requestEnded(lost)
            holdWifi()
        }

        fun releaseRequest(reason: String, frameworkEnded: Boolean = false) {
            if (exact !== this) return
            exact = null
            main.removeCallbacks(verify)
            val elapsed = SystemClock.elapsedRealtime() - started
            val who = if (frameworkEnded) "ended" else "released by app"
            log("Exact Pi request $who · $reason · ${elapsed} ms")
            if (!frameworkEnded) unregister(this)
        }
    }

    // Keep one silent request while awake. The independent observer also works on OEMs that reject it.
    private fun holdWifi() {
        if (hold != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (hold === this) log("requestNetwork · Wi-Fi available, checking profile separately")
            }

            override fun onLost(network: Network) {
                if (hold === this) log("requestNetwork · Wi-Fi lost, request still held")
            }

            override fun onUnavailable() {
                if (hold !== this) return
                log("requestNetwork · unavailable")
                hold = null
                scheduleMonitorRetry()
            }
        }
        try {
            cm.requestNetwork(wifiRequest, cb, main)
            hold = cb
            log("requestNetwork submitted · any Wi-Fi · no timeout")
        } catch (_: SecurityException) {
            log("requestNetwork denied · observing auto-join")
            Log.d(TAG, "Active Wi-Fi request unavailable, observing joined networks")
        } catch (error: RuntimeException) {
            log("requestNetwork failed · ${error.javaClass.simpleName}")
            scheduleMonitorRetry()
        }
    }

    private fun scheduleMonitorRetry() {
        main.removeCallbacks(retryMonitor)
        log("Wi-Fi monitor retry in 30 s · no rescan")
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
        log("Wi-Fi route released")
        joinedProfile = null
        currentRoute.value = null
        exact?.checkRoute()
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

    private fun release(reason: String) {
        deferredForPark = false
        recovery?.stop()
        recovery = null
        scans?.cancel()
        exact?.releaseRequest(reason)
        val previous = observer
        observer = null
        previous?.let(::unregister)
        dropRoute()
        releaseHold()
    }

    private fun releaseHold() {
        val request = hold
        hold = null
        if (request != null) log("requestNetwork released")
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
        internal fun inPark(snapshot: Map<Int, PropertySample>): Boolean {
            val gear = snapshot[VehiclePropertyIds.GEAR_SELECTION] ?: snapshot[VehiclePropertyIds.CURRENT_GEAR]
            return gear?.value == 0x0004 // VehicleGear.GEAR_PARK
        }

        private val scanBudget = WifiScanBudget()
        private const val TAG = "BridgeWifi"
        // Includes time in the vehicle's device picker and Wi-Fi association.
        private const val REQUEST_TIMEOUT_MS = 90_000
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

    fun observed(network: T, status: BridgeWifi.Status): Boolean {
        // Host-only follows Android's best Wi-Fi. Its callback can switch without onLost for the old network.
        if (bestOnly && network !in profiles) {
            profiles.clear()
            unblocked.clear()
        }
        return profiles.put(network, status) != status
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
