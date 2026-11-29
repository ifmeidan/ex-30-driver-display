package com.ex30companion

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class NavEndOfGuidanceTest {
    private val selector = NavNotificationSelector
    private val repository = NavStateRepository
    private val publisher = NavFramePublisher { 1 }
    private val guidance = NavState("""{"text":"Bridge Road","subText":"12:05 ETA"}""")
    private val clear = """{"type":"nav","src":"aaos","ts":1,"active":false}"""

    @Before fun reset() {
        repository.resetForTests()
        selector.reset()
    }

    @Test fun endedOwnerClearsQueuedGuidanceEvenWhenAndroidStillReturnsItInASnapshot() {
        assertTrue(selector.shouldAcceptPost("maps"))
        val route = repository.update(guidance)
        publisher.stageChange(route, optedIn = true)

        // The same-key non-ongoing post or removal has arrived, but the binder
        // still returns the previous ongoing notification.
        assertTrue(selector.remove("maps"))
        assertNull(selector.selectActive(listOf("maps")))
        assertNull(selector.selectActive(listOf("maps")))
        val ended = requireNotNull(repository.applyRefreshIfUnchanged(route.seq, NavState()))
        publisher.stageChange(ended, optedIn = true)
        assertFalse(publisher.stageRenewal(route, optedIn = true))
        assertFalse(publisher.stageReconnectSeed(route, optedIn = true))
        assertEquals(clear, publisher.pollLine())
        assertNull(publisher.pollLine())

        publisher.stageReconnectSeed(ended, optedIn = true)
        assertEquals(clear, publisher.pollLine())
        assertFalse(publisher.stageRenewal(ended, optedIn = true))
        assertNull(publisher.pollLine())
    }

    @Test fun unrelatedNotificationsCannotEndTheOwnerAndANewRouteCanReuseTheSameKey() {
        selector.shouldAcceptPost("owner")
        assertFalse(selector.remove("traffic-alert"))
        assertEquals("owner", selector.selectActive(listOf("owner")))
        assertTrue(selector.remove("owner"))
        assertNull(selector.selectActive(listOf("owner")))

        assertTrue(selector.shouldAcceptPost("owner"))
        assertEquals("owner", selector.selectActive(listOf("owner")))
        val next = repository.update(guidance)
        publisher.stageReconnectSeed(next, optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("Bridge Road"))
    }

    @Test fun removalFallsBackOnlyToAnotherOngoingPost() {
        selector.shouldAcceptPost("first")
        selector.shouldAcceptPost("arriving")
        val current = repository.update(guidance)
        assertTrue(selector.remove("arriving"))
        assertEquals("first", selector.selectActive(listOf("first", "arriving")))
        val fallback = NavState("""{"text":"Market Road","subText":"12:15 ETA"}""")
        val version = requireNotNull(repository.applyRefreshIfUnchanged(current.seq, fallback))
        publisher.stageChange(version, optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("Market Road"))
        assertNull(publisher.pollLine())
    }
}
