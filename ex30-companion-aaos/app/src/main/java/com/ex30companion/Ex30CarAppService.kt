package com.ex30companion

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
                // Replay on return from setup. A new scan or retry need not redraw
                // the same disconnected indicator.
                combine(BleSetup.state, BridgeWifi.status) { ble, wifi ->
                    (ble == R.string.ble_ok) to (wifi == BridgeWifi.Status.RECEIVER_CONNECTED)
                }.distinctUntilChanged().collect { invalidate() }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val mode = BridgeSettings.network(carContext)
        val links = HomeLinks.from(
            mode, BridgeSettings.navEnabled(carContext),
            ble = BleSetup.state.value.takeIf {
                !bridgeStartFailed && BridgeSettings.hasBleKey(carContext) && BleSetup.allowed(carContext)
            },
            wifi = BridgeWifi.status.value.takeIf {
                !bridgeStartFailed && BridgeSettings.host(carContext) != null
            },
        )
        return homeTemplate(carContext, carContext.carAppApiLevel, links, ::openBattery, ::openSettings)
    }

    private fun openBattery() {
        val state = VehicleStateRepository.state.value
        if (BatteryDisplay.inPark(state)) {
            screenManager.push(BatteryScreen(carContext))
        } else {
            val hint = if (state.isEmpty()) R.string.no_vehicle_data else R.string.battery_parked
            CarToast.makeText(carContext, hint, CarToast.LENGTH_SHORT).show()
        }
    }

    private fun openSettings() {
        // CarContext is attached to the host's virtual template display.
        val context = carContext.applicationContext
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
