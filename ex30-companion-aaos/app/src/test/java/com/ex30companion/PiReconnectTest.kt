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
    private var result = PiReconnect.Result.SUBMITTED
    private val loop = PiReconnect(
        schedule = { task, delay -> pending.add(Task(now + delay, task)) },
        remove = { task -> pending.removeIf { it.job === task } },
        scan = { scans.add(now) },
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

    @Test fun savedRequestStartsImmediatelyAndPendingSelectionSurvivesPeriodicScans() {
        loop.start()
        loop.start(0)
        to(250)
        assertEquals(listOf(250L to null), attempts)
        to(30_000)
        loop.found(ap())
        to(195_000)
        assertEquals(listOf(30_000L,75_000L,120_000L,165_000L), scans)
        assertEquals(1, attempts.size)
        loop.associationChanged(true)
        assertTrue(pending.isEmpty())
        to(445_000)
        assertEquals(4, scans.size)
    }

    @Test fun initialAutoJoinCancelsPendingRequestAndBothTimers() {
        loop.start()
        to(100)
        loop.associationChanged(true)
        to(75_000)
        assertTrue(attempts.isEmpty())
        assertTrue(scans.isEmpty())
        loop.associationChanged(false)
        to(150_000)
        assertEquals(listOf(75_250L), attempts.map { it.first })
        assertEquals(listOf(105_000L, 150_000L), scans)
    }

    @Test fun firstFailureAndRepeatedFailuresNeverPauseUntilNextWake() {
        result = PiReconnect.Result.FAILED
        loop.start()
        to(200_000)
        assertEquals(listOf(250L,10_250L,30_250L,75_250L,120_250L,165_250L), attempts.map { it.first })
        assertEquals(listOf(30_000L,75_000L,120_000L,165_000L), scans)
    }

    @Test fun freshScanCanAccelerateRetryWithoutAvoidingCooldown() {
        loop.start()
        to(2_000)
        loop.requestEnded(lost = false)
        to(4_000)
        val seen = ap()
        loop.found(seen)
        to(11_999)
        assertEquals(1,attempts.size)
        to(12_000)
        assertSame(seen,attempts.last().second)
        loop.requestEnded(lost = false)
        to(30_100)
        loop.found(ap())
        to(30_101)
        assertEquals(30_100L, attempts.last().first)
        to(75_000)
        assertEquals(listOf(30_000L,75_000L), scans)
    }

    @Test fun newMatchAfterSeveralMissesDoesNotWaitForAnotherScheduledScan() {
        result = PiReconnect.Result.FAILED
        loop.start()
        to(194_999)
        result = PiReconnect.Result.SUBMITTED
        val seen = ap()
        loop.found(seen)
        to(195_000)
        assertSame(seen, attempts.last().second)
        assertEquals(194_999L, attempts.last().first)
        to(240_000)
        assertEquals(7, attempts.size)
    }

    @Test fun staleScanAddressExpiresWhileRequestIsPending() {
        loop.start()
        to(1_500)
        loop.found(ap())
        to(45_000)
        loop.requestEnded(lost = false)
        to(55_000)
        assertNull(attempts.last().second)
    }

    @Test fun leavingParkDefersPickerButKeepsScanCadence() {
        result = PiReconnect.Result.DEFERRED
        loop.start()
        to(31_000)
        loop.found(ap())
        to(50_000)
        assertEquals(1, attempts.size)
        result = PiReconnect.Result.SUBMITTED
        loop.resumeDiscovery()
        to(50_001)
        assertEquals(2, attempts.size)
        loop.requestEnded(lost = false, waitForPark = true)
        to(120_000)
        assertEquals(2, attempts.size)
        assertEquals(listOf(30_000L,75_000L,120_000L), scans)
        loop.resumeDiscovery()
        to(120_001)
        assertEquals(3, attempts.size)
    }

    @Test fun disconnectRestartsTheSameScheduleInEitherCallbackOrder() {
        loop.start()
        to(1_000)
        for (observerFirst in listOf(true, false)) {
            loop.associationChanged(true)
            val lost = now
            if (observerFirst) loop.associationChanged(false) else loop.requestEnded(true)
            if (observerFirst) loop.requestEnded(true) else loop.associationChanged(false)
            to(lost + 300)
            assertEquals(lost + 250L, attempts.last().first)
            to(lost + 75_000L)
            assertEquals(listOf(lost + 30_000L, lost + 75_000L), scans.takeLast(2))
        }
        assertEquals(3, attempts.size)
        assertEquals(4, scans.size)
    }

    @Test fun sleepingOrChangingProfileInvalidatesLateCallbacks() {
        loop.start()
        val queued = pending.toList()
        loop.stop()
        queued.forEach { it.job.run() }
        loop.start()
        loop.resumeDiscovery()
        loop.requestEnded(false)
        loop.associationChanged(false)
        loop.found(ap())
        to(200_000)
        assertTrue(scans.isEmpty())
        assertTrue(attempts.isEmpty())
        assertTrue(pending.isEmpty())
    }
}
