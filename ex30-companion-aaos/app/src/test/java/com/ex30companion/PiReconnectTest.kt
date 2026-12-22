package com.ex30companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PiReconnectTest {
    private val pi = PiAccessPoint("ba:27:eb:12:34:56", "[ESS]", 1_000L, -40)
    private var pending: Runnable? = null
    private var delayMs = 0L
    private var scans = 0
    private var accepted = true
    private val requests = mutableListOf<PiAccessPoint>()
    private val loop = PiReconnect(
        schedule = { task, delay ->
            assertNull("Overlapping timers", pending)
            pending = task
            delayMs = delay
        },
        remove = { task -> assertSame(pending, task); pending = null },
        scan = { scans++ },
        request = { requests.add(it); accepted },
        log = {},
    )

    private fun fire(expectedMs: Long) {
        val task = checkNotNull(pending)
        assertEquals(expectedMs, delayMs)
        pending = null
        task.run()
    }

    @Test fun repeatedStartKeepsOneTimerAndUnansweredScansBackOff() {
        loop.start(30_000L)
        val initial = pending
        loop.start(0L)
        assertSame(initial, pending)
        for (wait in listOf(30_000L, 45_000L, 90_000L, 180_000L, 300_000L, 300_000L)) fire(wait)
        initial!!.run()
        assertEquals(6, scans)
        assertTrue(requests.isEmpty())
    }

    @Test fun delayedResultThenAutoJoinCancelsRetryAndGraceUntilLinkLoss() {
        loop.start(30_000L)
        fire(30_000L)
        val retry = pending!!
        loop.found(pi)
        val grace = pending!!
        assertEquals(5_000L, delayMs)
        loop.associationChanged(true)
        loop.found(pi)
        loop.start(0L)
        assertNull(pending)
        loop.associationChanged(false)
        retry.run()
        grace.run()
        assertTrue(requests.isEmpty())
        assertEquals(1, scans)
        fire(10_000L)
        fire(45_000L)
    }

    @Test fun passiveMatchDoesNotExtendGraceOrDuplicateAnOutstandingRequest() {
        loop.start(30_000L)
        val initial = pending!!
        loop.found(pi)
        val grace = pending
        loop.found(pi)
        assertSame(grace, pending)
        initial.run()
        assertEquals(0, scans)
        fire(5_000L)
        loop.found(pi)
        loop.start(0L)
        assertFalse(loop.lookingForPi)
        assertNull(pending)
        assertEquals(listOf(pi), requests)
        loop.requestEnded(lost = false)
        loop.requestEnded(lost = false)
        fire(45_000L)
    }

    @Test fun requestSubmissionFailureReturnsToDiscovery() {
        accepted = false
        loop.start(30_000L)
        loop.found(pi)
        fire(5_000L)
        assertTrue(loop.lookingForPi)
        fire(45_000L)
        assertEquals(1, scans)
    }

    @Test fun exactLinkLossRestartsOnceInEitherCallbackOrder() {
        loop.start(30_000L)
        for (observerFirst in listOf(true, false)) {
            loop.found(pi)
            fire(5_000L)
            loop.associationChanged(true)
            if (observerFirst) loop.associationChanged(false) else loop.requestEnded(lost = true)
            assertNull(pending)
            if (observerFirst) loop.requestEnded(lost = true) else loop.associationChanged(false)
            fire(10_000L)
        }
        assertEquals(2, scans)
        assertEquals(2, requests.size)
    }

    @Test fun returnToParkReplacesSlowScanAndNeverInterruptsPendingConsent() {
        loop.start(30_000L)
        fire(30_000L)
        val stale = pending!!
        loop.resumeDiscovery()
        stale.run()
        fire(2_000L)
        loop.found(pi)
        loop.resumeDiscovery()
        fire(5_000L)
        loop.resumeDiscovery()
        assertNull(pending)
        assertEquals(2, scans)
        loop.requestEnded(lost = false)
        fire(45_000L)
    }

    @Test fun stopInvalidatesPendingWorkAndLateCallbacks() {
        loop.start(30_000L)
        loop.found(pi)
        val grace = pending!!
        loop.stop()
        grace.run()
        loop.start(0L)
        loop.found(pi)
        loop.associationChanged(true)
        loop.associationChanged(false)
        loop.requestEnded(lost = true)
        assertFalse(loop.lookingForPi)
        assertNull(pending)
        assertTrue(requests.isEmpty())
        assertEquals(0, scans)
    }
}
