package com.ex30companion

/** Explicit field check. Samples exist only in RAM and are never part of the Wi-Fi log. */
internal class DistanceCheck(private val limit: Int = 18_000) {
    private data class Reading(val ns: Long, val mps: Double?)
    data class Result(val count: Int, val metres: Double, val gaps: Int, val longestMs: Long, val stopped: Boolean)
    private val readings = ArrayList<Reading>()
    private var enabled = false

    @Synchronized fun begin() {
        readings.clear()
        enabled = true
    }

    @Synchronized fun clear() {
        readings.clear()
        enabled = false
    }

    @Synchronized fun record(ns: Long, mps: Double?, travel: Travel?) {
        if (!enabled || readings.size >= limit) return
        readings.add(Reading(ns, mps.takeIf { travel != null }))
    }

    @Synchronized fun result(): Result? {
        if (!enabled) return null
        // Recompute just the captured span, independent of the current trip baseline.
        val meter = RawSpeedMeter { 1 }
        var longestMs = 0L
        var previous = 0L
        var count = 0
        var total: Travel? = null
        for (point in readings) {
            val next = meter.sample(point.mps, point.ns) ?: continue
            if (previous != 0L) longestMs = maxOf(longestMs, (point.ns - previous) / 1_000_000L)
            previous = point.ns
            count++
            total = next
        }
        return Result(count, (total?.mm ?: 0) / 1000.0, total?.gaps ?: 0, longestMs, readings.size >= limit)
    }
}
