package com.ex30companion

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ex30companion.databinding.ActivityMainBinding
import com.ex30companion.databinding.DialogBridgeWifiBinding
import java.security.GeneralSecurityException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var renderingNavStatus = false
    private val listenerAccessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = renderNavStatus()
    }
    private enum class WifiSetup { PROFILE, ADD }
    private var pendingWifiSetup = WifiSetup.PROFILE
    private var wifiSetupLease = 0L
    private class WifiEditor(val dialog: AlertDialog, val fields: DialogBridgeWifiBinding)
    private var wifiEditor: WifiEditor? = null
    private var wifiDiagnostics: AlertDialog? = null
    private var wifiBound = false
    private var wifiControls: BridgeService.WifiControls? = null
    private val wifiConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            wifiControls = service as? BridgeService.WifiControls
        }
        override fun onServiceDisconnected(name: ComponentName) { wifiControls = null }
    }

    private val wifiSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        wifiEvent("Returned from car Wi-Fi settings")
        continueWifiSetup(returnedFromWifiSettings = true)
    }
    private val preciseLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        afterWifiAccess(hasPreciseLocation())
    }
    private val appPermissions = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        afterWifiAccess(BridgeWifi.canReadSsid(this))
    }
    private val locationSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        afterWifiAccess(BridgeWifi.locationEnabled(this))
    }
    private val saveNetwork = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val outcome = try {
            WifiSaveResult.from(result.resultCode,
                result.data?.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST))
        } catch (_: RuntimeException) {
            // Malformed OEM extras must not crash setup or be recorded as success.
            WifiSaveResult.UNEXPECTED
        }
        BridgeSettings.recordCarSave(this, outcome)
        renderWifiProfile()
        val joined = alreadyOnNetwork(BridgeSettings.ssid(this))
        wifiEvent("Car Wi-Fi save · ${outcome.diagnostic} · joined=$joined")
        if (outcome == WifiSaveResult.FAILED) {
            Toast.makeText(this, R.string.wifi_system_save_failed, Toast.LENGTH_LONG).show()
        }
        finishWifiSetup()
    }

    private val notificationAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Some car settings activities always return CANCELED. Read the actual permission.
        setNavEnabled(NavNotificationListenerService.isPermissionGranted(this))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingWifiSetup", pendingWifiSetup.name)
        outState.putLong("wifiSetupLease", wifiSetupLease)
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
            outState.putBoolean("wifiDiagnostics", wifiDiagnostics?.isShowing == true)
        }
        wifiEditor?.takeIf { it.dialog.isShowing }?.fields?.let { fields ->
            outState.putBundle("wifiEditor", Bundle().apply {
                putString("host", fields.hostInput.text.toString())
                putString("ssid", fields.ssid.text.toString())
                putBoolean("secured", fields.protectedNetwork.isChecked)
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Older builds called the local profile action CONNECT. Restore it silently.
        pendingWifiSetup = if (savedInstanceState?.getString("pendingWifiSetup") == WifiSetup.ADD.name)
            WifiSetup.ADD else WifiSetup.PROFILE
        wifiSetupLease = savedInstanceState?.getLong("wifiSetupLease") ?: 0L
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.keepClearOfSystemBars()
        binding.back.setOnClickListener { finish() }
        binding.wifiSetup.setOnClickListener { editWifi() }
        binding.wifiConnectNow.setOnClickListener {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !hasWindowFocus()) {
                return@setOnClickListener
            }
            if (!BridgeWifi.inPark(VehicleStateRepository.state.value)) {
                Toast.makeText(this, R.string.wifi_park_needed, Toast.LENGTH_LONG).show()
            } else if (wifiControls?.connectNow() != true) {
                Toast.makeText(this, R.string.wifi_manual_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BridgeWifi.status.collect { renderWifiProfile() }
            }
        }
        bindDisplayOptions()
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) {
            val button = layoutInflater.inflate(R.layout.wifi_diagnostics_button, binding.setupItems, false)
            binding.setupItems.addView(button)
            button.setOnClickListener { wifiDiagnostics = WifiDebugLog.show(this) }
            if (savedInstanceState?.getBoolean("wifiDiagnostics") == true) {
                wifiDiagnostics = WifiDebugLog.show(this)
            }
        }
        renderWifiProfile()
        if (BuildConfig.WIFI_SCAN_DIAGNOSTICS) lifecycleScope.launch(Dispatchers.IO) {
            wifiEvent("Companion profile loaded · ${BridgeSettings.localWifiStatus(applicationContext)}")
        }
        renderNavStatus()
        binding.navToggle.setOnCheckedChangeListener { _, checked ->
            if (renderingNavStatus) return@setOnCheckedChangeListener
            when {
                !checked -> setNavEnabled(false)
                NavNotificationListenerService.isPermissionGranted(this) -> setNavEnabled(true)
                else -> {
                    renderNavStatus()
                    openNotificationListenerSettings()
                }
            }
        }

        val missing = PropertyCatalog.dangerousPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (savedInstanceState == null && missing.isNotEmpty()) {
            startActivity(Intent(this, RationaleActivity::class.java))
        }

        // Bridge + VHAL subscriptions live in the foreground service so they
        // outlive this activity.
        BridgeService.start(this)
        savedInstanceState?.getBundle("wifiEditor")?.let(::editWifi)
    }

    private fun bindDisplayOptions() {
        // Only user clicks write preferences. Rendering persisted values after a
        // permission prompt or activity recreation never makes a connection choice.
        binding.networkWifi.setOnClickListener { chooseNetwork(NetworkMode.WIFI) }
        binding.networkBle.setOnClickListener { chooseNetwork(NetworkMode.BLE) }
        binding.networkBoth.setOnClickListener { chooseNetwork(NetworkMode.BOTH) }
        binding.bleSetup.setOnClickListener { BleSetup.show(this, BridgeSettings.network(this)) }
        binding.socAaos.setOnClickListener { selectSources() }
        binding.socBms.setOnClickListener { selectSources() }
        binding.avgAaos.setOnClickListener { selectSources() }
        binding.avgBms.setOnClickListener { selectSources() }
        binding.distanceOdo.setOnClickListener { selectSources() }
        binding.distancePrecise.setOnClickListener { selectSources() }
        supportFragmentManager.setFragmentResultListener(BleSetup.CHANGED, this) { _, _ -> renderOptions() }
        renderOptions()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { BleSetup.state.collect { renderBleStatus() } }
                while (true) {
                    val data = BatteryFeed.current()
                    binding.linkStatus.text = if (data == null || data.fields.isEmpty()) getString(BatteryFeed.waitingLabel())
                        else getString(R.string.battery_received, data.source, data.ageMs / 1000L)
                    val active = data?.active
                    binding.activeSummary.isVisible = active != null
                    if (active != null) binding.activeSummary.text = activeSummary(active)
                    binding.distanceNote.setText(if (binding.distancePrecise.isChecked &&
                        data != null && !data.tripSupported) R.string.legacy_distance else R.string.distance_help)
                    kotlinx.coroutines.delay(1000)
                }
            }
        }
    }

    private fun activeSummary(sources: ActiveSources): String {
        fun source(code: Int, prefersBms: Boolean) = when (code) {
            1 -> if (prefersBms) getString(R.string.aaos_fallback) else "AAOS"
            2 -> "BMS"
            else -> "—"
        }
        val channel = when (sources.channel) { 1 -> "Wi-Fi"; 2 -> "BLE"; else -> "—" }
        val distance = when (sources.distance) {
            1 -> getString(if (binding.distancePrecise.isChecked) R.string.odo_fallback else R.string.distance_odo)
            2 -> getString(R.string.distance_precise)
            else -> "—"
        }
        return getString(R.string.pi_active, channel, source(sources.soc, binding.socBms.isChecked),
            source(sources.average, binding.avgBms.isChecked), distance)
    }

    private fun chooseNetwork(network: NetworkMode) {
        if (network.usesBle && (!BridgeSettings.hasBleKey(this) || !BleSetup.allowed(this))) {
            // Do not switch off the existing transport until setup succeeds.
            renderOptions()
            BleSetup.show(this, network)
            return
        }
        BridgeSettings.setDisplayOptions(this, network, BridgeSettings.socSource(this),
            BridgeSettings.consumptionSource(this))
        BridgeService.start(this)
        renderOptions()
    }

    private fun selectSources() {
        val mode = BridgeSettings.network(this)
        if (mode.usesBle && !BridgeSettings.hasBleKey(this)) {
            renderOptions()
            BleSetup.show(this, mode)
            return
        }
        val soc = if (binding.socBms.isChecked) "bms" else "aaos"
        val consumption = if (binding.avgBms.isChecked) "bms" else "aaos"
        BridgeSettings.setDisplayOptions(this, mode, soc, consumption, binding.distancePrecise.isChecked)
        BridgeService.start(this)
    }

    private fun renderOptions() {
        binding.network.check(when (BridgeSettings.network(this)) {
            NetworkMode.BLE -> R.id.networkBle
            NetworkMode.BOTH -> R.id.networkBoth
            NetworkMode.WIFI -> R.id.networkWifi
        })
        binding.socSource.check(if (BridgeSettings.socSource(this) == "bms") R.id.socBms else R.id.socAaos)
        binding.distanceSource.check(if (BridgeSettings.preciseDistance(this)) R.id.distancePrecise else R.id.distanceOdo)
        binding.avgSource.check(if (BridgeSettings.consumptionSource(this) == "bms") R.id.avgBms else R.id.avgAaos)
        renderBleStatus()
        renderWifiProfile()
    }

    private fun renderBleStatus() {
        binding.bleSetup.isVisible = BridgeSettings.hasBleKey(this)
        binding.bleStatus.text = if (BleSetup.enabled(this)) BleSetup.status(this) else getString(R.string.ble_saved_off)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) endWifiSetup()
        wifiDiagnostics?.dismiss()
        wifiEditor?.dialog?.dismiss()
        super.onDestroy()
    }

    private fun wifiEvent(message: String) = WifiDebugLog.record(this, message)

    private fun editWifi(draft: Bundle? = null) {
        val fields = DialogBridgeWifiBinding.inflate(layoutInflater)
        if (BuildConfig.WIFI_TARGETED_RECONNECT) fields.wifiNameHelp.setText(R.string.wifi_targeted_help)
        val savedHost = BridgeSettings.host(this)
        val savedSsid = BridgeSettings.ssid(this)
        val savedPassword = BridgeSettings.hasPassphrase(this)
        fields.hostInput.setText(draft?.getString("host") ?: savedHost)
        fields.ssid.setText(draft?.getString("ssid") ?: savedSsid)
        fields.protectedNetwork.isChecked = draft?.getBoolean("secured") ?: (savedSsid == null || savedPassword)
        fun updateFields() {
            val name = fields.ssid.text.toString()
            fields.protectedNetwork.isEnabled = name.isNotEmpty()
            fields.passphrase.visibility = if (name.isNotEmpty() && fields.protectedNetwork.isChecked) {
                View.VISIBLE
            } else {
                View.GONE
            }
            fields.passphrase.setHint(
                if (savedPassword && name == savedSsid) R.string.wifi_password_saved
                else R.string.wifi_password
            )
        }
        fields.ssid.doAfterTextChanged { updateFields() }
        fields.protectedNetwork.setOnCheckedChangeListener { _, _ -> updateFields() }
        updateFields()

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.wifi_setup_title)
            .setView(fields.root)
            .setPositiveButton(R.string.wifi_save_profile, null)
            .setNeutralButton(R.string.wifi_add_to_car, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        wifiEditor = WifiEditor(dialog, fields)
        wifiSetupLease = BridgeSettings.beginWifiSetup()
        val editorLease = wifiSetupLease
        dialog.setOnDismissListener {
            if (wifiSetupLease == editorLease && !isChangingConfigurations) endWifiSetup()
            fields.passphrase.text.clear()
            if (wifiEditor?.dialog === dialog) wifiEditor = null
        }
        dialog.show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val add = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        fun applyProfile(forceAdd: Boolean) {
            val host = fields.hostInput.text.toString().trim()
            val ssid = fields.ssid.text.toString()
            if (host.isEmpty() && ssid.isNotEmpty()) {
                wifiEvent("Companion save blocked · named profile missing host")
                fields.hostInput.error = getString(R.string.wifi_missing_host)
                fields.hostInput.requestFocus()
                return
            }
            if (!Charsets.UTF_8.newEncoder().canEncode(ssid) || ssid.toByteArray(Charsets.UTF_8).size > 32) {
                wifiEvent("Companion save blocked · invalid network name")
                fields.ssid.error = getString(R.string.wifi_name_invalid)
                return
            }
            val requiresPassword = ssid.isNotEmpty() && fields.protectedNetwork.isChecked
            val passphrase = fields.passphrase.text.toString().takeIf { requiresPassword }
            val keepPassword = requiresPassword && passphrase.isNullOrEmpty() &&
                ssid == savedSsid && savedPassword &&
                ssid == BridgeSettings.ssid(this) && BridgeSettings.hasPassphrase(this)
            if (passphrase != null && !keepPassword &&
                (passphrase.length !in 8..63 || passphrase.any { it.code !in 32..126 })
            ) {
                wifiEvent("Companion save blocked · invalid Wi-Fi credential")
                fields.passphrase.error = getString(R.string.wifi_password_invalid)
                return
            }
            // Saving the Companion profile never submits a system network or a local-only request.
            val setup = if (forceAdd && ssid.isNotEmpty()) WifiSetup.ADD else WifiSetup.PROFILE
            save.isEnabled = false
            add.isEnabled = false
            wifiEvent("Companion save · $setup · reuse credential=$keepPassword")
            lifecycleScope.launch {
                val failure = withContext(Dispatchers.IO) {
                    try {
                        BridgeSettings.saveWifi(applicationContext, host, ssid, passphrase, keepPassword)
                        wifiEvent("Companion profile committed · ${BridgeSettings.localWifiStatus(applicationContext)}")
                        null
                    } catch (_: GeneralSecurityException) {
                        wifiEvent("Companion save failed · credential unavailable")
                        if (keepPassword) R.string.wifi_credential_error else R.string.wifi_save_failed
                    } catch (_: Exception) {
                        wifiEvent("Companion save failed · write or read-back")
                        R.string.wifi_save_failed
                    }
                }
                if (!dialog.isShowing || isFinishing) return@launch
                if (failure != null) {
                    save.isEnabled = true
                    add.isEnabled = fields.ssid.text.isNotEmpty()
                    if (requiresPassword) fields.passphrase.error = getString(failure)
                    else Toast.makeText(this@MainActivity, failure, Toast.LENGTH_LONG).show()
                    return@launch
                }
                dialog.dismiss()
                renderWifiProfile()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) connectBridge(setup)
                else wifiEvent("Companion profile saved · setup no longer visible")
            }
        }
        save.setOnClickListener { applyProfile(forceAdd = false) }
        add.isEnabled = fields.ssid.text.isNotEmpty()
        fields.ssid.doAfterTextChanged { add.isEnabled = save.isEnabled && !it.isNullOrEmpty() }
        add.setOnClickListener { applyProfile(forceAdd = true) }
    }

    private fun endWifiSetup() {
        BridgeSettings.endWifiSetup(wifiSetupLease)
        wifiSetupLease = 0L
    }

    private fun finishWifiSetup() {
        endWifiSetup()
        pendingWifiSetup = WifiSetup.PROFILE
        BridgeService.connect(this)
        renderWifiProfile()
    }

    private fun connectBridge(setup: WifiSetup) {
        pendingWifiSetup = setup
        wifiSetupLease = BridgeSettings.beginWifiSetup()
        if (setup == WifiSetup.PROFILE && !BridgeSettings.network(this).needsWifi(BridgeSettings.navEnabled(this))) {
            finishWifiSetup()
            return
        }
        continueWifiSetup()
    }

    private fun afterWifiAccess(granted: Boolean) {
        wifiEvent("Wi-Fi setup permission or location returned · ready=$granted")
        if (!granted) {
            finishWifiSetup()
            return
        }
        continueWifiSetup()
    }

    private fun continueWifiSetup(returnedFromWifiSettings: Boolean = false) {
        val ssid = BridgeSettings.ssid(this)
        if (ssid != null && (!BridgeWifi.canReadSsid(this) || !BridgeWifi.locationEnabled(this))) {
            wifiEvent("Wi-Fi setup waiting · permission=${BridgeWifi.canReadSsid(this)} · location=${BridgeWifi.locationEnabled(this)}")
            checkWifiAccess()
            return
        }
        if (pendingWifiSetup == WifiSetup.ADD && !wifiEnabled()) {
            wifiEvent("Car Wi-Fi save · radio off")
            if (returnedFromWifiSettings) finishWifiSetup() else openWifiSettings()
            return
        }
        val setup = pendingWifiSetup
        pendingWifiSetup = WifiSetup.PROFILE
        if (ssid != null && setup == WifiSetup.ADD) {
            BridgeService.connect(this)
            saveNetworkInAndroid()
        } else {
            if (returnedFromWifiSettings) wifiEvent("Car Wi-Fi settings returned · joined=${alreadyOnNetwork(ssid)}")
            finishWifiSetup()
        }
    }

    // Joined is diagnostic only. A live route does not prove Android saved the network.
    @Suppress("DEPRECATION")
    private fun alreadyOnNetwork(ssid: String?): Boolean {
        val secured = ssid != null && BridgeSettings.hasPassphrase(this)
        if (BridgeWifi.hasJoinedProfile(ssid, secured)) return true
        val info = try {
            applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo ?: return false
        } catch (_: SecurityException) {
            return false
        }
        if (info.supplicantState != SupplicantState.COMPLETED) return false
        return ssid == null || matchesSavedWifi(ssid, secured, info.ssid, info.currentSecurityType)
    }

    private fun saveNetworkInAndroid() {
        BridgeSettings.recordCarSave(this, null)
        renderWifiProfile()
        val profile = try {
            BridgeSettings.wifi(this) ?: run {
                endWifiSetup()
                wifiEvent("Car Wi-Fi save skipped · no local named profile")
                return
            }
        } catch (_: GeneralSecurityException) {
            endWifiSetup()
            wifiEvent("Car Wi-Fi save blocked · credential unreadable")
            Toast.makeText(this, R.string.wifi_credential_error, Toast.LENGTH_LONG).show()
            return
        }
        try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(profile.ssid)
            profile.passphrase?.let { builder.setWpa2Passphrase(it) }
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putParcelableArrayListExtra(
                Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(builder.build())
            )
            wifiEvent("Car Wi-Fi save requested · ACTION_WIFI_ADD_NETWORKS")
            saveNetwork.launch(intent)
        } catch (_: ActivityNotFoundException) {
            wifiEvent("Car Wi-Fi save unavailable · settings app missing")
            joinInCarSettings()
        } catch (_: SecurityException) {
            wifiEvent("Car Wi-Fi save unavailable · denied by system")
            joinInCarSettings()
        } catch (_: IllegalArgumentException) {
            endWifiSetup()
            wifiEvent("Car Wi-Fi save blocked · invalid network configuration")
            Toast.makeText(this, R.string.wifi_system_save_failed, Toast.LENGTH_LONG).show()
        } catch (_: IllegalStateException) {
            endWifiSetup()
            wifiEvent("Car Wi-Fi save blocked · system rejected launch")
            Toast.makeText(this, R.string.wifi_system_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun joinInCarSettings() {
        Toast.makeText(this, R.string.wifi_join_manually, Toast.LENGTH_LONG).show()
        openWifiSettings()
    }

    private fun checkWifiAccess() {
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        val settings = getPreferences(MODE_PRIVATE)
        if (!hasPreciseLocation() && (!settings.getBoolean("asked_precise_location", false) ||
                shouldShowRequestPermissionRationale(fine))) {
            settings.edit { putBoolean("asked_precise_location", true) }
            wifiEvent("Requesting precise location for Wi-Fi")
            preciseLocation.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, fine))
        } else if (!BridgeWifi.canReadSsid(this)) {
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            val explanation = if (BuildConfig.WIFI_TARGETED_RECONNECT) R.string.wifi_targeted_location
                else R.string.wifi_location_explanation
            val message = getString(explanation, packageManager.backgroundPermissionOptionLabel)
            AlertDialog.Builder(this)
                .setMessage(message)
                .setPositiveButton(R.string.wifi_app_settings) { _, _ -> openPermissionSettings(details) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finishWifiSetup() }
                .setOnCancelListener { finishWifiSetup() }
                .show()
        } else if (!BridgeWifi.locationEnabled(this)) {
            openPermissionSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }

    private fun hasPreciseLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun openPermissionSettings(intent: Intent) {
        try {
            if (intent.action == Settings.ACTION_LOCATION_SOURCE_SETTINGS) {
                wifiEvent("Opening location settings")
                locationSettings.launch(intent)
            } else {
                wifiEvent("Opening app permissions")
                appPermissions.launch(intent)
            }
        } catch (_: ActivityNotFoundException) {
            endWifiSetup()
            wifiEvent("Car permission settings unavailable")
            Toast.makeText(this, R.string.wifi_check_location_settings, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            endWifiSetup()
            wifiEvent("Car permission settings unavailable")
            Toast.makeText(this, R.string.wifi_check_location_settings, Toast.LENGTH_LONG).show()
        }
    }

    private fun wifiEnabled() =
        applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun openWifiSettings() {
        for (action in listOf(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                val screen = when (action) {
                    Settings.Panel.ACTION_WIFI -> "Wi-Fi panel"
                    Settings.ACTION_WIFI_SETTINGS -> "Wi-Fi settings"
                    else -> "general settings"
                }
                wifiEvent("Opening car $screen")
                wifiSettings.launch(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                // OEM head units can omit the Android panel or its dedicated settings activity.
            } catch (_: SecurityException) {
                // Some OEM settings activities are restricted to system apps.
            }
        }
        pendingWifiSetup = WifiSetup.PROFILE
        endWifiSetup()
        wifiEvent("Car Wi-Fi settings unavailable")
        Toast.makeText(this, R.string.wifi_settings_missing, Toast.LENGTH_LONG).show()
    }

    private fun renderWifiProfile() {
        val host = BridgeSettings.host(this)
        val ssid = BridgeSettings.ssid(this)
        val needed = BridgeSettings.network(this).needsWifi(BridgeSettings.navEnabled(this))
        val status = BridgeWifi.status.value
        binding.wifiConnectNow.isVisible = BuildConfig.WIFI_TARGETED_RECONNECT && needed &&
            host != null && ssid != null && status in setOf(BridgeWifi.Status.REQUESTING, BridgeWifi.Status.SSID_HIDDEN)
        if (host == null) {
            binding.wifiStatus.setText(R.string.wifi_host_needed)
            return
        }
        val profile = if (ssid == null) host else getString(R.string.wifi_named_profile, ssid, host)
        val saved = when (BridgeSettings.lastCarSave(this)) {
            WifiSaveResult.SAVED -> R.string.wifi_car_saved
            WifiSaveResult.ALREADY_EXISTS -> R.string.wifi_car_exists
            WifiSaveResult.FAILED -> R.string.wifi_car_failed
            else -> R.string.wifi_car_unknown
        }
        val link = when {
            !needed -> R.string.wifi_unused
            status == BridgeWifi.Status.RECEIVER_CONNECTED -> R.string.wifi_tcp_connected
            status == BridgeWifi.Status.AVAILABLE -> R.string.display_receiver_disconnected
            status == BridgeWifi.Status.WIFI_OFF -> R.string.display_wifi_off
            status == BridgeWifi.Status.LOCATION_OFF -> R.string.display_location_off
            status == BridgeWifi.Status.LOCATION_REQUIRED -> R.string.display_location_required
            status == BridgeWifi.Status.PERMISSION_REQUIRED -> R.string.display_wifi_access_needed
            status == BridgeWifi.Status.SSID_HIDDEN -> R.string.display_wifi_name_hidden
            status == BridgeWifi.Status.UNAVAILABLE -> R.string.display_wifi_unavailable
            else -> R.string.wifi_requesting
        }
        binding.wifiStatus.text = listOfNotNull(getString(R.string.wifi_profile, profile),
            if (ssid == null) null else getString(saved), getString(link)).joinToString("\n")
    }

    override fun onStart() {
        super.onStart()
        wifiBound = bindService(Intent(this, BridgeService::class.java), wifiConnection, BIND_AUTO_CREATE)
        // NotificationManagerCompat reads this per-user setting for listener access.
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("enabled_notification_listeners"), false, listenerAccessObserver,
        )
    }

    override fun onResume() {
        super.onResume()
        NavNotificationListenerService.ensureRebind(this)
        renderOptions()
        renderNavStatus()
    }

    override fun onStop() {
        if (wifiBound) unbindService(wifiConnection)
        wifiBound = false
        wifiControls = null
        contentResolver.unregisterContentObserver(listenerAccessObserver)
        super.onStop()
    }

    private fun renderNavStatus() {
        renderingNavStatus = true
        try {
            binding.navToggle.isChecked = BridgeSettings.navEnabled(this) &&
                NavNotificationListenerService.isPermissionGranted(this)
        } finally {
            renderingNavStatus = false
        }
    }

    private fun setNavEnabled(enabled: Boolean) {
        BridgeSettings.setNavEnabled(this, enabled)
        // In BLE mode this opens or closes the separate Wi-Fi navigation session.
        BridgeService.start(this)
        if (enabled) {
            NavNotificationListenerService.ensureRebind(this)
            NavStateRepository.revalidate()
        } else {
            NavNotificationSelector.reset()
            NavStateRepository.clear()
        }
        renderNavStatus()
        renderWifiProfile()
    }

    private fun openNotificationListenerSettings() {
        val access = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        for (intent in listOf(access, appSettings)) {
            try {
                notificationAccess.launch(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // Some head units expose only the general app settings.
            } catch (_: SecurityException) {
                // The dedicated settings activity may be restricted to system apps.
            }
        }
        Toast.makeText(this, R.string.nav_access_missing, Toast.LENGTH_LONG).show()
    }
}


internal fun View.keepClearOfSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
    }
}
