package com.ex30companion

/**
 * A specifier may fail before Android has had time to associate after boot.
 * Allow one further attempt per wake or explicit setup action, only on a new
 * observation of the very same AP. Do not keep prompting on every scan.
 */
internal class PiRequestRetry {
    enum class Gate { FIRST, WAIT, DIFFERENT_AP, RETRY, PAUSED }

    private var failedBssid: String? = null
    private var failedAtMs = 0L
    var exhaustedForWake = false
        private set

    fun reset() {
        failedBssid = null
        failedAtMs = 0L
        exhaustedForWake = false
    }

    fun failed(bssid: String, nowMs: Long) {
        if (failedBssid != null) exhaustedForWake = true
        failedBssid = bssid
        failedAtMs = nowMs
    }

    fun pause() { exhaustedForWake = true }

    fun gate(ap: PiAccessPoint): Gate {
        if (exhaustedForWake) return Gate.PAUSED
        val expected = failedBssid ?: return Gate.FIRST
        if (!expected.equals(ap.bssid, ignoreCase = true)) return Gate.DIFFERENT_AP
        if (ap.seenUs / 1_000L - failedAtMs < 30_000L) return Gate.WAIT
        return Gate.RETRY
    }
}

internal enum class PiRouteStep { PENDING, VERIFY, VERIFIED }

// An observer can report auto-join (or lose a network) before Android returns
// the device picker result. Only onAvailable starts the route verification timer.
internal fun <T : Any> piRouteStep(acquired: T?, route: T?): PiRouteStep = when {
    acquired == null -> PiRouteStep.PENDING
    acquired == route -> PiRouteStep.VERIFIED
    else -> PiRouteStep.VERIFY
}
