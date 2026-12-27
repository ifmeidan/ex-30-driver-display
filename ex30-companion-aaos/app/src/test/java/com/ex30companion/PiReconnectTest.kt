package com.ex30companion

import org.junit.Assert.*
import org.junit.Test
import java.util.PriorityQueue

class PiReconnectTest {
    private data class Task(val at: Long, val job: Runnable)
    private val pending = PriorityQueue<Task>(compareBy { it.at })
    private var now = 0L
    private val scans = mutableListOf<Long>()
    private val attempts = mutableListOf<Pair<Long, PiAccessPoint?>>()
    private var result = true
    private val checks = mutableListOf<Long>()
    private val loop = watcher()
    private fun watcher() = PiReconnect(
        schedule = { task, delay ->
            assertTrue("negative scan delay", delay >= 0)
            pending.add(Task(now + delay, task))
        },
        remove = { task -> pending.removeIf { it.job === task } },
        scan = { scans.add(now) },
        checkRoute = { checks.add(now) },
        request = { attempts.add(now to it); result },
        log = {},
        nowMs = { now },
    )

    private fun to(at: Long) {
        while (pending.isNotEmpty() && pending.peek().at <= at) {
            val task = pending.remove()
            now = maxOf(now, task.at)
            task.job.run()
            check(pending.isEmpty() || pending.peek().at > now) { "Scan rescheduled at a past deadline" }
        }
        now = at
    }

    private fun ap() = PiAccessPoint("ba:27:eb:12:34:56", "[ESS]", now * 1_000, -54)

    @Test fun wakeAndRepeatedScansNeverOpenAPicker() {
        loop.start()
        to(19_999)
        loop.start()
        assertTrue(scans.isEmpty())
        assertTrue(attempts.isEmpty())
        to(20_000)
        loop.found(ap())
        to(30_000)
        loop.found(ap())
        to(300_000)
        assertEquals(listOf(20_000L, 30_000L, 60_000L, 120_000L, 165_000L, 210_000L, 255_000L, 300_000L), scans)
        assertEquals(listOf(20_000L, 30_000L), checks)
        assertTrue(attempts.isEmpty())
        loop.associationChanged(true)
        assertTrue(pending.isEmpty())
        to(445_000)
        assertEquals(8, scans.size)
    }

    @Test fun lateRegistrationUsesWakeTimeForAllDeadlines() {
        to(1_007_500)
        loop.start(elapsedMs = 7_500L)
        to(1_019_999)
        assertTrue(scans.isEmpty())
        to(1_165_000)
        assertEquals(listOf(1_020_000L, 1_030_000L, 1_060_000L, 1_120_000L, 1_165_000L), scans)
    }

    @Test fun overdueStartupScansOnlyOnceBeforeNextWakeDeadline() {
        to(37_000)
        loop.start(elapsedMs = 37_000L)
        to(165_000)
        assertEquals(listOf(37_000L, 60_000L, 120_000L, 165_000L), scans)
        assertTrue(attempts.isEmpty())
    }

    @Test fun blockedHandlerCoalescesMissedDeadlinesWithoutShiftingTheSchedule() {
        loop.start()
        now = 60_000L // Dispatch the first callback exactly when the third was due.
        to(120_000)
        assertEquals(listOf(60_000L, 120_000L), scans)
        now = 240_000L // Both 165 and 210 have passed by the next dispatch.
        to(300_000)
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 255_000L, 300_000L), scans)
        assertEquals(1, pending.size)
        assertTrue(attempts.isEmpty())
    }

    @Test fun initialAutoJoinStopsScansAndLossRestartsOnlyDiscovery() {
        loop.start()
        to(100)
        loop.associationChanged(true)
        to(75_000)
        assertFalse(loop.connectNow(true, true))
        assertTrue(scans.isEmpty())
        loop.associationChanged(false)
        to(92_000)
        loop.associationChanged(false) // A repeated notification must not postpone the first scan.
        to(285_000)
        assertTrue(attempts.isEmpty())
        assertEquals(listOf(95_000L, 105_000L, 135_000L, 195_000L, 240_000L, 285_000L), scans)
    }

    @Test fun rejoinInvalidatesQueuedCallbackAndNextLossStartsANewSchedule() {
        loop.start()
        to(122_000)
        val stale = pending.single()
        loop.associationChanged(true)
        to(160_000)
        loop.associationChanged(false)
        to(165_000)
        stale.job.run()
        to(220_000)
        assertEquals(listOf(20_000L, 30_000L, 60_000L, 120_000L, 180_000L, 190_000L, 220_000L), scans)
        assertEquals(1, pending.size)
        assertTrue(attempts.isEmpty())
    }

    @Test fun singleClickRequiresParkAndInteractiveDisplay() {
        loop.start()
        assertFalse(loop.connectNow(false, true))
        assertFalse(loop.connectNow(true, false))
        assertTrue(loop.connectNow(true, true))
        assertFalse(loop.connectNow(true, true))
        to(31_000)
        loop.found(ap())
        assertFalse(loop.connectNow(true, true))
        assertEquals(listOf(0L to null), attempts)
        assertEquals(listOf(31_000L), checks)
    }

    @Test fun denialCancellationOrTimeoutDoesNotRetryEvenAfterAnotherMatch() {
        loop.start()
        assertTrue(loop.connectNow(true, true))
        to(90_000)
        loop.requestEnded()
        to(195_000)
        val fresh = ap()
        loop.found(fresh)
        loop.start()
        assertEquals(1, attempts.size)
        assertTrue(loop.connectNow(true, true))
        assertSame(fresh, attempts.last().second)
        assertEquals(2, attempts.size)
    }

    @Test fun staleMatchIsNotPinnedAndFailedSubmissionDoesNotRetry() {
        result = false
        loop.start()
        to(1_500)
        loop.found(ap())
        to(45_000)
        assertFalse(loop.connectNow(true, true))
        assertNull(attempts.last().second)
        to(195_000)
        assertEquals(1, attempts.size)
        assertEquals(5, scans.size)
    }

    @Test fun disconnectRequiresNewClickInEitherCallbackOrder() {
        loop.start()
        for (observerFirst in listOf(true, false)) {
            assertTrue(loop.connectNow(true, true))
            loop.associationChanged(true)
            val lost = now
            if (observerFirst) loop.associationChanged(false) else loop.requestEnded()
            if (observerFirst) loop.requestEnded() else loop.associationChanged(false)
            to(lost + 75_000L)
            assertEquals(listOf(lost + 20_000L, lost + 30_000L, lost + 60_000L), scans.takeLast(3))
        }
        assertEquals(2, attempts.size)
        assertEquals(6, scans.size)
    }

    @Test fun sleepingOrChangingProfileInvalidatesLateCallbacks() {
        loop.start()
        val queued = pending.toList()
        loop.stop()
        queued.forEach { it.job.run() }
        loop.start()
        loop.requestEnded()
        loop.associationChanged(false)
        loop.found(ap())
        assertFalse(loop.connectNow(true, true))
        to(200_000)
        assertTrue(scans.isEmpty())
        assertTrue(checks.isEmpty())
        assertTrue(attempts.isEmpty())
        assertTrue(pending.isEmpty())
    }

    @Test fun restoringObserverDoesNotRepeatTheFirstSlotOrExhaustQuota() {
        loop.start()
        to(21_000)
        loop.stop()
        to(23_500)
        val resumed = watcher()
        resumed.start(elapsedMs = now, lastScanOffsetMs = scans.last())
        to(120_000)
        assertEquals(listOf(20_000L, 30_000L, 60_000L, 120_000L), scans)
        val guard = WifiScanBudget()
        scans.forEach { assertTrue(guard.reserve(it, false)) }
        resumed.associationChanged(true)
        to(125_000)
        resumed.associationChanged(false)
        to(145_000)
        assertEquals(145_000L, scans.last())
    }

    @Test fun restoreAfterMultipleMissedSlotsCatchesUpOnce() {
        loop.start()
        to(22_000)
        loop.stop()
        to(83_000)
        val resumed = watcher()
        resumed.start(elapsedMs = now, lastScanOffsetMs = scans.last())
        to(165_000)
        assertEquals(listOf(20_000L, 83_000L, 120_000L, 165_000L), scans)
    }
}
