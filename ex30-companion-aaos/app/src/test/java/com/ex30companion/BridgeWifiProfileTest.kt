package com.ex30companion

import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeWifiProfileTest {
    @Test fun namedProfileRequiresExactVisibleSsid() {
        assertTrue(matchesSavedWifi("Display Pi ", false, "\"Display Pi \"", WifiInfo.SECURITY_TYPE_OPEN))
        for (reported in listOf(null, WifiManager.UNKNOWN_SSID, "\"Display Pi\"", "\"display Pi \"")) {
            assertFalse(matchesSavedWifi("Display Pi ", false, reported, WifiInfo.SECURITY_TYPE_OPEN))
        }
    }

    @Test fun sameNameKeepsTheSavedSecurityRequirement() {
        for (security in listOf(WifiInfo.SECURITY_TYPE_PSK, WifiInfo.SECURITY_TYPE_SAE)) {
            assertTrue(matchesSavedWifi("Pi", true, "\"Pi\"", security))
            assertFalse(matchesSavedWifi("Pi", false, "\"Pi\"", security))
        }
        for (security in listOf(WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_OWE)) {
            assertTrue(matchesSavedWifi("Pi", false, "\"Pi\"", security))
            assertFalse(matchesSavedWifi("Pi", true, "\"Pi\"", security))
        }
        assertFalse(matchesSavedWifi("Pi", true, "\"Pi\"", WifiInfo.SECURITY_TYPE_UNKNOWN))
        assertFalse(matchesSavedWifi("Pi", false, "\"Pi\"", WifiInfo.SECURITY_TYPE_UNKNOWN))
    }

    @Test fun namedProfileKeepsAnAlreadyVerifiedNetworkAcrossOtherCallbacks() {
        val networks = WifiRouteCandidates<String>(bestOnly = false)
        networks.observed("other", BridgeWifi.Status.SSID_HIDDEN)
        networks.blocked("other", false)
        assertNull(networks.select(null))
        assertEquals(BridgeWifi.Status.SSID_HIDDEN, networks.waitingStatus())

        networks.observed("pi", BridgeWifi.Status.AVAILABLE)
        assertNull(networks.select(null)) // Android has not yet reported this app's access.
        networks.blocked("pi", false)
        assertEquals("pi", networks.select(null))
        networks.observed("other", BridgeWifi.Status.AVAILABLE)
        assertEquals("pi", networks.select("pi"))

        networks.blocked("pi", true)
        assertEquals("other", networks.select("pi"))
        networks.lost("other")
        assertNull(networks.select("pi"))
        networks.blocked("pi", false)
        assertEquals("pi", networks.select(null))
        networks.observed("pi", BridgeWifi.Status.REQUESTING) // The SSID or security changed.
        assertNull(networks.select("pi"))
    }

    @Test fun hostOnlyBestMatchReplacementDiscardsTheOldRouteWithoutAnOnLost() {
        val networks = WifiRouteCandidates<String>(bestOnly = true)
        networks.observed("old", BridgeWifi.Status.AVAILABLE)
        networks.blocked("old", false)
        assertEquals("old", networks.select(null))

        networks.observed("new", BridgeWifi.Status.AVAILABLE)
        assertNull(networks.select("old"))
        networks.blocked("new", false)
        networks.blocked("old", false)
        networks.lost("old")
        assertEquals("new", networks.select(null))

        networks.lost("new")
        assertNull(networks.select("new"))
        assertEquals(BridgeWifi.Status.REQUESTING, networks.waitingStatus())
    }

    @Test fun scanEligibilityReflectsTheCurrentPiAssociation() {
        val networks = WifiRouteCandidates<String>(bestOnly = false)
        networks.observed("other", BridgeWifi.Status.REQUESTING)
        assertFalse(networks.hasMatchingNetwork())
        networks.observed("pi", BridgeWifi.Status.AVAILABLE)
        assertTrue(networks.hasMatchingNetwork()) // Even before route binding and TCP hello.
        networks.lost("pi") // The Pi briefly connected, then dropped before the wake timer fired.
        assertFalse(networks.hasMatchingNetwork())
    }
}
