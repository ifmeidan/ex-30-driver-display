package com.ex30companion

import android.app.Activity
import android.provider.Settings

/** One submitted network requires one explicit platform result. A current
 * connection is independent of whether the car saved that network. */
internal enum class WifiSaveResult(val diagnostic: String) {
    SAVED("saved or updated"),
    ALREADY_EXISTS("already exists"),
    FAILED("add/update failed"),
    CANCELED("canceled · save unconfirmed"),
    MISSING("OK without a network result · save unconfirmed"),
    UNEXPECTED("unexpected result · save unconfirmed");

    companion object {
        fun from(activityCode: Int, outcomes: List<Int>?): WifiSaveResult {
            if (activityCode == Activity.RESULT_CANCELED) return CANCELED
            if (activityCode != Activity.RESULT_OK) return UNEXPECTED
            if (outcomes.isNullOrEmpty()) return MISSING
            return when (outcomes.singleOrNull()) {
                Settings.ADD_WIFI_RESULT_SUCCESS -> SAVED
                Settings.ADD_WIFI_RESULT_ALREADY_EXISTS -> ALREADY_EXISTS
                Settings.ADD_WIFI_RESULT_ADD_OR_UPDATE_FAILED -> FAILED
                else -> UNEXPECTED
            }
        }
    }
}
