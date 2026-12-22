package com.ex30companion

/**
 * One missing-link episode at a time. The existing network observer stays active through
 * discovery, Android auto-join and the exact request. All callbacks run on the main thread.
 */
internal class PiReconnect(
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val scan: () -> Unit,
    private val request: (PiAccessPoint) -> Boolean,
    private val log: (String) -> Unit,
) {
    private var stopped = false
    private var joined = false
    private var requesting = false
    private var waitingForJoin = false
    private var retryIndex = 0
    private var pending: Runnable? = null

    val lookingForPi get() = !stopped && !joined && !requesting

    fun start(delayMs: Long) {
        if (lookingForPi && pending == null) scheduleScan(delayMs)
    }

    fun associationChanged(connected: Boolean) {
        if (stopped || joined == connected) return
        joined = connected
        cancel()
        retryIndex = 0
        if (lookingForPi) scheduleScan(10_000L)
    }

    fun found(ap: PiAccessPoint) {
        // Do not extend the grace period on every system scan.
        if (!lookingForPi || waitingForJoin) return
        cancel()
        waitingForJoin = true
        log("Pi AP matched · waiting 5 s for auto-join")
        after(5_000L) {
            waitingForJoin = false
            if (!lookingForPi) return@after
            retryIndex = 0
            requesting = request(ap)
            if (lookingForPi) scheduleScan(nextDelay())
        }
    }

    fun requestEnded(lost: Boolean) {
        if (stopped || !requesting) return
        requesting = false
        if (lookingForPi) scheduleScan(if (lost) 10_000L else nextDelay())
    }

    fun stop() {
        stopped = true
        cancel()
    }

    fun resumeDiscovery() {
        if (!lookingForPi || waitingForJoin) return
        cancel()
        retryIndex = 0
        scheduleScan(2_000L)
    }

    private fun scheduleScan(delayMs: Long) {
        log("Pi discovery · next scan in ${(delayMs + 999) / 1_000} s")
        after(delayMs) {
            if (!lookingForPi) return@after
            scan()
            if (lookingForPi && pending == null) scheduleScan(nextDelay())
        }
    }

    private fun nextDelay(): Long {
        val delays = longArrayOf(45_000L, 90_000L, 180_000L, 300_000L)
        return delays[retryIndex].also { if (retryIndex < delays.lastIndex) retryIndex++ }
    }

    private fun after(delay: Long, action: () -> Unit) {
        val task = object : Runnable {
            override fun run() {
                if (pending !== this || stopped) return
                pending = null
                action()
            }
        }
        pending = task
        schedule(task, delay)
    }

    private fun cancel() {
        pending?.let(remove)
        pending = null
        waitingForJoin = false
    }
}
