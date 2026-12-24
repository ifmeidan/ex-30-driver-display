package com.ex30companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.car.app.activity.CarAppActivity
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Long-lived host for [CarPropertyService] (VHAL subscriptions) and
 * [BridgeClient] (Pi TCP transport). Foreground-promoted on start so the
 * pipeline survives `MainActivity` death and process trimming.
 */
class BridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var carService: CarPropertyService? = null
    private var bridge: BridgeClient? = null
    // Navigation-only and telemetry need different TCP sessions on the same Wi-Fi.
    private val wifi by lazy { BridgeWifi(this) { bridge?.closeSocketQuietly() } }
    private var ble: BleBridge? = null
    @Volatile private var displayPrefs = 0
    private var bleEnabled = false
    private var parkedMonitor: ParkedModeMonitor? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
        WifiDebugLog.wake(this)
        WifiDebugLog.record(this, "Bridge service started · build ${BuildConfig.VERSION_CODE} · Android uptime ${android.os.SystemClock.elapsedRealtime() / 1000} s")
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) scope.launch(Dispatchers.IO) {
            WifiDebugLog.record(this@BridgeService, "Startup profile · ${BridgeSettings.localWifiStatus(this@BridgeService)}")
        }
        val monitor = ParkedModeMonitor(this, scope)
        parkedMonitor = monitor
        carService = CarPropertyService(this).also { it.start() }
        displayPrefs = readDisplayPrefs()
        bleEnabled = BleSetup.enabled(this) && BleSetup.allowed(this)
        ble = BleBridge(this, scope, monitor.state) { displayPrefs }
        // Parked flips also trim/restore the VHAL subscriptions themselves —
        // no 30 Hz power callbacks for a locked, empty car.
        // Car callbacks and permission refreshes also run on the main thread.
        scope.launch(Dispatchers.Main.immediate) {
            monitor.state.collect { st ->
                if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
                    if (st.parked) WifiDebugLog.sleep(this@BridgeService) else WifiDebugLog.wake(this@BridgeService)
                    val mode = if (st.parked) "asleep" else "awake"
                    WifiDebugLog.record(this@BridgeService, "Power monitor · $mode (${st.reason})")
                }
                carService?.setParked(st.parked)
            }
        }
    }

    private fun readDisplayPrefs() = displayPreferenceBits(
        BridgeSettings.socSource(this), BridgeSettings.consumptionSource(this),
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        carService?.refreshPermissions()
        displayPrefs = readDisplayPrefs()
        val mode = BridgeSettings.network(this)
        val useBle = BleSetup.enabled(this) && BleSetup.allowed(this)
        if (intent?.action == ACTION_BLE || useBle != bleEnabled) ble?.refresh()
        bleEnabled = useBle
        if (!useBle) BatteryFeed.clearBle()

        // A TCP session has exactly one role, negotiated in its hello. Never leave the
        // old coalescer or the battery return path running on a navigation-only socket.
        val useWifi = mode.needsWifi(BridgeSettings.navEnabled(this))
        if (!useWifi || bridge?.wifiTelemetry != mode.wifiTelemetry) {
            bridge?.stop(keepWifi = useWifi)
            bridge = null
            BatteryFeed.clearWifi()
        }
        if (useWifi) {
            if (bridge == null) bridge = BridgeClient(
                this, wifi, parkedState = parkedMonitor?.state,
                navEnabledProvider = { BridgeSettings.navEnabled(this) },
                wifiTelemetry = mode.wifiTelemetry,
                displayPrefsProvider = { displayPrefs },
            )
            bridge?.start(reconnect = intent?.action == ACTION_CONNECT)
        }
        // START_STICKY: if Android kills us under memory pressure, restart
        // automatically with a null intent. Acceptable because every dependency
        // (host setting, repository) is global state, not request-scoped.
        return START_STICKY
    }

    // Local binder, no queued intent or replay on service/Activity recreation.
    internal inner class WifiControls : Binder() {
        fun connectNow(): Boolean = bridge != null &&
            BridgeSettings.network(this@BridgeService).needsWifi(BridgeSettings.navEnabled(this@BridgeService)) &&
            wifi.connectNow()
    }

    override fun onBind(intent: Intent?): IBinder = WifiControls()

    override fun onDestroy() {
        WifiDebugLog.record(this, "Bridge service stopping")
        WifiDebugLog.sleep(this)
        parkedMonitor?.release()
        parkedMonitor = null
        ble?.stop()
        scope.cancel()
        ble = null
        BatteryFeed.clearBle()
        BatteryFeed.clearWifi()
        bridge?.stop()
        bridge = null
        carService?.stop()
        carService = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bridge_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.bridge_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, CarAppActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.bridge_notification_title))
            .setContentText(getString(R.string.bridge_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(tap)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ex30_bridge_status"
        private const val NOTIFICATION_ID = 1

        private const val ACTION_BLE = "com.ex30companion.BLE"

        fun refreshBle(context: Context) = start(context, ACTION_BLE)

        private const val ACTION_CONNECT = "com.ex30companion.CONNECT"

        fun connect(context: Context) = start(context, ACTION_CONNECT)

        fun start(context: Context, action: String? = null) {
            val intent = Intent(context, BridgeService::class.java).setAction(action)
            context.startForegroundService(intent)
        }
    }
}
