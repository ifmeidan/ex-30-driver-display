package com.ex30companion

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean

/** Android reports only the caller's own local-only requests. Never log the specifier. */
internal fun watchWifiFailures(context: Context, radio: WifiManager?, log: (String) -> Unit): () -> Unit {
    if (Build.VERSION.SDK_INT < 34 || radio == null) return {}
    return LocalOnlyApi34.watch(context, radio, log)
}

@RequiresApi(34)
private object LocalOnlyApi34 {
    fun watch(context: Context, radio: WifiManager, log: (String) -> Unit): () -> Unit {
        val active = AtomicBoolean(true)
        val listener = WifiManager.LocalOnlyConnectionFailureListener { _, reason ->
            if (active.get()) log(when (reason) {
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> "ASSOCIATION"
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> "AUTHENTICATION"
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> "IP_PROVISIONING"
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> "NOT_FOUND"
                WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> "NO_RESPONSE"
                else -> "UNKNOWN"
            })
        }
        try {
            radio.addLocalOnlyConnectionFailureListener(context.mainExecutor, listener)
        } catch (_: RuntimeException) {
            // Diagnostics must not prevent a connection on restricted head units.
            active.set(false)
            return {}
        }
        return {
            if (active.getAndSet(false)) {
                try {
                    radio.removeLocalOnlyConnectionFailureListener(listener)
                } catch (_: RuntimeException) {
                    // The platform Wi-Fi service can disappear during shutdown.
                }
            }
        }
    }
}
