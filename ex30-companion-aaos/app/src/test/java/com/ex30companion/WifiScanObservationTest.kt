package com.ex30companion

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiScanObservationTest {
    @Test fun distinguishesAnEmptyListFromAMissingOrPreviouslySeenPi() {
        assertEquals("empty result list", describeScan(0, null, 42_000L))
        assertEquals("1 AP · Pi name absent", describeScan(1, null, 42_000L))
        assertEquals("3 APs · Pi name absent", describeScan(3, null, 42_000L))
        assertEquals("3 APs · Pi name seen 7 s ago", describeScan(3, 35_000_000L, 42_000L))
        assertEquals("3 APs · Pi name seen, age unknown", describeScan(3, 0L, 42_000L))
    }
}
