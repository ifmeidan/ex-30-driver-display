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
    private var discoverySince: Long? = null
    private var scanAt: Long? = null
    private var matchedAt: Long? = null
    private var gattAt: Long? = null
    private var requestedMode = ""

    private companion object {
        const val BALANCED_WINDOW_MS = 180_000L
    }

    init { log("BLE $trigger · waiting for Pi") }

    fun begin() {
        attempt++
        attemptAt = now()
        scanAt = null
        matchedAt = null
        gattAt = null
        requestedMode = ""
    }

    // Called only after the process-wide scan budget grants a start. Radio
    // startup waits don't spend discovery time. Failures never reset it.
    fun startScan(powerSave: Boolean): Boolean {
        val time = now()
        scanAt = time
        val start = discoverySince ?: time.also { discoverySince = it }
        val balanced = !powerSave && time - start < BALANCED_WINDOW_MS
        requestedMode = when {
            balanced -> "BALANCED"
            powerSave -> "LOW_POWER (power saver)"
            else -> "LOW_POWER"
        }
        return balanced
    }

    fun matched() { matchedAt = now() }
    fun gattConnected() { gattAt = now() }

    // One entry per attempt keeps the internal log usable during long absences.
    private fun phases(): String {
        val start = scanAt ?: return ""
        return buildString {
            append(" · requested $requestedMode · scan +${start - waitingSince} ms")
            val match = matchedAt ?: return@buildString
            append(" · match in ${match - start} ms")
            gattAt?.let { append(" · GATT connected in ${it - match} ms") }
        }
    }

    fun authenticated(mtu: Int) {
        if (connectedAt != null) return
        val time = now()
        connectedAt = time
        onConnected()
        log("BLE first authenticated two-way data · ${time - waitingSince} ms from $trigger · " +
            "attempt $attempt in ${time - attemptAt} ms · MTU $mtu${phases()}")
    }

    fun failed(reason: String, retryMs: Long) {
        val time = now()
        val established = connectedAt
        if (established != null) {
            connectedAt = null
            trigger = "link loss"
            waitingSince = time
            attempt = 0
            discoverySince = null
            log("BLE link lost · $reason · connected ${time - established} ms · retry in $retryMs ms")
        } else if (attempt <= 3 || attempt % 10 == 0 || retryMs >= BleScanBudget.WINDOW_MS ||
            scanAt?.let { it - (discoverySince ?: it) < BALANCED_WINDOW_MS } == true) {
            log("BLE attempt $attempt · $reason after ${time - attemptAt} ms · retry in $retryMs ms${phases()}")
        }
    }
}
