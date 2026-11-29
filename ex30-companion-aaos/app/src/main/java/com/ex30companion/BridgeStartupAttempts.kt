package com.ex30companion

/** One connection window after startup, wake, disconnection or a manual request. */
internal class BridgeStartupAttempts(startedAtMs: Long, userInitiated: Boolean) {
    val firstAtMs = startedAtMs + if (userInitiated) 0L else 15_000L
    private val lastAtMs = firstAtMs + 30_000L

    fun hasExpired(nowMs: Long): Boolean = nowMs > lastAtMs

    /** A slow attempt can miss a slot. Skip it instead of issuing catch-up requests. */
    fun nextAfter(nowMs: Long): Long? {
        if (nowMs < firstAtMs) return firstAtMs
        val next = firstAtMs + ((nowMs - firstAtMs) / 5_000L + 1) * 5_000L
        return next.takeIf { it <= lastAtMs }
    }
}
