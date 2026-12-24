package com.ex30companion

/**
 * One discovery clock. The general Wi-Fi request and the route observer stay
 * active between scans. Only a synchronous settings click may start a picker.
 * All calls run on main. A stopped instance belongs to an obsolete profile.
 */
internal class PiReconnect(
    private val schedule: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val scan: () -> Unit,
    private val checkRoute: () -> Unit,
    private val request: (PiAccessPoint?) -> Boolean,
    private val log: (String) -> Unit,
    private val nowMs: () -> Long,
) {
    private var pending: Runnable? = null
    private var active = false
    private var stopped = false
    private var joined = false
    private var requesting = false
    private var candidate: PiAccessPoint? = null
    val lookingForPi get() = active && !joined

    fun start(delayMs: Long = FIRST_SCAN_MS) {
        if (active || stopped) return
        active = true
        if (!joined) begin(delayMs)
    }

    private fun begin(delayMs: Long) {
        log("Watching for auto-join · scan in ${(delayMs + 999) / 1000} s, then every 45 s")
        scheduleScan(delayMs)
    }

    fun associationChanged(connected: Boolean) {
        if (stopped || joined == connected) return
        joined = connected
        cancelScan()
        candidate = null
        if (lookingForPi) begin(FIRST_SCAN_MS)
    }

    private fun cancelScan() {
        pending?.let(remove)
        pending = null
    }

    private fun scheduleScan(delay: Long) {
        val task = object : Runnable {
            override fun run() {
                if (pending !== this || !lookingForPi) return
                pending = null
                scan()
                if (lookingForPi && pending == null) scheduleScan(SCAN_PERIOD_MS)
            }
        }
        pending = task
        schedule(task, delay)
    }

    fun found(ap: PiAccessPoint) {
        if (!lookingForPi) return
        candidate = ap
        checkRoute()
        if (lookingForPi) log(if (requesting) "Pi seen · manual request pending"
            else "Pi seen · waiting for Android auto-join")
    }

    fun connectNow(parked: Boolean, interactive: Boolean): Boolean {
        if (!lookingForPi || requesting || !parked || !interactive) return false
        val ap = candidate?.takeIf { nowMs() - it.seenUs / 1000L in 0L..15_000L }
        requesting = request(ap)
        return requesting
    }

    fun requestEnded() { requesting = false }

    fun stop() {
        stopped = true
        active = false
        cancelScan()
        candidate = null
    }

    companion object {
        const val FIRST_SCAN_MS = 30_000L
        const val SCAN_PERIOD_MS = 45_000L
    }
}
