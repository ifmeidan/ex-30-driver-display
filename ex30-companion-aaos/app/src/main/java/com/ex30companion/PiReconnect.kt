package com.ex30companion

/**
 * Maintain exactly one targeted request alongside a separate discovery clock.
 * Never replace a pending picker when the OS reports another scan result.
 * All events, including the timers, are delivered on the main thread.
 */
internal class PiReconnect(
    schedule: (Runnable, Long) -> Unit,
    remove: (Runnable) -> Unit,
    private val scan: () -> Unit,
    private val request: (PiAccessPoint?) -> Result,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long,
) {
    enum class Result { SUBMITTED, DEFERRED, FAILED }
    private class Timer(val schedule: (Runnable, Long) -> Unit, val remove: (Runnable) -> Unit) {
        var pending: Runnable? = null
            private set
        fun set(delay: Long, action: () -> Unit) {
            cancel()
            val task = object : Runnable {
                override fun run() {
                    if (pending !== this) return
                    pending = null
                    action()
                }
            }
            pending = task
            schedule(task, delay)
        }
        fun cancel() {
            pending?.let(remove)
            pending = null
        }
    }

    private val scanTimer = Timer(schedule, remove)
    private val connectTimer = Timer(schedule, remove)
    private var active = false
    private var stopped = false
    private var joined = false
    private var requesting = false
    private var deferred = false
    private var candidate: PiAccessPoint? = null
    private var failures = 0
    private var earliestRetry = 0L
    val lookingForPi get() = active && !joined

    fun start(delayMs: Long = FIRST_SCAN_MS) {
        if (active || stopped) return
        active = true
        if (!joined) begin(delayMs)
    }

    private fun begin(delayMs: Long) {
        log("Pi missing · request saved network now · scan in ${(delayMs + 999) / 1000} s, then every 45 s")
        scheduleScan(delayMs)
        // Let Android deliver callbacks for a network already joined at startup.
        if (!requesting) scheduleRequest(250L)
    }

    fun associationChanged(connected: Boolean) {
        if (stopped || joined == connected) return
        joined = connected
        scanTimer.cancel()
        connectTimer.cancel()
        candidate = null
        deferred = false
        failures = 0
        earliestRetry = 0L
        if (lookingForPi) begin(FIRST_SCAN_MS)
    }

    private fun scheduleScan(delay: Long) {
        scanTimer.set(delay) {
            if (!lookingForPi) return@set
            scan()
            if (lookingForPi && scanTimer.pending == null) scheduleScan(SCAN_PERIOD_MS)
        }
    }

    fun found(ap: PiAccessPoint) {
        if (!lookingForPi) return
        candidate = ap
        when {
            requesting -> log("Pi matched · keeping active request")
            deferred -> log("Pi matched · waiting for connection prerequisites")
            else -> scheduleRequest((earliestRetry - nowMs()).coerceAtLeast(0L))
        }
    }

    private fun scheduleRequest(delay: Long) {
        if (!lookingForPi || requesting || deferred) return
        connectTimer.set(delay) {
            if (!lookingForPi || requesting || deferred) return@set
            val ap = candidate?.takeIf { nowMs() - it.seenUs / 1000L in 0L..15_000L }
            val result = request(ap)
            if (!active) return@set
            when (result) {
                Result.SUBMITTED -> requesting = true
                Result.DEFERRED -> deferred = true
                Result.FAILED -> retry()
            }
        }
    }

    // onUnavailable can also mean that consent was declined. Pace subsequent
    // pickers, keep auto-join held, and never accumulate Android callbacks.
    private fun retry() {
        if (!lookingForPi) return
        failures++
        val delay = when (failures) {
            1 -> 10_000L
            2 -> 20_000L
            else -> SCAN_PERIOD_MS
        }
        earliestRetry = nowMs() + 10_000L
        log("Pi request retry in ${delay / 1000} s · attempt ${failures + 1}")
        scheduleRequest(delay)
    }

    fun requestEnded(lost: Boolean, waitForPark: Boolean = false) {
        if (!active || !requesting) return
        requesting = false
        if (!lookingForPi) return
        when {
            waitForPark -> deferred = true
            lost -> scheduleRequest(250L)
            else -> retry()
        }
    }

    fun resumeDiscovery() {
        if (!lookingForPi || requesting) return
        deferred = false
        scheduleRequest(0L)
    }

    fun stop() {
        stopped = true
        active = false
        scanTimer.cancel()
        connectTimer.cancel()
        candidate = null
    }

    companion object {
        const val FIRST_SCAN_MS = 30_000L
        const val SCAN_PERIOD_MS = 45_000L
    }
}
