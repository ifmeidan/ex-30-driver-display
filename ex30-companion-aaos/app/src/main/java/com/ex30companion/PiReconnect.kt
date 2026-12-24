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

    fun start(elapsedMs: Long = 0L, lastScanOffsetMs: Long = 0L) {
        if (active || stopped) return
        active = true
        if (!joined) begin(elapsedMs, lastScanOffsetMs)
    }

    private fun begin(elapsedMs: Long, lastScanOffsetMs: Long = 0L) {
        val startMs = nowMs() - elapsedMs.coerceAtLeast(0L)
        log("Watching for auto-join · scans at 20, 30, 60, 120 s, then every 45 s")
        // The observer may be recreated during one search (e.g. Location toggled).
        // Only catch up if a scan actually became due while we were paused.
        scheduleScan(startMs, nextOffset(lastScanOffsetMs.coerceIn(0L, elapsedMs.coerceAtLeast(0L))))
    }

    fun associationChanged(connected: Boolean) {
        if (stopped || joined == connected) return
        joined = connected
        cancelScan()
        candidate = null
        if (lookingForPi) begin(0L)
    }

    private fun cancelScan() {
        pending?.let(remove)
        pending = null
    }

    private fun scheduleScan(startMs: Long, offsetMs: Long) {
        val task = object : Runnable {
            override fun run() {
                if (pending !== this || !lookingForPi) return
                pending = null
                log("Wi-Fi scan due · ${(nowMs() - startMs) / 1000} s since search started")
                scan()
                // A delayed callback covers all missed slots. Never replay a burst
                // or shift later scans by the time Android spent processing this one.
                if (lookingForPi && pending == null) {
                    val elapsed = maxOf(offsetMs, nowMs() - startMs)
                    scheduleScan(startMs, nextOffset(elapsed))
                }
            }
        }
        pending = task
        schedule(task, (startMs + offsetMs - nowMs()).coerceAtLeast(0L))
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

    private companion object {
        val SCAN_OFFSETS_MS = longArrayOf(20_000L, 30_000L, 60_000L, 120_000L)
        const val SCAN_PERIOD_MS = 45_000L

        fun nextOffset(elapsedMs: Long): Long {
            SCAN_OFFSETS_MS.firstOrNull { it > elapsedMs }?.let { return it }
            val sinceLast = elapsedMs - SCAN_OFFSETS_MS.last()
            return elapsedMs + SCAN_PERIOD_MS - sinceLast % SCAN_PERIOD_MS
        }
    }
}
