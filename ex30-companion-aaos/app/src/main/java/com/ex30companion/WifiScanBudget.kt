package com.ex30companion

/** Shared across bridge restarts, profile edits and short-lived network drops. */
internal class WifiScanBudget {
    private val starts = ArrayDeque<Long>()
    private var lastBackground: Long? = null

    fun reserve(now: Long, background: Boolean): Boolean {
        if (background) {
            if (lastBackground?.let { now - it < 1_801_000L } == true) return false
            lastBackground = now
            return true
        }
        while (starts.isNotEmpty() && now - starts.first() >= 121_000L) starts.removeFirst()
        if (starts.size >= 4) return false
        starts.addLast(now)
        return true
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
