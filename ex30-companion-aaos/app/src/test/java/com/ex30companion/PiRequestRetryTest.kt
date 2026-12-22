package com.ex30companion

import com.ex30companion.PiRequestRetry.Gate
import org.junit.Assert.*
import org.junit.Test

class PiRequestRetryTest {
    private val policy = PiRequestRetry()
    private val address = "ba:27:eb:12:34:56"
    private fun observed(second: Long, mac: String = address) =
        PiAccessPoint(mac, "[RSN-PSK-CCMP][ESS]", second * 1_000_000L, -60)

    @Test fun secondBootTraceWithTwoMatchesAndOneFastFailure() {
        // +48 first sighting, +53 request, +55 onUnavailable, +105 absent,
        // +195 report of a scan sample seen four seconds earlier.
        var task: Runnable? = null
        var delayMs = 0L
        var count = 0
        val discovery = PiReconnect(
            schedule = { next, wait -> assertNull(task); task = next; delayMs = wait },
            remove = { assertSame(task, it); task = null }, scan = {},
            request = { count++; true }, log = {},
        )
        fun advance(ms: Long) {
            assertEquals(ms, delayMs)
            val next = checkNotNull(task)
            task = null
            next.run()
        }
        fun scan(seen: Long) {
            val ap = checkNotNull(selectPiAccessPoint(listOf(observed(seen)), true,
                (seen + 4) * 1_000, 0))
            if (policy.gate(ap) in listOf(Gate.FIRST, Gate.RETRY)) discovery.found(ap)
        }
        discovery.start(30_000)
        advance(30_000)
        scan(44)
        advance(5_000)
        assertEquals(1, count)
        policy.failed(address, 55_000)
        discovery.requestEnded(lost = false)
        assertEquals(Gate.WAIT, policy.gate(observed(84)))
        assertEquals(Gate.DIFFERENT_AP, policy.gate(observed(191, "ba:27:eb:00:00:02")))
        advance(45_000)
        advance(90_000)
        scan(191)
        advance(5_000)
        assertEquals(2, count)
        policy.failed(address, 202_000)
        discovery.requestEnded(lost = false)
        scan(250)
        assertEquals(Gate.PAUSED, policy.gate(observed(250)))
        advance(45_000)
        assertEquals(2, count)
        policy.reset()
        assertEquals(Gate.FIRST, policy.gate(observed(260)))
    }

    @Test fun delayUsesSampleTimestampAndNeverPermitsDifferentAccessPoint() {
        policy.failed(address, 55_000)
        assertEquals(Gate.WAIT, policy.gate(observed(50)))
        assertEquals(Gate.WAIT, policy.gate(observed(84)))
        assertEquals(Gate.RETRY, policy.gate(observed(85, address.uppercase())))
        policy.pause()
        assertEquals(Gate.PAUSED, policy.gate(observed(180)))
        policy.reset()
        assertFalse(policy.exhaustedForWake)
    }

    @Test fun observingAConnectionWhilePickerIsOpenDoesNotStartAnEarlyTimeout() {
        assertEquals(PiRouteStep.PENDING, piRouteStep(null, "observed"))
        assertEquals(PiRouteStep.PENDING, piRouteStep<String>(null, null))
        assertEquals(PiRouteStep.VERIFIED, piRouteStep("observed", "observed"))
    }

    @Test fun afterAndroidSelectionOnlyTheSameVerifiedRouteCanComplete() {
        assertEquals(PiRouteStep.VERIFY, piRouteStep("requested", null))
        assertEquals(PiRouteStep.VERIFY, piRouteStep("requested", "other"))
        assertEquals(PiRouteStep.VERIFIED, piRouteStep("requested", "requested"))
    }
}
