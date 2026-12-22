package com.ex30companion

// Android 15 defaults to five starts per 30 seconds per app. Keep a one-second margin
// and count failed/cancelled starts, including user refreshes and sleep/wake cycles.
internal class BleScanBudget {
    private val starts = ArrayDeque<Long>()
    private var blockedUntil = 0L

    /** Zero reserves a start. A positive delay requires another check after waiting. */
    @Synchronized fun reserve(now: Long): Long {
        while (starts.isNotEmpty() && now - starts.first() >= WINDOW_MS) starts.removeFirst()
        val allowedAt = maxOf(
            blockedUntil,
            starts.lastOrNull()?.plus(2_000L) ?: 0L,
            if (starts.size >= 5) starts.first() + WINDOW_MS else 0L,
        )
        if (now < allowedAt) return allowedAt - now
        starts.addLast(now)
        return 0L
    }

    // The system or OEM can impose a different quota. Respect explicit throttling.
    @Synchronized fun throttled(now: Long) { blockedUntil = now + WINDOW_MS }

    companion object { const val WINDOW_MS = 31_000L }
}

internal fun bleRadioDelayMs(misses: Int) = when (misses) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 5_000L
    else -> 10_000L
}

internal fun bleRetryDelayMs(failures: Int) = when (failures) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 3_000L
    else -> 5_000L
}

/** One awake session. No device names, network addresses, credentials or telemetry. */
internal class BleLinkTiming(
    private var trigger: String,
    private val now: () -> Long,
    private val log: (String) -> Unit,
    private val onConnected: () -> Unit = {},
) {
    private var waitingSince = now()
    private var attemptAt = waitingSince
    private var connectedAt: Long? = null
    private var attempt = 0

    init { log("BLE $trigger · waiting for Pi") }

    fun begin() {
        attempt++
        attemptAt = now()
    }

    fun authenticated(mtu: Int) {
        if (connectedAt != null) return
        val time = now()
        connectedAt = time
        onConnected()
        log("BLE first authenticated two-way data · ${time - waitingSince} ms from $trigger · " +
            "attempt $attempt in ${time - attemptAt} ms · MTU $mtu")
    }

    fun failed(reason: String, retryMs: Long) {
        val time = now()
        val established = connectedAt
        if (established != null) {
            connectedAt = null
            trigger = "link loss"
            waitingSince = time
            attempt = 0
            log("BLE link lost · $reason · connected ${time - established} ms · retry in $retryMs ms")
        } else if (attempt <= 3 || attempt % 10 == 0 || retryMs >= BleScanBudget.WINDOW_MS) {
            log("BLE attempt $attempt · $reason after ${time - attemptAt} ms · retry in $retryMs ms")
        }
    }
}
