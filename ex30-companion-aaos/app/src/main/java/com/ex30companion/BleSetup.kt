package com.ex30companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.DialogFragment
import kotlinx.coroutines.flow.MutableStateFlow

object BleSetup {
    val permissions = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    val state = MutableStateFlow(R.string.ble_idle)
    fun allowed(c: Context) = permissions.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun enabled(c: Context) = BridgeSettings.hasBleKey(c)
    fun only(c: Context) = enabled(c) && BridgeSettings.bleOnly(c)
    fun status(c: Context) = c.getString(when {
        !enabled(c) -> R.string.ble_off
        !allowed(c) -> R.string.ble_permission
        else -> state.value
    })
    fun show(activity: AppCompatActivity) {
        val fm = activity.supportFragmentManager
        if (!fm.isStateSaved && fm.findFragmentByTag("ble") == null) BleDialog().show(fm, "ble")
    }
}

class BleDialog : DialogFragment() {
    private var pending: ByteArray? = null
    private var only = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (BleSetup.allowed(requireContext())) pending?.let { applyKey(it) }
        else Toast.makeText(requireContext(), R.string.ble_permission, Toast.LENGTH_LONG).show()
        pending = null
    }

    private fun applyKey(key: ByteArray?) {
        val context = requireContext()
        try {
            BridgeSettings.storeBleKey(context, key, only)
            BleSetup.state.value = if (key == null) R.string.ble_off else R.string.ble_idle
            BridgeService.refreshBle(context)
            dismissAllowingStateLoss()
        } catch (_: Exception) {
            Toast.makeText(context, R.string.ble_cannot_save, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): AlertDialog {
        val c = requireContext()
        val saved = BleSetup.enabled(c)
        val padding = (24 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        column.addView(TextView(c).apply { setText(R.string.ble_explanation); textSize = 16f })
        val input = EditText(c).apply {
            setHint(if (saved) R.string.ble_saved else R.string.ble_key)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        column.addView(input)
        val box = CheckBox(c).apply {
            setText(R.string.ble_exclusive)
            isChecked = if (saved) BleSetup.only(c) else BridgeSettings.host(c) == null
            minHeight = padding * 2
        }
        column.addView(box)
        val dialog = AlertDialog.Builder(c)
            .setTitle("Bluetooth LE")
            .setView(ScrollView(c).apply { addView(column) })
            .setPositiveButton(R.string.ble_connect, null)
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
                only = box.isChecked
                if (BleSetup.allowed(c)) applyKey(key)
                else {
                    pending = key
                    permissions.launch(BleSetup.permissions)
                }
            }
        }
        return dialog
    }
}
