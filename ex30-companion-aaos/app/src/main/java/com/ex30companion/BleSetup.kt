package com.ex30companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import kotlinx.coroutines.flow.MutableStateFlow

object BleSetup {
    val permissions = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    val state = MutableStateFlow(R.string.ble_idle)
    fun allowed(c: Context) = permissions.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun enabled(c: Context) = BridgeSettings.network(c).usesBle && BridgeSettings.hasBleKey(c)
    fun only(c: Context) = BridgeSettings.network(c) == NetworkMode.BLE
    fun status(c: Context) = c.getString(when {
        !BridgeSettings.network(c).usesBle -> R.string.ble_off
        !BridgeSettings.hasBleKey(c) -> R.string.ble_key_needed
        !allowed(c) -> R.string.ble_permission
        else -> state.value
    })
    const val CHANGED = "ble_updated"
    fun show(activity: AppCompatActivity, mode: NetworkMode) {
        val fm = activity.supportFragmentManager
        if (!fm.isStateSaved && fm.findFragmentByTag("ble") == null) {
            BleDialog().apply { arguments = Bundle().apply { putString("network", mode.name) } }.show(fm, "ble")
        }
    }
}

class BleDialog : DialogFragment() {
    private var pending: ByteArray? = null
    private val mode get() = NetworkMode.valueOf(requireArguments().getString("network")!!)
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (BleSetup.allowed(requireContext())) pending?.let { applyKey(it) }
        else Toast.makeText(requireContext(), R.string.ble_permission, Toast.LENGTH_LONG).show()
        pending = null
    }

    private fun applyKey(key: ByteArray?) {
        val context = requireContext()
        try {
            BridgeSettings.storeBleKey(context, key)
            val network = if (key == null) NetworkMode.WIFI else mode
            BridgeSettings.setDisplayOptions(context, network, BridgeSettings.socSource(context),
                BridgeSettings.consumptionSource(context))
            BleSetup.state.value = if (network.usesBle) R.string.ble_idle else R.string.ble_off
            BridgeService.refreshBle(context)
            parentFragmentManager.setFragmentResult(BleSetup.CHANGED, Bundle())
            dismissAllowingStateLoss()
        } catch (_: Exception) {
            Toast.makeText(context, R.string.ble_cannot_save, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): AlertDialog {
        val c = requireContext()
        val saved = BridgeSettings.hasBleKey(c)
        val padding = (24 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        column.addView(TextView(c).apply { setText(R.string.ble_explanation); textSize = 16f })
        val input = EditText(c).apply {
            setHint(if (saved) R.string.ble_saved else R.string.ble_code_hint)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        column.addView(input)
        val count = TextView(c).apply {
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
            text = getString(R.string.ble_code_count, 0)
        }
        column.addView(count)
        input.doAfterTextChanged { characters ->
            val used = characters?.count { !it.isWhitespace() && it != '-' } ?: 0
            count.text = getString(R.string.ble_code_count, used)
        }
        val dialog = AlertDialog.Builder(c)
            .setTitle(R.string.option_ble)
            .setView(ScrollView(c).apply { addView(column) })
            .setPositiveButton(if (mode.usesBle) R.string.wifi_save else R.string.ble_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .apply { if (saved) setNeutralButton(R.string.ble_forget) { _, _ -> applyKey(null) } }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val key = if (input.text.isBlank() && saved) {
                    runCatching { BridgeSettings.bleKey(c) }.getOrNull()
                } else BleProtocol.decodeKey(input.text.toString())
                if (key == null) {
                    input.error = getString(R.string.ble_key)
                    return@setOnClickListener
                }
                if (!mode.usesBle || BleSetup.allowed(c)) {
                    applyKey(key)
                } else {
                    pending = key
                    permissions.launch(BleSetup.permissions)
                }
            }
        }
        return dialog
    }
}
