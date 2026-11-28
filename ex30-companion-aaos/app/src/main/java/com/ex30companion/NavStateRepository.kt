package com.ex30companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The JSON object is produced by MapsNotificationPresentation and held only in memory. */
data class NavState(val presentationJson: String? = null, val finalUpdate: Boolean = false) {
    val active: Boolean get() = presentationJson != null

    override fun toString(): String = "NavState(active=$active, finalUpdate=$finalUpdate)"
}

data class VersionedNavState(
    val seq: Long = 0L,
    val state: NavState = NavState(),
    // A live refresh can observe a clear or a direct fallback after removal.
    val finalBeforeRemoval: NavState? = null,
    val removedFinalSeq: Long = -1L,
)

object NavStateRepository {

    private val lock = Any()
    private val _versioned = MutableStateFlow(VersionedNavState())
    val versionedState: StateFlow<VersionedNavState> = _versioned.asStateFlow()

    private val _state = MutableStateFlow(NavState())
    val state: StateFlow<NavState> = _state.asStateFlow()

    @Volatile
    private var mutationSeq: Long = 0L

    @Volatile
    private var revalidator: (() -> Unit)? = null

    fun setRevalidator(fn: (() -> Unit)?) {
        revalidator = fn
    }

    fun currentSeq(): Long = synchronized(lock) { mutationSeq }

    fun currentVersioned(): VersionedNavState = synchronized(lock) { _versioned.value }

    /**
     * Authoritative update from a live notification callback (`onNotificationPosted`).
     * Bumps [mutationSeq] so any in-flight background refresh started earlier is discarded.
     */
    fun update(state: NavState): VersionedNavState = synchronized(lock) {
        mutationSeq += 1L
        val v = VersionedNavState(mutationSeq, state)
        _versioned.value = v
        _state.value = state
        v
    }

    /**
     * Authoritative clear from removal, opt-out, or permission revocation.
     * Always bumps [mutationSeq] even if already inactive so a concurrent
     * refresh or paused renewal cannot bring back a removed cue.
     */
    fun clear(): VersionedNavState = synchronized(lock) {
        mutationSeq += 1L
        val empty = NavState()
        val v = VersionedNavState(mutationSeq, empty)
        _versioned.value = v
        if (_state.value != empty) {
            _state.value = empty
        }
        v
    }

    /**
     * Applies a refresh result only if no newer callback or clear has occurred
     * since [expectedSeq] was captured at the start of the refresh.
     */
    fun applyRefreshIfUnchanged(
        expectedSeq: Long, state: NavState, trackedKeyRemoved: Boolean = false,
    ): VersionedNavState? = synchronized(lock) {
        if (mutationSeq != expectedSeq) {
            null
        } else {
            val v = if (_state.value != state) {
                mutationSeq += 1L
                val previous = _versioned.value
                val finalState = previous.state.takeIf {
                    (!state.active || trackedKeyRemoved) && it.finalUpdate
                }
                // An empty snapshot may precede the ordered removal callback. Carry
                // its existing marker into the fallback using the same final update sequence.
                val carry = trackedKeyRemoved && !previous.state.active
                VersionedNavState(mutationSeq, state,
                    finalState ?: previous.finalBeforeRemoval.takeIf { carry },
                    if (finalState != null) previous.seq else if (carry) previous.removedFinalSeq else -1L,
                ).also {
                    _versioned.value = it
                    _state.value = state
                }
            } else {
                _versioned.value
            }
            v
        }
    }

    /**
     * Invokes the live [NavNotificationListenerService] revalidator. If no
     * listener is currently bound, clears any cached state and returns false.
     */
    fun revalidate(): Boolean {
        val fn = revalidator
        if (fn == null) {
            clear()
            return false
        }
        return try {
            fn.invoke()
            true
        } catch (_: Throwable) {
            clear()
            false
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            mutationSeq = 0L
            val empty = NavState()
            _versioned.value = VersionedNavState(0L, empty)
            _state.value = empty
            revalidator = null
        }
    }
}

/**
 * Single ordered publisher for `type: "nav"` frames with generation checking
 * at staging time. Serializes live state changes, 5s renewals, opt-out clears,
 * and post-`hello` reconnect seeds so a paused renewal or stale callback can
 * never stage an older cue after a newer clear or turn update.
 */
class NavFramePublisher(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var lastStagedSeq: Long = -1L
    private var lastStagedState: NavState? = null
    private var pendingLine: String? = null
    private var finalLine: String? = null
    private var handledFinalSeq: Long = -1L

    private fun stageRemovedFinal(versioned: VersionedNavState) {
        if (versioned.seq <= lastStagedSeq) return
        val finalState = versioned.finalBeforeRemoval
        if (finalState == null) {
            finalLine = null
        } else if (versioned.removedFinalSeq > handledFinalSeq) {
            handledFinalSeq = versioned.removedFinalSeq
            val alreadyWritten = lastStagedSeq == handledFinalSeq && lastStagedState == finalState && pendingLine == null
            finalLine = if (alreadyWritten) null else buildFrameJson(finalState, nowMs())
        }
    }

    fun stageChange(versioned: VersionedNavState, optedIn: Boolean): Boolean = synchronized(lock) {
        if (versioned.seq < lastStagedSeq) return false
        val effective = if (optedIn) versioned.state else NavState()
        if (optedIn) stageRemovedFinal(versioned) else finalLine = null
        lastStagedSeq = versioned.seq
        if (effective == lastStagedState && pendingLine == null && finalLine == null) return false
        lastStagedState = effective
        pendingLine = buildFrameJson(effective, nowMs())
        true
    }

    fun stageRenewal(
        versioned: VersionedNavState,
        latestRepoSeq: Long = NavStateRepository.currentSeq(),
        optedIn: Boolean,
    ): Boolean = synchronized(lock) {
        if (!optedIn || !versioned.state.active) return false
        // Discard if a newer mutation occurred after the renewal read the state.
        if (versioned.seq < lastStagedSeq || versioned.seq != latestRepoSeq) return false
        stageRemovedFinal(versioned)
        lastStagedSeq = versioned.seq
        lastStagedState = versioned.state
        pendingLine = buildFrameJson(versioned.state, nowMs())
        true
    }

    fun stageReconnectSeed(
        versioned: VersionedNavState,
        latestRepoSeq: Long = NavStateRepository.currentSeq(),
        optedIn: Boolean,
    ): Boolean = synchronized(lock) {
        if (!optedIn) {
            clearPending()
            return false
        }
        if (versioned.seq != latestRepoSeq || versioned.seq < lastStagedSeq) return false
        finalLine = null
        handledFinalSeq = maxOf(handledFinalSeq, versioned.seq)
        lastStagedSeq = versioned.seq
        lastStagedState = versioned.state
        pendingLine = buildFrameJson(versioned.state, nowMs())
        true
    }

    fun stageOptOutClear(clearVersion: VersionedNavState): Boolean = synchronized(lock) {
        finalLine = null
        handledFinalSeq = maxOf(handledFinalSeq, clearVersion.seq)
        lastStagedSeq = maxOf(lastStagedSeq, clearVersion.seq)
        val empty = NavState()
        lastStagedState = empty
        pendingLine = buildFrameJson(empty, nowMs())
        true
    }

    fun pollLine(): String? = synchronized(lock) {
        finalLine?.let {
            finalLine = null
            return it
        }
        val line = pendingLine
        pendingLine = null
        line
    }

    fun clearPending() = synchronized(lock) {
        finalLine = null
        pendingLine = null
        lastStagedState = null
    }

    companion object {
        fun buildFrameJson(nav: NavState, tsMs: Long): String {
            val presentation = nav.presentationJson
            return if (presentation == null) {
                """{"type":"nav","src":"aaos","ts":$tsMs,"active":false}"""
            } else {
                """{"type":"nav","src":"aaos","ts":$tsMs,"active":true,"notification":$presentation}"""
            }
        }
    }
}

/**
 * Tracks active notification keys from the selected navigation source
 * (`com.google.android.apps.maps`) in first-seen order so that:
 * - A genuinely newer notification key takes over from an older key.
 * - An older key that is still active cannot take control back simply by reposting.
 * - Periodic refreshes stay pinned to the currently selected key until it is removed
 *   or becomes inactive.
 */
object NavNotificationSelector {

    const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

    private val lock = Any()
    private val firstSeenKeys = linkedSetOf<String>()
    private var currentKey: String? = null

    fun currentTrackedKey(): String? = synchronized(lock) { currentKey }

    /** Called only for a Maps post that qualifies as ongoing guidance by metadata. */
    fun shouldAcceptPost(key: String): Boolean = synchronized(lock) {
        firstSeenKeys.add(key)
        if (firstSeenKeys.indexOf(key) < firstSeenKeys.indexOf(currentKey)) return false
        currentKey = key
        true
    }

    fun selectActive(ongoingKeys: List<String>, finalKeys: Set<String> = emptySet()): String? = synchronized(lock) {
        // Framework snapshots can change before their corresponding callbacks arrive.
        // A dismissible update only belongs to a route previously seen as ongoing.
        val tracked = currentKey
        firstSeenKeys.addAll(ongoingKeys)
        if (tracked in ongoingKeys) return tracked
        val newest = ongoingKeys.maxByOrNull { firstSeenKeys.indexOf(it) }
        if (newest != null && firstSeenKeys.indexOf(newest) > firstSeenKeys.indexOf(tracked)) {
            currentKey = newest
            return newest
        }
        tracked?.takeIf { it in finalKeys }
    }

    fun remove(key: String): Boolean = synchronized(lock) {
        val removedOwner = currentKey == key
        firstSeenKeys.remove(key)
        if (removedOwner) currentKey = null
        removedOwner
    }

    fun reset() = synchronized(lock) {
        firstSeenKeys.clear()
        currentKey = null
    }
}
