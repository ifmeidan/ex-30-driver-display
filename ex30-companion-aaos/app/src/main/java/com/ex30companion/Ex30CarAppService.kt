package com.ex30companion

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class Ex30CarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = Ex30Session()
}

private class Ex30Session : Session() {
    override fun onCreateScreen(intent: Intent): Screen = Ex30Screen(carContext)
}

private class Ex30Screen(carContext: CarContext) : Screen(carContext) {
    private var bridgeStartFailed = false

    init {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                bridgeStartFailed = false
                if (BridgeSettings.host(carContext) != null || BleSetup.enabled(carContext)) {
                    try {
                        WifiDebugLog.record(carContext, "Companion display resumed · bridge service requested")
                        BridgeService.start(carContext)
                    } catch (e: IllegalStateException) {
                        bridgeStartFailed = true
                        Log.w("Ex30CarAppService", "Foreground bridge start unavailable", e)
                    } catch (e: SecurityException) {
                        bridgeStartFailed = true
                        Log.w("Ex30CarAppService", "Foreground bridge start denied", e)
                    }
                }
                // StateFlow replays the current value on return from parked setup.
                launch { BleSetup.state.collect { invalidate() } }
                BridgeWifi.status.collect { invalidate() }
            }
        }
    }

    // These header methods also work with hosts below Car API 7.
    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val bleOnly = BleSetup.only(carContext)
        val pane = Pane.Builder()
            .apply {
                if (!bleOnly || BridgeSettings.navEnabled(carContext)) {
                    val title = if (bleOnly) R.string.display_navigation else R.string.display_wifi
                    addRow(Row.Builder().setTitle(carContext.getString(title))
                        .addText(carContext.getString(receiverStatus())).build())
                }
                if (BridgeSettings.network(carContext).usesBle) {
                    val status = if (bridgeStartFailed) carContext.getString(R.string.display_bridge_unavailable)
                        else BleSetup.status(carContext)
                    addRow(Row.Builder().setTitle(carContext.getString(R.string.display_ble)).addText(status).build())
                }
            }
            .addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.battery_title))
                    .setOnClickListener(ParkedOnlyOnClickListener.create {
                        if (BatteryDisplay.inPark(VehicleStateRepository.state.value)) {
                            screenManager.push(BatteryScreen(carContext))
                        } else {
                            val hint = if (VehicleStateRepository.state.value.isEmpty())
                                R.string.no_vehicle_data else R.string.battery_parked
                            androidx.car.app.CarToast.makeText(carContext, hint,
                                androidx.car.app.CarToast.LENGTH_SHORT).show()
                        }
                    }).build()
            )
            .addAction(
                Action.Builder()
                    .setTitle(carContext.getString(R.string.set_up_display))
                    .setOnClickListener(ParkedOnlyOnClickListener.create {
                        // CarContext is attached to the host's virtual template display.
                        val context = carContext.applicationContext
                        val intent = Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    })
                    .build()
            )
            .build()
        return PaneTemplate.Builder(pane)
            .setTitle(carContext.getString(R.string.app_name))
            .setHeaderAction(Action.APP_ICON)
            .build()
    }

    private fun receiverStatus(): Int {
        if (BridgeSettings.host(carContext) == null) return R.string.display_not_configured
        if (bridgeStartFailed) return R.string.display_bridge_unavailable
        return when (BridgeWifi.status.value) {
            BridgeWifi.Status.RECEIVER_CONNECTED -> R.string.display_connected
            BridgeWifi.Status.AVAILABLE -> R.string.display_receiver_disconnected
            BridgeWifi.Status.REQUESTING -> R.string.wifi_requesting
            BridgeWifi.Status.IDLE -> R.string.display_offline
            BridgeWifi.Status.UNAVAILABLE -> R.string.display_wifi_unavailable
            BridgeWifi.Status.WIFI_OFF -> R.string.display_wifi_off
            BridgeWifi.Status.LOCATION_OFF -> R.string.display_location_off
            BridgeWifi.Status.LOCATION_REQUIRED -> R.string.display_location_required
            BridgeWifi.Status.SSID_HIDDEN -> R.string.display_wifi_name_hidden
            BridgeWifi.Status.PERMISSION_REQUIRED -> R.string.display_wifi_access_needed
        }
    }
}
