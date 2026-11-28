package com.ex30companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeStartupAttemptsTest {
    @Test fun automaticWakeHasSevenAttemptsAndStops() {
        val wakeAt = 123_456L
        val window = BridgeStartupAttempts(wakeAt, userInitiated = false)
        val elapsed = generateSequence(window.firstAtMs, window::nextAfter).map { it - wakeAt }.toList()
        assertEquals(listOf(15_000L, 20_000L, 25_000L, 30_000L, 35_000L, 40_000L, 45_000L), elapsed)
        assertNull(window.nextAfter(wakeAt + 70_000L))
    }

    @Test fun aLateRouteAndSlowConnectionsUseTheOriginalClock() {
        val window = BridgeStartupAttempts(0, userInitiated = false)
        assertEquals(15_000L, window.nextAfter(9_000L))
        assertEquals(30_000L, window.nextAfter(26_700L))
        assertEquals(45_000L, window.nextAfter(44_999L))
        assertNull(window.nextAfter(45_000L))
        assertFalse(window.hasExpired(45_000L))
        assertTrue(window.hasExpired(45_001L))
    }

    @Test fun manualConnectStartsImmediatelyAndHasItsOwnBoundedWindow() {
        val manual = BridgeStartupAttempts(66_000, userInitiated = true)
        val deadlines = generateSequence(manual.firstAtMs, manual::nextAfter).toList()
        assertEquals(66_000L, deadlines.first())
        assertEquals(96_000L, deadlines.last())
        assertEquals(7, deadlines.size)
    }
}
