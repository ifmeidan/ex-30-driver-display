package com.ex30companion

import android.app.Activity
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiSaveResultTest {
    @Test fun aPositiveActivityResultAloneDoesNotProvePersistence() {
        assertEquals(WifiSaveResult.MISSING, WifiSaveResult.from(Activity.RESULT_OK, null))
        assertEquals(WifiSaveResult.MISSING, WifiSaveResult.from(Activity.RESULT_OK, emptyList()))
        assertEquals(WifiSaveResult.UNEXPECTED, WifiSaveResult.from(Activity.RESULT_OK, listOf(0, 0)))
        assertEquals(WifiSaveResult.UNEXPECTED, WifiSaveResult.from(Activity.RESULT_OK, listOf(999)))
        assertEquals(WifiSaveResult.UNEXPECTED, WifiSaveResult.from(123, listOf(Settings.ADD_WIFI_RESULT_SUCCESS)))
        assertEquals(WifiSaveResult.CANCELED,
            WifiSaveResult.from(Activity.RESULT_CANCELED, listOf(Settings.ADD_WIFI_RESULT_SUCCESS)))
    }

    @Test fun distinguishPlatformOutcomesForOneNetwork() {
        assertEquals(WifiSaveResult.SAVED,
            WifiSaveResult.from(Activity.RESULT_OK, listOf(Settings.ADD_WIFI_RESULT_SUCCESS)))
        assertEquals(WifiSaveResult.ALREADY_EXISTS,
            WifiSaveResult.from(Activity.RESULT_OK, listOf(Settings.ADD_WIFI_RESULT_ALREADY_EXISTS)))
        assertEquals(WifiSaveResult.FAILED,
            WifiSaveResult.from(Activity.RESULT_OK, listOf(Settings.ADD_WIFI_RESULT_ADD_OR_UPDATE_FAILED)))
    }
}
