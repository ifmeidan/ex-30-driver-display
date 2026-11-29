package com.ex30companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The JSON object is produced by MapsNotificationPresentation and held only in memory. */
data class NavState(val presentationJson: String? = null) {
    val active: Boolean get() = presentationJson != null

    override fun toString(): String = "NavState(active=$active)"
}

data class VersionedNavState(
    val seq: Long = 0L,
    val state: NavState = NavState(),
)

object NavStateRepository {

    private val lock = Any()
    private val _versioned = MutableStateFlow(VersionedNavState())
    val versionedState: StateFlow<VersionedNavState> = _versioned.asStateFlow()

    @Volatile
    private var revalidator: (() -> Unit)? = null

    fun setRevalidator(fn: (() -> Unit)?) {
        revalidator = fn
    }

    fun currentSeq(): Long = currentVersioned().seq

    fun currentVersioned(): VersionedNavState = synchronized(lock) { _versioned.value }

    /**
     * Authoritative update from a live notification callback (`onNotificationPosted`).
     * Advances the sequence so any in-flight background refresh started earlier is discarded.
     */
    fun update(state: NavState): VersionedNavState = synchronized(lock) {
        VersionedNavState(_versioned.value.seq + 1L, state).also { _versioned.value = it }
    }

    /** An explicit clear also invalidates an in-flight refresh or renewal of the old route. */
    fun clear(): VersionedNavState = update(NavState())

    fun applyRefreshIfUnchanged(expectedSeq: Long, state: NavState): VersionedNavState? = synchronized(lock) {
        val current = _versioned.value
        if (current.seq != expectedSeq) return null
        if (current.state == state) return current
        update(state)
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
            _versioned.value = VersionedNavState()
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
    fun stageChange(versioned: VersionedNavState, optedIn: Boolean): Boolean = synchronized(lock) {
        if (versioned.seq < lastStagedSeq) return false
        val effective = if (optedIn) versioned.state else NavState()
        lastStagedSeq = versioned.seq
        if (effective == lastStagedState && pendingLine == null) return false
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
        lastStagedSeq = versioned.seq
        lastStagedState = versioned.state
        pendingLine = buildFrameJson(versioned.state, nowMs())
        true
    }

    fun stageOptOutClear(clearVersion: VersionedNavState): Boolean = synchronized(lock) {
        lastStagedSeq = maxOf(lastStagedSeq, clearVersion.seq)
        val empty = NavState()
        lastStagedState = empty
        pendingLine = buildFrameJson(empty, nowMs())
        true
    }

    fun pollLine(): String? = synchronized(lock) {
        val line = pendingLine
        pendingLine = null
        line
    }

    fun clearPending() = synchronized(lock) {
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

    // Android's active snapshot can still contain a key after its removal/downgrade callback.
    private val endedKeys = mutableSetOf<String>()

    /** Called only for a Maps post that qualifies as ongoing guidance by metadata. */
    fun shouldAcceptPost(key: String): Boolean = synchronized(lock) {
        endedKeys.remove(key)
        firstSeenKeys.add(key)
        if (firstSeenKeys.indexOf(key) < firstSeenKeys.indexOf(currentKey)) return false
        currentKey = key
        true
    }

    fun selectActive(ongoingKeys: List<String>): String? = synchronized(lock) {
        val activeKeys = ongoingKeys.toSet()
        endedKeys.retainAll(activeKeys)
        firstSeenKeys.retainAll(activeKeys)
        firstSeenKeys.addAll(ongoingKeys.filterNot { it in endedKeys })
        if (currentKey !in firstSeenKeys) currentKey = firstSeenKeys.lastOrNull()
        currentKey
    }

    fun remove(key: String): Boolean = synchronized(lock) {
        if (!firstSeenKeys.remove(key)) return false
        endedKeys.add(key)
        if (currentKey != key) return false
        currentKey = null
        true
    }

    fun reset() = synchronized(lock) {
        endedKeys.clear()
        firstSeenKeys.clear()
        currentKey = null
    }
}
