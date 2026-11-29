package com.ex30companion

import android.app.Notification
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class NavNotificationDeliveryTest {
    @Before fun reset() {
        NavStateRepository.resetForTests()
        NavNotificationSelector.reset()
    }

    @Test
    fun `source filter requires Google Maps package, ongoing flag, and navigation category`() {
        // Non-Maps package rejected
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.waze",
                flags = Notification.FLAG_ONGOING_EVENT,
                category = Notification.CATEGORY_NAVIGATION,
                isOngoing = true,
            ),
        )
        // Group summary rejected
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_GROUP_SUMMARY,
                category = Notification.CATEGORY_NAVIGATION,
                isOngoing = true,
            ),
        )
        // Non-ongoing navigation-category fixture rejected
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = 0,
                category = Notification.CATEGORY_NAVIGATION,
                isOngoing = false,
            ),
        )
        // Ongoing generic Maps progress / service notification rejected
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = Notification.FLAG_ONGOING_EVENT,
                category = Notification.CATEGORY_PROGRESS,
                isOngoing = true,
            ),
        )
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = Notification.FLAG_ONGOING_EVENT,
                category = Notification.CATEGORY_SERVICE,
                isOngoing = true,
            ),
        )
        assertFalse(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = Notification.FLAG_ONGOING_EVENT,
                category = null,
                isOngoing = true,
            ),
        )
        // Active ongoing Google Maps navigation accepted
        assertTrue(
            NavNotificationListenerService.isEligibleGoogleMapsGuidance(
                packageName = "com.google.android.apps.maps",
                flags = Notification.FLAG_ONGOING_EVENT,
                category = Notification.CATEGORY_NAVIGATION,
                isOngoing = true,
            ),
        )
    }

    @Test fun newerOngoingKeyOwnsRouteUntilRemoved() {
        val selector = NavNotificationSelector
        assertNull(selector.selectActive(emptyList(), setOf("unknown")))
        assertTrue(selector.shouldAcceptPost("first"))
        assertTrue(selector.shouldAcceptPost("second"))
        assertFalse(selector.shouldAcceptPost("first"))
        assertEquals("second", selector.selectActive(listOf("first"), setOf("second")))
        assertTrue(selector.remove("second"))
        assertEquals("first", selector.selectActive(listOf("first")))
    }

    @Test fun staleRefreshOrRenewalCannotResurrectPrivateTextAfterClear() {
        val publisher = NavFramePublisher { 41 }
        val original = NavStateRepository.update(NavState("""{"text":"Example Road","subText":"12:45 ETA"}"""))
        publisher.stageChange(original, optedIn = true)
        val cleared = NavStateRepository.clear()
        publisher.stageOptOutClear(cleared)
        assertFalse(publisher.stageRenewal(original, optedIn = true))
        assertNull(NavStateRepository.applyRefreshIfUnchanged(original.seq, original.state))
        assertEquals("""{"type":"nav","src":"aaos","ts":41,"active":false}""", publisher.pollLine())
        assertNull(publisher.pollLine())
    }

    @Test fun forwardsUnknownPresentationsAndUpdatesThatChangeOnlyEta() {
        val publisher = NavFramePublisher { 1 }
        for (objectJson in listOf("{}", """{"text":"12. Cadde","subText":"12:45 ETA"}""",
                """{"text":"12. Cadde","subText":"12:47 ETA"}""")) {
            val update = NavStateRepository.update(NavState(objectJson))
            publisher.stageChange(update, optedIn = true)
            assertEquals("""{"type":"nav","src":"aaos","ts":1,"active":true,"notification":$objectJson}""", publisher.pollLine())
            assertNull(publisher.pollLine())
        }
    }
}
