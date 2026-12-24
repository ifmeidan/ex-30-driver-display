package com.ex30companion

import android.car.VehiclePropertyIds
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/** One producer for both transports. Times come from VHAL, never the socket or wall clock. */
internal data class Travel(val epoch: Int, val seq: Int, val mm: Int, val gaps: Int)

internal class RawSpeedMeter(private val newEpoch: () -> Int = { Random.nextInt(1, Int.MAX_VALUE) }) {
    private var epoch = newEpoch()
    private var sequence = 0
    private var mm = 0.0
    private var lastNs = 0L
    private var lastSpeed: Double? = null
    private var gaps = 0

    fun interrupt() {
        if (lastSpeed != null) gaps++
        lastSpeed = null
    }

    fun outdated(ns: Long) = ns > 0 && ns <= lastNs

    fun sample(mps: Double?, ns: Long): Travel? {
        if (outdated(ns)) return null
        if (mps == null || !mps.isFinite() || abs(mps) > 100.0 || ns <= 0) {
            if (ns > 0) lastNs = ns
            interrupt()
            return null
        }
        val a = lastSpeed
        val elapsed = ns - lastNs
        if (a != null && elapsed <= 2_000_000_000L) {
            // Integrate |v|. Split at the zero crossing when changing direction.
            val mean = if (a * mps < 0) (a * a + mps * mps) / (2 * (abs(a) + abs(mps)))
                else (abs(a) + abs(mps)) / 2
            mm += mean * (elapsed / 1_000_000.0)
        } else if (a != null) gaps++
        if (mm >= Int.MAX_VALUE || sequence == Int.MAX_VALUE) {
            epoch = newEpoch()
            sequence = 0
            mm = 0.0
            gaps = 0
        }
        lastNs = ns
        lastSpeed = mps
        return Travel(epoch, ++sequence, mm.roundToInt(), gaps)
    }
}

internal data class TripSample(val precise: Boolean, val charge: Int?, val travel: Travel?) {
    fun encode(): JSONArray = JSONArray().apply {
        put(if (precise) 1 else 0)
        put(charge ?: JSONObject.NULL)
        put(travel?.epoch ?: JSONObject.NULL)
        put(travel?.seq ?: JSONObject.NULL)
        put(travel?.mm ?: JSONObject.NULL)
        put(travel?.gaps ?: JSONObject.NULL)
    }

    companion object {
        fun from(state: Map<Int, PropertySample>, precise: Boolean): TripSample {
            val charge = (state[PropertyCatalog.EV_CHARGE_STATE]?.value as? Int)?.takeIf { it in 0..4 }
            return TripSample(precise, charge, state[VehiclePropertyIds.PERF_VEHICLE_SPEED]?.travel)
        }
    }
}
