package com.ex30companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

/** Pi credentials and transport selections live in the unlocked driver's private storage. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // A delayed LOCKED_BOOT_COMPLETED can arrive after unlock on AAOS. Otherwise wait
        // for BOOT_COMPLETED so the service can read the profile before starting any link.
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!shouldStartBridgeAtBoot(intent.action, unlocked)) return
        WifiDebugLog.record(context, "AAOS boot event · Android uptime ${android.os.SystemClock.elapsedRealtime() / 1000} s")
        try {
            BridgeService.start(context)
        } catch (error: RuntimeException) {
            WifiDebugLog.record(context, "Boot service start failed · ${error.javaClass.simpleName}")
            // A head unit can disallow foreground starts during boot. The host also starts it.
        }
    }
}

internal fun shouldStartBridgeAtBoot(action: String?, unlocked: Boolean): Boolean =
    unlocked && (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED)
