package com.ex30companion

import org.junit.Assert.*
import org.junit.Test

class BleReconnectTest {
    @Test fun rapidRefreshesAndShortFailedScansRespectRollingWindow() {
        val budget = BleScanBudget()
        val starts = mutableListOf<Long>()
        // Repeated callers can ask before a previous delay is over. Denied attempts
        // never spend an additional slot or postpone an already admissible start.
        for (ms in 0L..130_000L step 100) {
            if (budget.reserve(ms) == 0L) {
                starts.add(ms)
                assertTrue(starts.count { ms - it < 31_000L } <= 5)
            }
        }
        assertEquals(listOf(0L, 2000L, 4000L, 6000L, 8000L, 31000L), starts.take(6))
        assertEquals(0L, budget.reserve(200_000))
    }

    @Test fun platformThrottleIsRespectedEvenAfterSettingsRefresh() {
        val budget = BleScanBudget()
        budget.reserve(0)
        budget.throttled(100)
        assertEquals(30_999L, budget.reserve(101))
        assertEquals(1L, budget.reserve(31_099))
        assertEquals(0L, budget.reserve(31_100))
    }

    @Test fun onlyFirstAuthenticatedExchangeAndActualLossStartANewTimer() {
        val logs = mutableListOf<String>()
        var ms = 1000L
        val reportPositions = mutableListOf<Int>()
        val timing = BleLinkTiming("wake", { ms }, logs::add) { reportPositions.add(logs.size) }
        timing.begin()
        ms += 8_000
        timing.failed("scan timeout", 1_000)
        ms += 1_000
        timing.begin()
        ms += 115
        timing.authenticated(517)
        repeat(20) {
            ms += 1_000
            timing.authenticated(517)
        }
        assertEquals(3, logs.size)
        assertTrue(logs[1].contains("after 8000 ms"))
        assertTrue(logs[2].contains("9115 ms from wake"))
        assertTrue(logs[2].contains("attempt 2 in 115 ms"))
        timing.failed("GATT interrupted", 1_000)
        assertTrue(logs[3].contains("connected 20000 ms"))
        ms += 1000
        timing.begin()
        ms += 250
        timing.authenticated(247)
        assertTrue(logs[4].contains("1250 ms from link loss"))
        assertTrue(logs[4].contains("attempt 1 in 250 ms"))
        assertEquals(listOf(2, 4), reportPositions)
    }

    @Test fun longAbsencesDoNotFloodTheSharedLog() {
        val logs = mutableListOf<String>()
        val timing = BleLinkTiming("startup", { 42L }, logs::add)
        repeat(30) {
            timing.begin()
            timing.failed("scan timeout", 5000)
        }
        assertEquals(7, logs.size)
        assertTrue(logs.first().contains("startup"))
        assertTrue(logs.last().contains("attempt 30"))
    }

    @Test fun retriesKeepBalancedForThreeMinutesFromActualFirstScan() {
        var ms = 0L
        val logs = mutableListOf<String>()
        val timing = BleLinkTiming("startup", { ms }, logs::add)
        timing.begin()
        ms = 210_000
        timing.failed("radio unavailable", 1000)
        ms += 1000
        repeat(14) {
            timing.begin()
            assertTrue(timing.startScan(false))
            ms += 8_000
            timing.failed("scan timeout", 5_000)
            ms += 4_000
        }
        assertEquals(14, logs.count { it.contains("requested BALANCED") })
        ms = 211_000 + 179_999L
        timing.begin()
        assertTrue(timing.startScan(false))
        ms++
        timing.failed("interrupted", 0)
        timing.begin()
        assertFalse(timing.startScan(false))
        ms += 500
        timing.matched()
        ms += 135
        timing.gattConnected()
        ms += 2_100
        timing.authenticated(517)
        val entry = logs.last()
        assertTrue(entry.contains("requested LOW_POWER"))
        assertTrue(entry.contains("match in 500 ms"))
        assertTrue(entry.contains("GATT connected in 135 ms"))
        assertTrue(entry.contains("in 2735 ms"))
        ms += 600_000
        timing.failed("GATT interrupted", 1000)
        ms += 1000
        timing.begin()
        assertTrue(timing.startScan(false))
        ms += 975
        timing.failed("scan timeout", 2_000)
        assertTrue(logs.last().contains("attempt 1"))
        assertTrue(logs.last().contains("scan +1000 ms"))
        assertFalse(logs.last().contains("match in"))
    }

    @Test fun powerSaverHasPriorityAndNeverExtendsTheBalancedWindow() {
        var ms = 0L
        val logs = mutableListOf<String>()
        val timing = BleLinkTiming("wake", { ms }, logs::add)
        timing.begin()
        assertFalse(timing.startScan(true))
        ms += 8_000
        timing.failed("scan timeout", 1_000)
        assertTrue(logs.last().contains("power saver"))
        ms += 1_000
        timing.begin()
        assertTrue(timing.startScan(false))
        ms = 180_000
        timing.begin()
        assertFalse(timing.startScan(false))
    }

    @Test fun repeatedMissesAfterInitialWindowDoNotFloodLog() {
        var ms = 0L
        val logs = mutableListOf<String>()
        val timing = BleLinkTiming("settings", { ms }, logs::add)
        repeat(60) {
            timing.begin()
            timing.startScan(false)
            ms += 8_000L
            timing.failed("scan timeout", 5_000L)
            ms += 5_000L
        }
        assertEquals(14, logs.count { it.contains("requested BALANCED") })
        assertEquals(5, logs.count { it.contains("requested LOW_POWER") })
    }
}
