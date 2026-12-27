package com.ex30companion

import org.junit.Assert.*
import org.junit.Test

class WifiScanBudgetTest {
    @Test fun acceptsNormalCadenceAndGuardsAgainstRapidNetworkChanges() {
        val budget = WifiScanBudget()
        val times = listOf(20_000L, 30_000L, 60_000L) + (0..20).map { 120_000L + it * 45_000L }
        for (time in times) assertTrue(budget.reserve(time, false))
        val fast = WifiScanBudget()
        for (n in 0..3) assertTrue(fast.reserve(30_000L * n, false))
        assertFalse(fast.reserve(120_000L, false))
        assertTrue(fast.reserve(121_000L, false))
        assertTrue(fast.reserve(130_000L, true))
        assertFalse(fast.reserve(1_930_000L, true))
        assertTrue(fast.reserve(1_931_000L, true))
    }

    @Test fun firstTcpAndBleShareWakeBaseAndIgnoreRepeatStartsAndLateResults() {
        val t = WakeMeasurements()
        assertTrue(t.wake(3000))
        assertEquals(1100L,t.tcp(4100))
        assertFalse(t.wake(8000))
        assertEquals(200813L,t.ble(203813))
        assertNull(t.ble(208000))
        assertNull(t.tcp(209000))
        assertEquals(1100L,t.tcpMs)
        assertEquals(200813L,t.bleMs)
        t.sleep()
        assertNull(t.elapsed(210000))
        assertNull(t.ble(212000))
        assertTrue(t.wake(220000))
        assertNull(t.tcpMs)
        assertEquals(680L,t.ble(220680))
    }

    @Test fun observingAConnectionWhilePickerIsOpenDoesNotStartAnEarlyTimeout() {
        assertEquals(PiRouteStep.PENDING, piRouteStep(null, "observed"))
        assertEquals(PiRouteStep.PENDING, piRouteStep<String>(null, null))
        assertEquals(PiRouteStep.VERIFIED, piRouteStep("observed", "observed"))
    }

    @Test fun afterAndroidSelectionOnlyTheSameVerifiedRouteCanComplete() {
        assertEquals(PiRouteStep.VERIFY, piRouteStep("requested", null))
        assertEquals(PiRouteStep.VERIFY, piRouteStep("requested", "other"))
        assertEquals(PiRouteStep.VERIFIED, piRouteStep("requested", "requested"))
    }
}
