package com.ex30companion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NavFinalUpdateTest {
    private val publisher = NavFramePublisher()
    private val finalPost = NavState("""{"text":"Final message"}""", finalUpdate = true)

    @Before
    fun resetRepository() {
        NavStateRepository.resetForTests()
        NavNotificationSelector.reset()
    }

    private fun removeNotification(): VersionedNavState =
        requireNotNull(NavStateRepository.applyRefreshIfUnchanged(NavStateRepository.currentSeq(), NavState()))

    @Test
    fun removalSeenBeforeCollectorRunsStillDeliversFinalPostThenClear() {
        NavStateRepository.update(finalPost)
        publisher.stageChange(removeNotification(), optedIn = true)
        assertTrue(publisher.pollLine()!!.contains(""""text":"Final message""""))
        assertTrue(publisher.pollLine()!!.contains(""""active":false"""))
        assertNull(publisher.pollLine())
    }

    @Test
    fun finalPostAlreadyWrittenIsNotReplayedOnRemoval() {
        publisher.stageChange(NavStateRepository.update(finalPost), optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("Final message"))
        publisher.stageChange(removeNotification(), optedIn = true)
        assertTrue(publisher.pollLine()!!.contains(""""active":false"""))
        assertNull(publisher.pollLine())
    }

    @Test
    fun optOutAndReconnectDiscardPendingFinalPost() {
        NavStateRepository.update(finalPost)
        val removed = removeNotification()
        publisher.stageChange(removed, optedIn = true)
        publisher.stageReconnectSeed(removed, optedIn = true)
        // A collector catching up after the reconnect must respect the seed.
        publisher.stageChange(removed, optedIn = true)
        assertFalse(publisher.pollLine()!!.contains("Final message"))
        assertNull(publisher.pollLine())

        NavStateRepository.update(finalPost)
        publisher.stageChange(removeNotification(), optedIn = true)
        publisher.stageOptOutClear(NavStateRepository.clear())
        assertTrue(publisher.pollLine()!!.contains(""""active":false"""))
        assertNull(publisher.pollLine())
    }

    @Test
    fun removedOwnerFinalPostPrecedesActiveFallbackEvenIfRenewalWinsTheRace() {
        val oldTurn = NavState("""{"text":"older display"}""")
        NavNotificationSelector.shouldAcceptPost("A")
        NavNotificationSelector.shouldAcceptPost("B")
        NavStateRepository.update(finalPost)
        val removedOwner = NavNotificationSelector.remove("B")
        assertTrue(NavNotificationSelector.selectActive(listOf("A")) == "A")
        val fallback = oldTurn
        val version = requireNotNull(NavStateRepository.applyRefreshIfUnchanged(
            NavStateRepository.currentSeq(), fallback, trackedKeyRemoved = removedOwner,
        ))
        assertTrue(publisher.stageRenewal(version, optedIn = true))
        publisher.stageChange(version, optedIn = true)
        assertTrue(publisher.stageRenewal(version, optedIn = true))
        assertTrue(publisher.pollLine()!!.contains("Final message"))
        assertTrue(publisher.pollLine()!!.contains("older display"))
        assertNull(publisher.pollLine())
        publisher.stageRenewal(version, optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("older display"))
        assertNull(publisher.pollLine())
    }

    @Test
    fun emptySnapshotBeforeRemovalDoesNotDuplicateFinalPostWhenFallbackIsRenewed() {
        NavStateRepository.update(finalPost)
        publisher.stageChange(removeNotification(), optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("Final message"))
        val fallback = requireNotNull(NavStateRepository.applyRefreshIfUnchanged(
            NavStateRepository.currentSeq(), NavState("""{"text":"newest display"}"""), trackedKeyRemoved = true,
        ))
        publisher.stageChange(fallback, optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("newest display"))
        assertNull(publisher.pollLine())
    }

    @Test
    fun ordinaryActiveStepChangeDoesNotReplayPreviousFinalPost() {
        NavStateRepository.update(finalPost)
        val step = requireNotNull(NavStateRepository.applyRefreshIfUnchanged(
            NavStateRepository.currentSeq(), NavState("""{"text":"newest display"}"""),
        ))
        publisher.stageChange(step, optedIn = true)
        assertTrue(publisher.pollLine()!!.contains("newest display"))
        assertNull(publisher.pollLine())
    }

    @Test
    fun removalWithoutFinalPostOnlyClears() {
        NavStateRepository.update(NavState("""{"text":"newest display"}"""))
        publisher.stageChange(removeNotification(), optedIn = true)
        assertTrue(publisher.pollLine()!!.contains(""""active":false"""))
        assertNull(publisher.pollLine())
    }
}
