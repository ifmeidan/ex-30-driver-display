package com.ex30companion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PiAccessPointTest {
    private fun ap(
        caps: String? = "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]",
        mac: String? = "b8:27:eb:12:34:56",
        us: Long = 45_000_000L,
        dbm: Int = -50,
    ) = PiAccessPoint(mac, caps, us, dbm)

    private fun pick(vararg scans: PiAccessPoint, secured: Boolean = true, since: Long = 30_000L) =
        selectPiAccessPoint(scans.toList(), secured, nowMs = 50_000L, sinceMs = since)

    @Test fun acceptsWpa2AndTransitionNetworksOnlyWithPsk() {
        for (caps in listOf("[WPA2-PSK-CCMP][ESS]", "[RSN-PSK-CCMP][ESS]",
            "[RSN-PSK+SAE-CCMP][ESS][MFPC]", "[WPA2-PSK-CCMP][RSN-SAE+PSK-CCMP][ESS]")) {
            val candidate = ap(caps)
            assertSame(caps, candidate, pick(candidate))
            assertNull(caps, pick(candidate, secured = false))
        }
        for (caps in listOf(null, "", "[WEP][ESS]", "[WPA-PSK-TKIP][ESS]", "[RSN-SAE-CCMP][ESS]",
            "[RSN-EAP-CCMP][ESS]", "[RSN-OWE-CCMP][ESS]", "[OWE_TRANSITION][ESS]", "[ESS][UNKNOWN]")) {
            assertNull(caps, pick(ap(caps)))
            assertNull(caps, pick(ap(caps), secured = false))
        }
    }

    @Test fun openProfileRequiresRecognizedOpenInfrastructure() {
        for (caps in listOf("[ESS]", "[ESS][WPS]", "[WPS][ESS]")) {
            val candidate = ap(caps)
            assertSame(candidate, pick(candidate, secured = false))
            assertNull(pick(candidate))
        }
        assertNull(pick(ap("[WPS]"), ap("[IBSS]"), secured = false))
    }

    @Test fun ignoresRedactedMalformedAndGroupAddresses() {
        for (mac in listOf(null, "", "00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff",
            "01:02:03:04:05:06", "B9:27:EB:12:34:56", "12:34:56:78:9A", "12:34:56:78:9A:ZZ")) {
            assertNull(mac, pick(ap(mac = mac)))
        }
    }

    @Test fun choosesStrongestFreshUsableCandidateSinceStart() {
        val best = ap(mac = "BE:27:EB:12:34:56", us = 35_000_000L, dbm = -40)
        assertSame(best, pick(ap(), best, ap(us = 34_999_999L, dbm = -10),
            ap(us = 50_000_001L, dbm = -20), ap("[ESS]", dbm = -10)))
        assertNull(pick(best, since = 35_001L))
        assertSame(best, pick(best, since = 35_000L))
        assertNull(pick())
        assertFalse(best.toString().contains("BE:27:EB"))
    }
}
