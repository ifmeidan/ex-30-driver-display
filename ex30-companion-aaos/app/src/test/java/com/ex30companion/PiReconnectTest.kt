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
    private val loop = PiReconnect(
        schedule = { task, delay -> pending.add(Task(now + delay, task)) },
        remove = { task -> pending.removeIf { it.job === task } },
        scan = { scans.add(now) },
        checkRoute = { checks.add(now) },
        request = { attempts.add(now to it); result },
        log = {},
        nowMs = { now },
    )

    private fun to(at: Long) {
        while (pending.isNotEmpty() && pending.first().at <= at) {
            val task = pending.remove()
            now = task.at
            task.job.run()
        }
        now = at
    }

    private fun ap() = PiAccessPoint("ba:27:eb:12:34:56", "[ESS]", now * 1_000, -54)

    @Test fun wakeAndRepeatedScansNeverOpenAPicker() {
        loop.start()
        loop.start(0)
        to(250)
        assertTrue(attempts.isEmpty())
        to(30_000)
        loop.found(ap())
        to(75_000)
        loop.found(ap())
        to(195_000)
        assertEquals(listOf(30_000L,75_000L,120_000L,165_000L), scans)
        assertEquals(listOf(30_000L,75_000L), checks)
        assertTrue(attempts.isEmpty())
        loop.associationChanged(true)
        assertTrue(pending.isEmpty())
        to(445_000)
        assertEquals(4, scans.size)
    }

    @Test fun initialAutoJoinStopsScansAndLossRestartsOnlyDiscovery() {
        loop.start()
        to(100)
        loop.associationChanged(true)
        to(75_000)
        assertFalse(loop.connectNow(true, true))
        assertTrue(scans.isEmpty())
        loop.associationChanged(false)
        to(150_000)
        assertTrue(attempts.isEmpty())
        assertEquals(listOf(105_000L, 150_000L), scans)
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
        assertEquals(4, scans.size)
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
            assertEquals(listOf(lost + 30_000L, lost + 75_000L), scans.takeLast(2))
        }
        assertEquals(2, attempts.size)
        assertEquals(4, scans.size)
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
}
