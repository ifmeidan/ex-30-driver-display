package com.ex30companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeScanTimerTest {
    private val scheduled = mutableListOf<Runnable>()
    private val removed = mutableListOf<Runnable>()
    private var requests = 0
    private val timer = WakeScanTimer(
        schedule = { task, delay ->
            assertEquals(30_000L, delay)
            scheduled.add(task)
        },
        remove = { removed.add(it) },
        onDue = { requests++ },
    )

    @Test fun repeatedAwakeSignalsScheduleOneDelayedRequest() {
        timer.setAwake(false)
        assertTrue(scheduled.isEmpty())
        timer.setAwake(true)
        timer.setAwake(true)
        assertEquals(0, requests)
        val task = scheduled.single()
        task.run()
        timer.setAwake(true)
        task.run()
        assertEquals(1, scheduled.size)
        assertEquals(1, requests)
    }

    @Test fun sleepCancelsPendingWorkAndNextWakeGetsItsOwnTimer() {
        timer.setAwake(true)
        val previous = scheduled.single()
        timer.setAwake(false)
        assertEquals(listOf(previous), removed)
        timer.setAwake(true)
        previous.run()
        assertEquals(0, requests)
        scheduled.last().run()
        assertEquals(1, requests)
    }
}
