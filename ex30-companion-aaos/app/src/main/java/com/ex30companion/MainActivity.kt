package com.ex30companion

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Bundle
import android.os.Handler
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
import kotlinx.coroutines.launch
import com.ex30companion.databinding.ActivityMainBinding
import com.ex30companion.databinding.DialogBridgeWifiBinding
import java.security.GeneralSecurityException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var renderingNavStatus = false
    private val listenerAccessObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = renderNavStatus()
    }
    private enum class WifiSetup { CONNECT, ADD_IF_NEEDED, ADD }
    private var pendingWifiSetup = WifiSetup.CONNECT
    private class WifiEditor(val dialog: AlertDialog, val fields: DialogBridgeWifiBinding)
    private var wifiEditor: WifiEditor? = null
    private var wifiDiagnostics: AlertDialog? = null

    private val wifiSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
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
        // Some AAOS settings screens add the network but omit the result list or return CANCELED.
        // The service observes the actual link independently of the form result.
        val saved = result.data?.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST)?.singleOrNull()
        if (result.resultCode == RESULT_OK) {
            if (saved == Settings.ADD_WIFI_RESULT_ADD_OR_UPDATE_FAILED) {
                Toast.makeText(this, R.string.wifi_system_save_failed, Toast.LENGTH_LONG).show()
            } else if (!alreadyOnNetwork(BridgeSettings.ssid(this))) {
                joinInCarSettings()
                return@registerForActivityResult
            }
        }
        finish()
    }

    private val notificationAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Some car settings activities always return CANCELED. Read the actual permission.
        setNavEnabled(NavNotificationListenerService.isPermissionGranted(this))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingWifiSetup", pendingWifiSetup.name)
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
        pendingWifiSetup = savedInstanceState?.getString("pendingWifiSetup")?.let(WifiSetup::valueOf) ?: WifiSetup.CONNECT
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.keepClearOfSystemBars()
        binding.back.setOnClickListener { finish() }
        binding.openBattery.setOnClickListener {
            startActivity(Intent(this, BatteryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        binding.wifiSetup.setOnClickListener { editWifi() }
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
        supportFragmentManager.setFragmentResultListener(BleSetup.CHANGED, this) { _, _ -> renderOptions() }
        renderOptions()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BleSetup.state.collect { renderBleStatus() }
            }
        }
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
        BridgeSettings.setDisplayOptions(this, mode, soc, consumption)
        BridgeService.start(this)
    }

    private fun renderOptions() {
        binding.network.check(when (BridgeSettings.network(this)) {
            NetworkMode.BLE -> R.id.networkBle
            NetworkMode.BOTH -> R.id.networkBoth
            NetworkMode.WIFI -> R.id.networkWifi
        })
        binding.socSource.check(if (BridgeSettings.socSource(this) == "bms") R.id.socBms else R.id.socAaos)
        binding.avgSource.check(if (BridgeSettings.consumptionSource(this) == "bms") R.id.avgBms else R.id.avgAaos)
        renderBleStatus()
    }

    private fun renderBleStatus() {
        binding.bleSetup.isVisible = BridgeSettings.hasBleKey(this)
        binding.bleStatus.text = if (BleSetup.enabled(this)) BleSetup.status(this) else getString(R.string.ble_saved_off)
    }

    override fun onDestroy() {
        wifiDiagnostics?.dismiss()
        wifiEditor?.dialog?.dismiss()
        super.onDestroy()
    }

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
            .setPositiveButton(R.string.wifi_save, null)
            .apply { if (savedSsid != null) setNeutralButton(R.string.wifi_add_to_car, null) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        wifiEditor = WifiEditor(dialog, fields)
        dialog.setOnDismissListener {
            fields.passphrase.text.clear()
            if (wifiEditor?.dialog === dialog) wifiEditor = null
        }
        dialog.show()
        fun applyProfile(forceAdd: Boolean) {
            val host = fields.hostInput.text.toString().trim()
            val ssid = fields.ssid.text.toString()
            if (!forceAdd && host.isEmpty() && ssid.isNotEmpty() && savedHost == null) {
                fields.hostInput.error = getString(R.string.wifi_missing_host)
                fields.hostInput.requestFocus()
                return
            }
            if (!Charsets.UTF_8.newEncoder().canEncode(ssid) || ssid.toByteArray(Charsets.UTF_8).size > 32) {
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
                fields.passphrase.error = getString(R.string.wifi_password_invalid)
                return
            }
            try {
                if (keepPassword) BridgeSettings.setHost(this, host)
                else BridgeSettings.setConnection(this, host, ssid, passphrase)
            } catch (_: Exception) {
                fields.passphrase.error = getString(R.string.wifi_save_failed)
                return
            }
            dialog.dismiss()
            renderWifiProfile()
            val setup = when {
                ssid.isEmpty() -> WifiSetup.CONNECT
                forceAdd -> WifiSetup.ADD
                ssid != savedSsid -> WifiSetup.ADD_IF_NEEDED
                keepPassword || (!requiresPassword && !savedPassword) -> WifiSetup.CONNECT
                else -> WifiSetup.ADD // Replace the saved security settings or password.
            }
            connectBridge(setup)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { applyProfile(forceAdd = false) }
        if (savedSsid != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { applyProfile(forceAdd = true) }
        }
    }

    private fun connectBridge(setup: WifiSetup) {
        pendingWifiSetup = setup
        BridgeService.connect(this)
        if (setup == WifiSetup.CONNECT && BridgeSettings.host(this) == null) {
            finish()
            return
        }
        continueWifiSetup()
    }

    private fun afterWifiAccess(granted: Boolean) {
        if (!granted) {
            finish()
            return
        }
        if (BridgeWifi.canReadSsid(this) && BridgeWifi.locationEnabled(this)) BridgeService.connect(this)
        continueWifiSetup()
    }

    private fun continueWifiSetup(returnedFromWifiSettings: Boolean = false) {
        val ssid = BridgeSettings.ssid(this)
        if (ssid != null && (!BridgeWifi.canReadSsid(this) || !BridgeWifi.locationEnabled(this))) {
            checkWifiAccess()
            return
        }
        if (!wifiEnabled()) {
            if (returnedFromWifiSettings) finish() else openWifiSettings()
            return
        }
        val setup = pendingWifiSetup
        pendingWifiSetup = WifiSetup.CONNECT
        when {
            ssid != null && setup == WifiSetup.ADD -> saveNetworkInAndroid()
            alreadyOnNetwork(ssid) -> finish()
            ssid != null && setup == WifiSetup.ADD_IF_NEEDED -> saveNetworkInAndroid()
            returnedFromWifiSettings -> finish()
            else -> openWifiSettings()
        }
    }

    // The service can see a matching non-default network. The foreground snapshot also
    // avoids opening settings unnecessarily before the service's first callback arrives.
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
        val profile = try {
            BridgeSettings.wifi(this) ?: return
        } catch (_: GeneralSecurityException) {
            Toast.makeText(this, R.string.wifi_credential_error, Toast.LENGTH_LONG).show()
            return
        }
        try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(profile.ssid)
            profile.passphrase?.let { builder.setWpa2Passphrase(it) }
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putParcelableArrayListExtra(
                Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(builder.build())
            )
            saveNetwork.launch(intent)
        } catch (_: ActivityNotFoundException) {
            joinInCarSettings()
        } catch (_: SecurityException) {
            joinInCarSettings()
        } catch (_: IllegalArgumentException) {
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
            preciseLocation.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, fine))
        } else if (!BridgeWifi.canReadSsid(this)) {
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            val explanation = if (BuildConfig.WIFI_TARGETED_RECONNECT) R.string.wifi_targeted_location
                else R.string.wifi_location_explanation
            val message = getString(explanation, packageManager.backgroundPermissionOptionLabel)
            AlertDialog.Builder(this)
                .setMessage(message)
                .setPositiveButton(R.string.wifi_app_settings) { _, _ -> openPermissionSettings(details) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        } else if (!BridgeWifi.locationEnabled(this)) {
            openPermissionSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }

    private fun hasPreciseLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun openPermissionSettings(intent: Intent) {
        try {
            if (intent.action == Settings.ACTION_LOCATION_SOURCE_SETTINGS) locationSettings.launch(intent)
            else appPermissions.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.wifi_check_location_settings, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.wifi_check_location_settings, Toast.LENGTH_LONG).show()
        }
    }

    private fun wifiEnabled() =
        applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun openWifiSettings() {
        for (action in listOf(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                wifiSettings.launch(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                // OEM head units can omit the Android panel or its dedicated settings activity.
            } catch (_: SecurityException) {
                // Some OEM settings activities are restricted to system apps.
            }
        }
        pendingWifiSetup = WifiSetup.CONNECT
        Toast.makeText(this, R.string.wifi_settings_missing, Toast.LENGTH_LONG).show()
    }

    private fun renderWifiProfile() {
        val host = BridgeSettings.host(this)
        val ssid = BridgeSettings.ssid(this)
        binding.wifiStatus.text = when {
            host == null -> getString(R.string.wifi_host_needed)
            ssid == null -> host
            else -> getString(R.string.wifi_named_profile, ssid, host)
        }
    }

    override fun onStart() {
        super.onStart()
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
