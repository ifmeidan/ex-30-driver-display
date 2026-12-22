package com.ex30companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object BridgeSettings {

    private const val PREFS = "bridge"
    private const val KEY_HOST = "pi_host"
    private const val KEY_SSID = "pi_ssid"
    private const val KEY_PASSPHRASE = "pi_wpa2_encrypted"
    // A new password for the same SSID must invalidate an outstanding Android request.
    var profileRevision = 0L
        private set
    // The older token-only opt-in did not authorize sharing Maps text or artwork.
    private const val KEY_NAV_ENABLED = "maps_presentation_enabled"
    private const val KEY_ALIAS = "ex30_bridge_wifi"
    private const val KEY_STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"

    data class Wifi(val ssid: String, val passphrase: String?) {
        override fun toString() = "Wifi(<redacted>)"
    }

    fun host(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HOST, null)
            ?.takeIf { it.isNotBlank() }

    fun setHost(context: Context, host: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, host.trim())
            .apply()
    }

    fun ssid(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SSID, null)

    fun hasPassphrase(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_PASSPHRASE)

    fun wifi(context: Context): Wifi? {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        val ssid = saved[KEY_SSID] as String? ?: return null
        val encrypted = saved[KEY_PASSPHRASE] as String? ?: return Wifi(ssid, null)
        try {
            val parts = encrypted.split(".")
            require(parts.size == 2)
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(CIPHER)
            val key = loadKey() ?: throw GeneralSecurityException("Missing Wi-Fi credential key")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(ssid.toByteArray(Charsets.UTF_8))
            return Wifi(ssid, String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
        } catch (error: Exception) {
            // Never reinterpret an unreadable protected profile as an open network.
            throw GeneralSecurityException("Cannot read the saved Wi-Fi credential", error)
        }
    }

    fun setConnection(context: Context, host: String, ssid: String, passphrase: String?) {
        val encrypted = passphrase?.let {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, loadKey() ?: generateKey())
            cipher.updateAAD(ssid.toByteArray(Charsets.UTF_8))
            val data = cipher.doFinal(it.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + "." + Base64.encodeToString(data, Base64.NO_WRAP)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_HOST, host.trim())
            .putString(KEY_SSID, ssid.ifEmpty { null })
            .putString(KEY_PASSPHRASE, encrypted)
            .apply()
        profileRevision++
    }

    private fun loadKey(alias: String = KEY_ALIAS): SecretKey? =
        KeyStore.getInstance(KEY_STORE).apply { load(null) }.getKey(alias, null) as SecretKey?

    private fun generateKey(alias: String = KEY_ALIAS): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE).run {
            init(spec)
            generateKey()
        }
    }

    private const val BLE_ALIAS = "ex30_ble_v1"
    private const val KEY_NETWORK = "telemetry_network"
    private const val KEY_SOC_SOURCE = "soc_source"
    private const val KEY_CONSUMPTION_SOURCE = "consumption_source"

    fun network(context: Context): NetworkMode {
        val settings = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return NetworkMode.saved(settings.getString(KEY_NETWORK, null),
            settings.contains(BLE_ALIAS), settings.getBoolean("ble_only", false))
    }

    private fun source(context: Context, key: String): String =
        if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null) == "bms") "bms"
        else "aaos"

    fun socSource(context: Context) = source(context, KEY_SOC_SOURCE)
    fun consumptionSource(context: Context) = source(context, KEY_CONSUMPTION_SOURCE)

    fun setDisplayOptions(context: Context, network: NetworkMode, socSource: String, consumptionSource: String) {
        require(!network.usesBle || hasBleKey(context))
        require(socSource == "aaos" || socSource == "bms")
        require(consumptionSource == "aaos" || consumptionSource == "bms")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_NETWORK, network.wireName)
            .putString(KEY_SOC_SOURCE, socSource)
            .putString(KEY_CONSUMPTION_SOURCE, consumptionSource)
            .remove("ble_only")
            .apply()
    }

    fun storeBleKey(context: Context, key: ByteArray?) {
        val encrypted = key?.let {
            require(it.size == 16)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, loadKey(BLE_ALIAS) ?: generateKey(BLE_ALIAS))
            Base64.encodeToString(cipher.iv + cipher.doFinal(it), Base64.NO_WRAP)
        }
        // Do not accidentally enable BLE by storing a key before a mode has been selected.
        val mode = if (encrypted == null) NetworkMode.WIFI else network(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(BLE_ALIAS, encrypted)
            .putString(KEY_NETWORK, mode.wireName)
            .remove("ble_only")
            .apply()
    }

    fun bleKey(context: Context): ByteArray? {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(BLE_ALIAS, null) ?: return null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size == 44)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, loadKey(BLE_ALIAS) ?: error("Missing BLE key"),
            GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    fun hasBleKey(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(BLE_ALIAS)

    /**
     * Experimental opt-in toggle for Google Maps notification
     * forwarding. Off by default.
     */
    fun navEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NAV_ENABLED, false)

    fun setNavEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NAV_ENABLED, enabled)
            .apply()
    }
}
