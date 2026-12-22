package com.ex30companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
    private var ble: BleBridge? = null
    private var parkedMonitor: ParkedModeMonitor? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
        WifiDebugLog.record(this, "Bridge service started · build ${BuildConfig.VERSION_CODE}")
        val monitor = ParkedModeMonitor(this, scope)
        parkedMonitor = monitor
        carService = CarPropertyService(this).also { it.start() }
        ble = BleBridge(this, scope, monitor.state)
        // Parked flips also trim/restore the VHAL subscriptions themselves —
        // no 30 Hz power callbacks for a locked, empty car.
        // Car callbacks and permission refreshes also run on the main thread.
        scope.launch(Dispatchers.Main.immediate) {
            monitor.state.collect { st ->
                if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
                    val mode = if (st.parked) "asleep" else "awake"
                    WifiDebugLog.record(this@BridgeService, "Power monitor · $mode (${st.reason})")
                }
                carService?.setParked(st.parked)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        carService?.refreshPermissions()
        if (intent?.action == ACTION_BLE) ble?.refresh()
        if (BleSetup.only(this)) {
            bridge?.stop()
            bridge = null
            BatteryFeed.clearWifi()
        } else {
            if (bridge == null) bridge = BridgeClient(
                this, parkedState = parkedMonitor?.state,
                navEnabledProvider = { BridgeSettings.navEnabled(this) },
            )
            bridge?.start(reconnect = intent?.action == ACTION_CONNECT)
        }
        // START_STICKY: if Android kills us under memory pressure, restart
        // automatically with a null intent. Acceptable because every dependency
        // (host setting, repository) is global state, not request-scoped.
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        WifiDebugLog.record(this, "Bridge service stopping")
        parkedMonitor?.release()
        parkedMonitor = null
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
