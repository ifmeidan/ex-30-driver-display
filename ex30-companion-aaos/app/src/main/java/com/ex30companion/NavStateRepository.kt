package com.ex30companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Minimal, privacy-preserving turn-by-turn snapshot.
 *
 * Intentionally excludes street names, raw notification strings, and ETA:
 * only the canonical maneuver token, verified next-maneuver distance string,
 * arrival/destination-side token, and roundabout exit number (1..9) are
 * retained in memory or sent on the wire.
 */
data class NavState(
    val active: Boolean = false,
    val maneuver: String = "none",
    val distance: String = "",
    val arrival: String = "none",
    val exitNumber: Int = 0,
)

data class VersionedNavState(
    val seq: Long = 0L,
    val state: NavState = NavState(),
    // A live refresh can observe a clear or a direct fallback after removal.
    val arrivalBeforeRemoval: NavState? = null,
    val removedArrivalSeq: Long = -1L,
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
                val arrival = previous.state.takeIf {
                    (!state.active || trackedKeyRemoved) && it.maneuver == "destination" && it.arrival != "none"
                }
                // An empty snapshot may precede the ordered removal callback. Carry
                // its existing marker into the fallback using the same arrival sequence.
                val carry = trackedKeyRemoved && !previous.state.active
                VersionedNavState(mutationSeq, state,
                    arrival ?: previous.arrivalBeforeRemoval.takeIf { carry },
                    if (arrival != null) previous.seq else if (carry) previous.removedArrivalSeq else -1L,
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
    private var arrivalLine: String? = null
    private var handledArrivalSeq: Long = -1L

    private fun stageRemovedArrival(versioned: VersionedNavState) {
        if (versioned.seq <= lastStagedSeq) return
        val arrival = versioned.arrivalBeforeRemoval
        if (arrival == null) {
            arrivalLine = null
        } else if (versioned.removedArrivalSeq > handledArrivalSeq) {
            handledArrivalSeq = versioned.removedArrivalSeq
            val alreadyWritten = lastStagedSeq == handledArrivalSeq && lastStagedState == arrival && pendingLine == null
            arrivalLine = if (alreadyWritten) null else buildFrameJson(arrival, nowMs())
        }
    }

    fun stageChange(versioned: VersionedNavState, optedIn: Boolean): Boolean = synchronized(lock) {
        if (versioned.seq < lastStagedSeq) return false
        val effective = if (optedIn) versioned.state else NavState()
        if (optedIn) stageRemovedArrival(versioned) else arrivalLine = null
        lastStagedSeq = versioned.seq
        if (effective == lastStagedState && pendingLine == null && arrivalLine == null) return false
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
        stageRemovedArrival(versioned)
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
        arrivalLine = null
        handledArrivalSeq = maxOf(handledArrivalSeq, versioned.seq)
        lastStagedSeq = versioned.seq
        lastStagedState = versioned.state
        pendingLine = buildFrameJson(versioned.state, nowMs())
        true
    }

    fun stageOptOutClear(clearVersion: VersionedNavState): Boolean = synchronized(lock) {
        arrivalLine = null
        handledArrivalSeq = maxOf(handledArrivalSeq, clearVersion.seq)
        lastStagedSeq = maxOf(lastStagedSeq, clearVersion.seq)
        val empty = NavState()
        lastStagedState = empty
        pendingLine = buildFrameJson(empty, nowMs())
        true
    }

    fun pollLine(): String? = synchronized(lock) {
        arrivalLine?.let {
            arrivalLine = null
            return it
        }
        val line = pendingLine
        pendingLine = null
        line
    }

    fun clearPending() = synchronized(lock) {
        arrivalLine = null
        pendingLine = null
        lastStagedState = null
    }

    companion object {
        private fun escapeJson(s: String): String = buildString(s.length + 4) {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }

        fun buildFrameJson(nav: NavState, tsMs: Long): String {
            val act = nav.active
            val man = escapeJson(if (act) nav.maneuver else "none")
            val dist = escapeJson(if (act) nav.distance else "")
            val arr = escapeJson(if (act) nav.arrival else "none")
            val ex = if (act) nav.exitNumber else 0
            return """{"type":"nav","ts":$tsMs,"src":"aaos","nav":{"active":$act,"maneuver":"$man","distance":"$dist","arrival":"$arr","exit":$ex}}"""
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
    private var consumedFinalKey: String? = null

    fun currentTrackedKey(): String? = synchronized(lock) { currentKey }

    /** Called only for a Maps post that qualifies as ongoing guidance by metadata. */
    fun shouldAcceptPost(key: String): Boolean = synchronized(lock) {
        firstSeenKeys.add(key)
        if (firstSeenKeys.indexOf(key) < firstSeenKeys.indexOf(currentKey)) return false
        currentKey = key
        consumedFinalKey = null
        true
    }

    /** Non-ongoing guidance cannot establish ownership or renew a delivered arrival. */
    fun canReadFinal(key: String): Boolean = synchronized(lock) {
        key == currentKey && key != consumedFinalKey
    }

    fun consumeFinal(key: String): Boolean = synchronized(lock) {
        if (key != currentKey || key == consumedFinalKey) return false
        consumedFinalKey = key
        true
    }

    fun selectActive(
        candidates: List<Pair<String, NavState>>,
        finalReplacementKeys: Set<String> = emptySet(),
    ): Pair<String?, NavState> = synchronized(lock) {
        // The framework snapshot can already be empty while the final post and
        // removal callbacks are queued. Forget ownership only on ordered removal,
        // a newer route, or reset. Absence still clears the live wire state.
        val tracked = currentKey
        val ongoingKeys = candidates.map { it.first }
        firstSeenKeys.addAll(ongoingKeys)
        val pinned = candidates.firstOrNull { it.first == tracked }
        if (pinned != null) return pinned
        val newest = candidates.maxByOrNull { firstSeenKeys.indexOf(it.first) }
        if (newest != null && firstSeenKeys.indexOf(newest.first) > firstSeenKeys.indexOf(tracked)) {
            currentKey = newest.first
            consumedFinalKey = null
            return newest
        }
        tracked?.takeIf { it in finalReplacementKeys } to NavState()
    }

    fun remove(key: String): Boolean = synchronized(lock) {
        val removedOwner = currentKey == key
        firstSeenKeys.remove(key)
        if (removedOwner) currentKey = null
        if (consumedFinalKey == key) consumedFinalKey = null
        removedOwner
    }

    fun reset() = synchronized(lock) {
        firstSeenKeys.clear()
        currentKey = null
        consumedFinalKey = null
    }
}

/**
 * Extracts next-maneuver direction, verified next-maneuver distance,
 * arrival/destination-side cues, and roundabout exit numbers from Google Maps
 * navigation notification fields (English and Turkish), discarding street
 * names and route-summary metadata immediately.
 *
 * Uses portable Unicode letter/digit lookarounds (`(?<![\p{L}\p{N}_])` and
 * `(?![\p{L}\p{N}_])`) instead of the JVM-only `(?U)` inline flag, which
 * throws `PatternSyntaxException` on Android's ICU regex engine.
 */
object NavNotificationParser {

    private val TR_LOCALE = Locale("tr", "TR")

    // Portable Unicode word boundaries valid on both Android ICU and desktop JVM.
    private const val WB = """(?<![\p{L}\p{N}_])"""
    private const val WE = """(?![\p{L}\p{N}_])"""

    private val DISTANCE_REGEX = Regex(
        """$WB(\d+(?:[.,]\d+)?\s*(?:km|m|mi|ft|yd))$WE""",
        RegexOption.IGNORE_CASE,
    )

    private val PURE_DISTANCE_REGEX = Regex(
        """^\s*\d+(?:[.,]\d+)?\s*(?:km|m|mi|ft|yd)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    // Route-level / ETA / remaining-distance clauses that must never be treated
    // as a next-turn distance, turn direction, or arrival cue.
    private val ROUTE_SUMMARY_REGEX = Regex(
        """$WB(?:\d+\s*(?:min|mins|minute|minutes|hr|hrs|hour|hours|dk|dakika|saat)|eta|remaining|kalan|trip\s+length|route\s+length|total|toplam|(?:distance\s+)?to\s+(?:your\s+|the\s+)?destination|from\s+(?:your\s+|the\s+)?destination|\d+(?:[.,]\d+)?\s*(?:km|m|mi|ft|yd)\s+(?:away|left|remaining|kalan|uzakta)|(?:destination|hedef|hedefiniz|var[ıi][şs])\s+is\s+\d+(?:[.,]\d+)?\s*(?:km|m|mi|ft|yd)\s+away|(?:hedefe|var[ıi][şs]a)\s+\d+(?:[.,]\d+)?\s*(?:km|m))$WE|$WB\d{1,2}:\d{2}$WE""",
        RegexOption.IGNORE_CASE,
    )

    private val PAREN_CLAUSE_REGEX = Regex("""\(([^)]*)\)|\[([^\]]*)\]""")

    // Split on newlines, bullet/pipe/semicolon/em-dash/en-dash/spaced-hyphen
    // separators, and commas that are not decimal separators inside a number (e.g. "1,2 km").
    private val CLAUSE_SPLIT_REGEX = Regex(
        """\s*(?:[·•|;\r\n\u2013\u2014]+|(?<!\d),|,(?!\d)|\s+-\s+)\s*""",
    )

    // In Turkish, only explicit "döner kavşak" (not a generic "kavşak" junction) is a roundabout.
    private val ROUNDABOUT_REGEX = Regex(
        """$WB(?:roundabout|rotary|traffic\s+circle|döner\s+kavşak(?:ta|tan)?|döner\s+kavşağ[\p{L}]*)$WE""",
    )

    private val EXIT_REGEXES = listOf(
        Regex("""$WB([1-9])\s*(?:\.|['’]?(?:nc[ıiuü]|üncü|uncu|ıncı|inci))?\s*ç[ıi]k[ıi][şs]$WE"""),
        Regex("""$WB([1-9])(?:st|nd|rd|th)?\s+exit$WE"""),
        Regex("""${WB}exit\s+([1-9])$WE"""),
    )

    private val WORD_EXITS = listOf(
        "birinci" to 1,
        "ikinci" to 2,
        "üçüncü" to 3,
        "ucuncu" to 3,
        "dördüncü" to 4,
        "dorduncu" to 4,
        "beşinci" to 5,
        "besinci" to 5,
        "altıncı" to 6,
        "altinci" to 6,
        "yedinci" to 7,
        "sekizinci" to 8,
        "dokuzuncu" to 9,
        "first" to 1,
        "second" to 2,
        "third" to 3,
        "fourth" to 4,
        "fifth" to 5,
        "sixth" to 6,
    )

    private val UTURN_REGEX = Regex("""$WB(?:u\s+dönüş[üu]?|u-turn|u\s+turn|make\s+a\s+u)$WE""")
    private val SHARP_LEFT_REGEX = Regex("""$WB(?:keskin\s+sol[a]?|tam\s+sol[a]?|sharp\s+left)$WE""")
    private val SHARP_RIGHT_REGEX = Regex("""$WB(?:keskin\s+sağ[a]?|tam\s+sağ[a]?|sharp\s+right)$WE""")
    private val SLIGHT_LEFT_REGEX = Regex(
        """$WB(?:hafif(?:çe)?\s+sol[a]?|sola\s+(?:doğru|yönel(?:in|iniz|me)?)|soldan\s+devam|sol\s+şeritten|solda\s+kal[ıi]?n?|keep\s+left|bear\s+left|slight(?:ly)?\s+left|stay\s+left)$WE""",
    )
    private val SLIGHT_RIGHT_REGEX = Regex(
        """$WB(?:hafif(?:çe)?\s+sağ[a]?|sağa\s+(?:doğru|yönel(?:in|iniz|me)?)|sağdan\s+devam|sağ\s+şeritten|sağda\s+kal[ıi]?n?|keep\s+right|bear\s+right|slight(?:ly)?\s+right|stay\s+right)$WE""",
    )
    private val EXIT_CUE_REGEX = Regex("""$WB(?:ç[ıi]k[ıi][şs](?:tan)?|ayr[ıi]l[ıi]?n?|exit|ramp|off-ramp)$WE""")
    private val LEFT_WORD_REGEX = Regex("""$WB(?:sola|sol|soldan|left)$WE""")
    private val RIGHT_WORD_REGEX = Regex("""$WB(?:sağa|sağ|sağdan|right)$WE""")
    private val TURN_LEFT_REGEX = Regex(
        """$WB(?:sola\s+dön[üu]?n?|sola|turn\s+left|take\s+the\s+left|left\s+onto|left\s+turn|left\s+in)$WE|^\s*(?:left|sol)\s*$""",
    )
    private val TURN_RIGHT_REGEX = Regex(
        """$WB(?:sağa\s+dön[üu]?n?|sağa|turn\s+right|take\s+the\s+right|right\s+onto|right\s+turn|right\s+in)$WE|^\s*(?:right|sağ)\s*$""",
    )
    private val MERGE_REGEX = Regex("""$WB(?:kat[ıi]l[ıi]?n?|birleş[i]?n?|merge)$WE""")
    private val STRAIGHT_REGEX = Regex(
        """$WB(?:düz\s+devam|düz\s+gidin|düz|ileri\s+devam|(?:kuzey|güney|doğu|bat[ıi]|kuzeydoğu|kuzeybat[ıi]|güneydoğu|güneybat[ıi])\s+yönünde\s+ilerleyin|straight|continue\s+straight|continue\s+on|continue\s+for|head\s+(?:north|south|east|west|northeast|northwest|southeast|southwest|straight)|keep\s+going)$WE""",
    )

    private val ARRIVAL_NOUN_REGEX = Regex(
        """$WB(?:destination|your\s+stop|var[ıi][şs]\s+noktas[ıi]|var[ıi][şs]|hedefiniz|hedef|varacağ[ıi]n[ıi]z\s+yer)$WE""",
    )
    private val ARRIVAL_VERB_REGEX = Regex(
        """$WB(?:you\s+have\s+arrived|arrived|arrive\s+at|arriving\s+at|ulaşt[ıi]n[ıi]z|geldiniz|vard[ıi]n[ıi]z)$WE""",
    )
    private val ON_RIGHT_SIDE_REGEX = Regex("""$WB(?:on\s+(?:the|your)\s+right|sağda|sağinizda|sağ\s+tarafta)$WE""")
    private val ON_LEFT_SIDE_REGEX = Regex("""$WB(?:on\s+(?:the|your)\s+left|solda|solunuzda|sol\s+tarafta)$WE""")
    // Note: "left" is excluded here so "Your destination is on the left in 300 m"
    // is never mistaken for an away-summary; "<distance> left" is already caught
    // by ROUTE_SUMMARY_REGEX.
    private val AWAY_SUMMARY_REGEX = Regex("""$WB(?:away|uzakta|kald[ıi]|remaining)$WE""")

    private val MANEUVER_ICON = Regex(
        """(?:da_turn_|da_|quantum_ic_|ic_|notification_|nav_|navigation_|directions_|maneuver_)*""" +
            """(""" +
            """roundabout(?:_(?:right|left|sharp_right|sharp_left|slight_right|slight_left|straight|u_turn|uturn))?(?:_(?:exit_)?[1-9])?|""" +
            """rotary(?:_(?:right|left))?|""" +
            """u_turn(?:_(?:right|left))?|uturn(?:_(?:right|left))?|""" +
            """(?:exit|fork|off_ramp|on_ramp)_(?:sharp_|slight_)?(?:right|left)|""" +
            """merge(?:_(?:right|left|slight_right|slight_left))?|""" +
            """straight|continue_straight|""" +
            """(?:turn_)?(?:sharp|slight|keep|bear)_(?:right|left)|turn_(?:right|left)|""" +
            """(?:arrive|arrival|destination)_(?:right|left)|arrive|arrival|arrived|maneuver_destination""" +
            """)""" +
            """(?:_(?:black|white|day|night|auto|\d{1,3}(?:dp|px)?))*""",
    )

    /**
     * Decodes semantic resource names and exact drawable bitmap matches first;
     * falls back to [geometryMatches] only when neither resource names nor exact
     * drawable matches produced a candidate, so geometry inference can never
     * veto an unambiguous resource name.
     */
    fun resolveManeuverIcons(
        state: NavState,
        resourceNames: List<String>,
        bitmapMatches: List<NavState>,
        geometryMatches: List<NavState> = emptyList(),
    ): NavState {
        val resCandidates = resourceNames.mapNotNull { withManeuverIcon(state, it) }.toSet()
        if (resCandidates.size > 1) return state
        val bmpCandidates = bitmapMatches.toSet()
        if (bmpCandidates.size > 1) return state

        val resMatch = resCandidates.singleOrNull()
        val bmpMatch = bmpCandidates.singleOrNull()
        return when {
            resMatch != null && bmpMatch != null -> {
                if (resMatch.maneuver == bmpMatch.maneuver && resMatch.arrival == bmpMatch.arrival) {
                    resMatch.copy(exitNumber = kotlin.math.max(resMatch.exitNumber, bmpMatch.exitNumber))
                } else {
                    state
                }
            }
            resMatch != null -> resMatch
            bmpMatch != null -> bmpMatch
            else -> geometryMatches.toSet().singleOrNull() ?: state
        }
    }

    fun withManeuverIcon(state: NavState, resourceName: String): NavState? {
        if (state.maneuver != "none") return state
        val cue = MANEUVER_ICON.matchEntire(resourceName)?.groupValues?.get(1) ?: return null
        val arrival = when (cue) {
            "arrive_left", "arrival_left", "destination_left" -> "destination_left"
            "arrive_right", "arrival_right", "destination_right" -> "destination_right"
            "arrive", "arrived", "arrival", "maneuver_destination" -> "destination"
            else -> "none"
        }
        if (arrival != "none") {
            return state.copy(active = true, maneuver = "destination", arrival = arrival)
        }
        val (maneuver, exitNum) = when {
            cue.startsWith("roundabout") || cue.startsWith("rotary") -> {
                val exitDigit = Regex("""(?:_exit_|_)([1-9])$""").find(cue)?.groupValues?.get(1)?.toIntOrNull()
                    ?: state.exitNumber
                "roundabout" to exitDigit
            }
            cue.startsWith("u_turn") || cue.startsWith("uturn") -> "uturn" to 0
            (cue.startsWith("fork_") || cue.startsWith("exit_") ||
                cue.startsWith("off_ramp_") || cue.startsWith("on_ramp_")) && cue.endsWith("_left") -> "exit_left" to 0
            (cue.startsWith("fork_") || cue.startsWith("exit_") ||
                cue.startsWith("off_ramp_") || cue.startsWith("on_ramp_")) && cue.endsWith("_right") -> "exit_right" to 0
            cue.startsWith("merge") -> "merge" to 0
            cue == "straight" || cue == "continue_straight" -> "straight" to 0
            else -> classifyTurnClause(cue.replace('_', ' '))
        }
        if (maneuver == "none") return null
        return state.copy(
            active = true,
            maneuver = maneuver,
            exitNumber = if (maneuver == "roundabout") exitNum else 0,
        )
    }

    fun parse(
        title: String?,
        text: String?,
        bigText: String? = null,
        iconHint: String? = null,
        subText: String? = null,
        renderedTexts: Collection<String> = emptyList(),
        summaryText: String? = null,
    ): NavState {
        val titleClauses = extractClauses(title)
        val textClauses = extractClauses(text)
        val bigClauses = extractClauses(bigText) + renderedStepClauses(renderedTexts, subText, summaryText)
        val hintClauses = extractClauses(iconHint)

        // Preserve distinct field roles: primary fields (title, text, iconHint)
        // are evaluated ahead of expanded bigText metadata so a same-length
        // expanded metadata field never hides an explicit turn in text.
        val orderedClauses = buildList {
            addAll(hintClauses)
            addAll(titleClauses)
            for (c in textClauses) {
                if (c !in this) add(c)
            }
            for (c in bigClauses) {
                if (c !in this) add(c)
            }
            // Subtext often gives the total route distance. It can supply a
            // written instruction, but never a standalone step distance.
            addAll(extractClauses(subText))
        }
        if (orderedClauses.isEmpty()) return NavState()

        var turnManeuver = "none"
        var exitNumber = 0
        var arrivalCue = "none"
        val nonArrivalNorms = mutableListOf<String>()
        val arrivalClausesWithDistance = mutableListOf<String>()

        val nonArrivalTitleClauses = mutableListOf<String>()
        val nonArrivalTextClauses = mutableListOf<String>()
        val nonArrivalBigClauses = mutableListOf<String>()

        for (clause in titleClauses) {
            val norm = normalizeForMatch(clause)
            val arr = classifyArrivalClause(norm)
            if (arr != null) {
                if (arrivalCue == "none") arrivalCue = arr
                arrivalClausesWithDistance.add(clause)
            } else {
                nonArrivalTitleClauses.add(clause)
            }
        }
        for (clause in textClauses) {
            val norm = normalizeForMatch(clause)
            val arr = classifyArrivalClause(norm)
            if (arr != null) {
                if (arrivalCue == "none") arrivalCue = arr
                arrivalClausesWithDistance.add(clause)
            } else {
                nonArrivalTextClauses.add(clause)
            }
        }
        for (clause in bigClauses) {
            val norm = normalizeForMatch(clause)
            val arr = classifyArrivalClause(norm)
            if (arr != null) {
                if (arrivalCue == "none") arrivalCue = arr
                arrivalClausesWithDistance.add(clause)
            } else {
                nonArrivalBigClauses.add(clause)
            }
        }

        for (clause in orderedClauses) {
            val norm = normalizeForMatch(clause)
            val arr = classifyArrivalClause(norm)
            if (arr != null) {
                if (arrivalCue == "none") arrivalCue = arr
                continue
            }
            nonArrivalNorms.add(norm)
            val (m, exitNum) = classifyTurnClause(norm)
            if (m != "none" && turnManeuver == "none") {
                turnManeuver = m
                exitNumber = exitNum
            }
        }
        if (turnManeuver == "roundabout" && exitNumber == 0) {
            exitNumber = extractExitNumber(nonArrivalNorms.joinToString(" "))
        }

        val turnDistance = extractVerifiedTurnDistance(
            titleClauses = nonArrivalTitleClauses,
            textClauses = nonArrivalTextClauses,
            bigClauses = nonArrivalBigClauses,
        )
        // If there is no separate turn distance, allow a verified step distance
        // attached directly to an arrival cue (e.g. "Your destination is on the left in 300 m").
        val distance = if (turnDistance.isNotEmpty()) {
            turnDistance
        } else if (turnManeuver == "none") {
            arrivalClausesWithDistance.firstNotNullOfOrNull { c ->
                extractDistance(c).takeIf { it.isNotEmpty() }
            }.orEmpty()
        } else {
            ""
        }

        val effectiveManeuver = when {
            turnManeuver != "none" -> turnManeuver
            arrivalCue != "none" -> "destination"
            else -> "none"
        }

        val hasNavSignal = distance.isNotEmpty() || turnManeuver != "none" || arrivalCue != "none"
        if (!hasNavSignal) {
            return NavState()
        }

        return NavState(
            active = true,
            maneuver = effectiveManeuver,
            distance = distance,
            arrival = arrivalCue,
            exitNumber = exitNumber,
        )
    }

    private fun renderedStepClauses(texts: Collection<String>, subText: String?, summaryText: String?): List<String> {
        if (texts.isEmpty()) return emptyList()
        // Custom layouts may render route totals again as ordinary TextViews.
        // Keep layout text as a fallback, while primary step fields retain their own distance.
        val summaries = listOfNotNull(subText, summaryText).map(::cleanSpace)
        val summaryClauses = summaries.flatMap(::extractClauses).map(::normalizeForMatch).toSet()
        val summaryDistances = summaries.flatMap { DISTANCE_REGEX.findAll(it).toList() }
            .map { it.value.lowercase(Locale.ROOT).replace(" ", "") }.toSet()
        return texts.flatMap(::extractClauses).filterNot { clause ->
            normalizeForMatch(clause) in summaryClauses || (PURE_DISTANCE_REGEX.matches(clause) &&
                clause.lowercase(Locale.ROOT).replace(" ", "") in summaryDistances)
        }
    }

    private fun extractClauses(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        // Expand parenthesized/bracketed segments into separate clauses so
        // "Turn left in 300 m (12 km to destination)" drops only the summary.
        val expanded = PAREN_CLAUSE_REGEX.replace(raw) { m ->
            val inner = m.groupValues[1].ifEmpty { m.groupValues[2] }
            " · $inner · "
        }
        return expanded.split(CLAUSE_SPLIT_REGEX)
            .map { cleanSpace(it) }
            .filter { it.isNotEmpty() && !ROUTE_SUMMARY_REGEX.containsMatchIn(it) }
    }

    private fun extractVerifiedTurnDistance(
        titleClauses: List<String>,
        textClauses: List<String>,
        bigClauses: List<String>,
    ): String {
        for (clause in titleClauses) {
            if (!isNonTurnDestinationMetadata(normalizeForMatch(clause))) {
                val d = extractDistance(clause)
                if (d.isNotEmpty()) return d
            }
        }
        if (titleClauses.isEmpty()) {
            for (clause in textClauses) {
                if (!isNonTurnDestinationMetadata(normalizeForMatch(clause))) {
                    val d = extractDistance(clause)
                    if (d.isNotEmpty()) return d
                }
            }
            for (clause in bigClauses) {
                if (!isNonTurnDestinationMetadata(normalizeForMatch(clause))) {
                    val d = extractDistance(clause)
                    if (d.isNotEmpty()) return d
                }
            }
        } else {
            for (clause in textClauses + bigClauses) {
                if (PURE_DISTANCE_REGEX.matches(clause)) {
                    val d = extractDistance(clause)
                    if (d.isNotEmpty()) return d
                }
            }
        }
        return ""
    }

    private fun isNonTurnDestinationMetadata(norm: String): Boolean {
        if (ARRIVAL_NOUN_REGEX.containsMatchIn(norm) && AWAY_SUMMARY_REGEX.containsMatchIn(norm)) {
            return true
        }
        return false
    }

    private fun classifyArrivalClause(norm: String): String? {
        if (AWAY_SUMMARY_REGEX.containsMatchIn(norm) && DISTANCE_REGEX.containsMatchIn(norm)) {
            return null
        }
        val hasNoun = ARRIVAL_NOUN_REGEX.containsMatchIn(norm)
        val hasVerb = ARRIVAL_VERB_REGEX.containsMatchIn(norm)
        if (!hasNoun && !hasVerb) return null

        if (hasNoun && ON_RIGHT_SIDE_REGEX.containsMatchIn(norm)) return "destination_right"
        if (hasNoun && ON_LEFT_SIDE_REGEX.containsMatchIn(norm)) return "destination_left"
        if (hasVerb) return "destination"
        if (Regex("""^\s*(?:destination|var[ıi][şs]|hedef|var[ıi][şs]\s+noktas[ıi])\s*$""").matches(norm)) {
            return "destination"
        }
        return null
    }

    private fun classifyTurnClause(norm: String): Pair<String, Int> {
        if (isNonTurnDestinationMetadata(norm)) return "none" to 0

        if (ROUNDABOUT_REGEX.containsMatchIn(norm)) {
            return "roundabout" to extractExitNumber(norm)
        }
        if (UTURN_REGEX.containsMatchIn(norm)) return "uturn" to 0
        if (SHARP_LEFT_REGEX.containsMatchIn(norm)) return "sharp_left" to 0
        if (SHARP_RIGHT_REGEX.containsMatchIn(norm)) return "sharp_right" to 0
        if (SLIGHT_LEFT_REGEX.containsMatchIn(norm)) return "slight_left" to 0
        if (SLIGHT_RIGHT_REGEX.containsMatchIn(norm)) return "slight_right" to 0

        if (EXIT_CUE_REGEX.containsMatchIn(norm)) {
            if (LEFT_WORD_REGEX.containsMatchIn(norm)) return "exit_left" to 0
            if (RIGHT_WORD_REGEX.containsMatchIn(norm)) return "exit_right" to 0
            return "none" to 0
        }

        if (TURN_LEFT_REGEX.containsMatchIn(norm)) return "turn_left" to 0
        if (TURN_RIGHT_REGEX.containsMatchIn(norm)) return "turn_right" to 0
        if (MERGE_REGEX.containsMatchIn(norm)) return "merge" to 0
        if (STRAIGHT_REGEX.containsMatchIn(norm)) return "straight" to 0

        return "none" to 0
    }

    private fun cleanSpace(raw: String?): String =
        raw?.replace(Regex("""[\s\p{Zs}]+"""), " ")?.trim().orEmpty()

    private fun normalizeForMatch(raw: String): String =
        raw.lowercase(TR_LOCALE).replace('ı', 'i')

    private fun extractDistance(src: String): String {
        val m = DISTANCE_REGEX.find(src) ?: return ""
        return m.groupValues[1].replace(Regex("""\s+"""), " ").trim().take(16)
    }

    private fun extractExitNumber(norm: String): Int {
        for (re in EXIT_REGEXES) {
            val match = re.find(norm)
            if (match != null) {
                val n = match.groupValues[1].toIntOrNull()
                if (n != null && n in 1..9) return n
            }
        }
        if (norm.contains("çikiş") || norm.contains("exit")) {
            for ((word, num) in WORD_EXITS) {
                if (norm.contains("$word çikiş") || norm.contains("$word exit")) {
                    return num
                }
            }
        }
        return 0
    }

    /**
     * Classifies a monochrome maneuver arrow icon mask (`width` x `height`) when
     * the head-unit Google Maps notification contains only distance + street name
     * in text (`"400 m"`, `"Bakü Cd."`) and conveys the turn direction solely via
     * a rendered maneuver icon bitmap that does not match a static APK drawable.
     *
     * Restricts inference to single-component maneuver silhouettes with a valid
     * narrow bottom entry stem (or dual merge legs), returning `"none"` for
     * decorative icons (mute/volume, squares, rings, multi-part symbols).
     */
    fun classifyManeuverMask(
        width: Int,
        height: Int,
        isForeground: (x: Int, y: Int) -> Boolean,
    ): String {
        if (width < 8 || height < 8) return "none"
        var minX = width
        var maxX = -1
        var minY = height
        var maxY = -1
        var total = 0

        for (y in 0 until height) {
            for (x in 0 until width) {
                if (isForeground(x, y)) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    total++
                }
            }
        }
        val area = width * height
        if (total < 12 || total > area * 3 / 4) return "none"
        val bw = (maxX - minX + 1).coerceAtLeast(1)
        val bh = (maxY - minY + 1).coerceAtLeast(1)
        if (bw < 4 || bh < 6) return "none"

        fun rowRuns(y: Int): List<IntRange> {
            val runs = mutableListOf<IntRange>()
            var inRun = false
            var start = 0
            for (x in minX..maxX) {
                if (isForeground(x, y)) {
                    if (!inRun) {
                        inRun = true
                        start = x
                    }
                } else if (inRun) {
                    runs.add(start..(x - 1))
                    inRun = false
                }
            }
            if (inRun) runs.add(start..maxX)
            return runs
        }

        // 1. Every maneuver arrow is a single 8-connected foreground component.
        // Disconnected icons (e.g. volume_off with a slash, speaker waves, badges) -> "none".
        val visited = BooleanArray(width * height)
        var components = 0
        val stack = IntArray(width * height)
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val idx = y * width + x
                if (isForeground(x, y) && !visited[idx]) {
                    components++
                    if (components > 1) return "none"
                    var sp = 0
                    stack[sp++] = idx
                    visited[idx] = true
                    while (sp > 0) {
                        val cur = stack[--sp]
                        val cx = cur % width
                        val cy = cur / width
                        for (dy in -1..1) {
                            val ny = cy + dy
                            if (ny !in minY..maxY) continue
                            for (dx in -1..1) {
                                val nx = cx + dx
                                if (nx !in minX..maxX) continue
                                val nIdx = ny * width + nx
                                if (!visited[nIdx] && isForeground(nx, ny)) {
                                    visited[nIdx] = true
                                    stack[sp++] = nIdx
                                }
                            }
                        }
                    }
                }
            }
        }
        if (components != 1) return "none"

        // 2. Bottom stem check (bottom 22% of bounding box)
        val botStart = minY + (bh * 78) / 100
        val botRuns = (botStart..maxY).map { rowRuns(it) }.filter { it.isNotEmpty() }
        if (botRuns.isEmpty()) return "none"

        val avgBotWidth = botRuns.sumOf { runs ->
            runs.sumOf { it.last - it.first + 1 }
        }.toDouble() / botRuns.size.toDouble()
        if (avgBotWidth > kotlin.math.max(4.5, bw * 0.38)) return "none"

        val botTwoLegs = botRuns.count { it.size == 2 }
        val botOneLeg = botRuns.count { it.size == 1 }

        // 3. Merge icon: 2 converging legs at the bottom, 1 single centered stem/head in upper half
        val topHalfEnd = (minY + (bh * 45) / 100 - 1).coerceAtLeast(minY)
        val topHalfRuns = (minY..topHalfEnd).map { rowRuns(it) }
        val topSingle = topHalfRuns.count { it.size == 1 }
        if (botTwoLegs >= kotlin.math.max(2, botRuns.size / 2) &&
            topSingle >= kotlin.math.max(2, topHalfRuns.size / 2)
        ) {
            return "merge"
        }

        if (botOneLeg < kotlin.math.max(2, (botRuns.size * 2) / 3)) return "none"

        val singleBotRuns = botRuns.filter { it.size == 1 }.map { it[0] }
        val stemX = singleBotRuns.sumOf { (it.first + it.last) * 0.5 } / singleBotRuns.size
        val stemW = singleBotRuns.sumOf { (it.last - it.first + 1).toDouble() } / singleBotRuns.size
        val stemNx = (stemX - minX + 0.5) / bw

        // 4. Straight arrow: lower 58% is a single vertical stem aligned with stemX,
        // and the top arrowhead is symmetric around stemX.
        val lowerStart = minY + (bh * 42) / 100
        val lowerRuns = (lowerStart..maxY).map { rowRuns(it) }.filter { it.isNotEmpty() }
        val isStraightStem = lowerRuns.all { runs ->
            runs.size == 1 &&
                kotlin.math.abs(((runs[0].first + runs[0].last) * 0.5) - stemX) <= kotlin.math.max(1.2, bw * 0.08) &&
                (runs[0].last - runs[0].first + 1) <= stemW * 1.5
        }
        if (isStraightStem) {
            val topEnd = (lowerStart - 1).coerceAtLeast(minY)
            val topCenters = (minY..topEnd).mapNotNull { y ->
                val xs = (minX..maxX).filter { x -> isForeground(x, y) }
                if (xs.isEmpty()) null else xs.average()
            }
            if (topCenters.isNotEmpty() &&
                topCenters.all { tc -> kotlin.math.abs(tc - stemX) <= kotlin.math.max(1.5, bw * 0.12) }
            ) {
                return "straight"
            }
        }

        // 5. Fork (exit_left / exit_right): full-height vertical stem with its top 2 rows
        // centered directly over stemX, plus a side branch extending exclusively left or right
        // below the top arrowhead (from 30% to 78% of bh).
        val stemColMin = kotlin.math.round(stemX - stemW * 0.6).toInt().coerceAtLeast(minX)
        val stemColMax = kotlin.math.round(stemX + stemW * 0.6).toInt().coerceAtMost(maxX)
        val stemFullHeightRows = (minY..maxY).count { y ->
            (stemColMin..stemColMax).any { x -> isForeground(x, y) }
        }
        val tipEnd = (minY + 1).coerceAtMost(maxY)
        val topTipRuns = (minY..tipEnd).map { rowRuns(it) }.filter { it.isNotEmpty() }
        val topTipCenteredOnStem = topTipRuns.isNotEmpty() && topTipRuns.all { runs ->
            runs.size == 1 &&
                kotlin.math.abs(((runs[0].first + runs[0].last) * 0.5) - stemX) <= kotlin.math.max(1.6, bw * 0.12)
        }
        if (stemFullHeightRows >= bh * 0.92 && topTipCenteredOnStem) {
            var midLeftExt = 0
            var midRightExt = 0
            val headHalfW = kotlin.math.max(stemW * 1.3, bw * 0.25)
            val midYStart = minY + (bh * 30) / 100
            val midYEnd = (minY + (bh * 78) / 100 - 1).coerceAtLeast(midYStart)
            for (y in midYStart..midYEnd) {
                for (x in minX..maxX) {
                    if (isForeground(x, y)) {
                        if (x < stemX - headHalfW) midLeftExt++
                        else if (x > stemX + headHalfW) midRightExt++
                    }
                }
            }
            if (midLeftExt >= 4 && midRightExt == 0) return "exit_left"
            if (midRightExt >= 4 && midLeftExt == 0) return "exit_right"
        }

        // 6. Roundabout vs U-turn:
        // Case A: An enclosed 2D circular loop (e.g. Google Navigation SDK 8.1.0 ic_roundabout_right/left)
        // has interior background pixels that cannot reach the bounding box perimeter via 4-connected background pixels.
        val bgOutside = BooleanArray(width * height)
        val bgStack = IntArray(width * height)
        var bgSp = 0
        fun pushBg(x: Int, y: Int) {
            val idx = y * width + x
            if (!isForeground(x, y) && !bgOutside[idx]) {
                bgOutside[idx] = true
                bgStack[bgSp++] = idx
            }
        }
        for (y in minY..maxY) {
            pushBg(minX, y)
            pushBg(maxX, y)
        }
        for (x in minX..maxX) {
            pushBg(x, minY)
            pushBg(x, maxY)
        }
        while (bgSp > 0) {
            val cur = bgStack[--bgSp]
            val cx = cur % width
            val cy = cur / width
            if (cx > minX) pushBg(cx - 1, cy)
            if (cx < maxX) pushBg(cx + 1, cy)
            if (cy > minY) pushBg(cx, cy - 1)
            if (cy < maxY) pushBg(cx, cy + 1)
        }
        var enclosedHolePixels = 0
        for (y in (minY + 1) until maxY) {
            for (x in (minX + 1) until maxX) {
                val idx = y * width + x
                if (!isForeground(x, y) && !bgOutside[idx]) {
                    enclosedHolePixels++
                }
            }
        }
        if (enclosedHolePixels >= kotlin.math.max(4, (bw * bh * 3) / 100)) {
            return "roundabout"
        }

        // Case B: Open-arc roundabout (e.g. Material roundabout_left/right) vs U-turn:
        // Neither roundabout nor U-turn has a solid horizontal bar spanning >= 75% of bw in the top 42%.
        val topBarEnd = (minY + (bh * 42) / 100 - 1).coerceAtLeast(minY)
        val hasTopHorizontalBar = (minY..topBarEnd).any { y ->
            val runs = rowRuns(y)
            runs.size == 1 && (runs[0].last - runs[0].first + 1) >= bw * 0.75
        }
        val minGap = kotlin.math.max(2, (bw * 18) / 100)
        val upperGapStart = minY + (bh * 10) / 100
        val upperGapEnd = (minY + (bh * 50) / 100 - 1).coerceAtLeast(upperGapStart)
        val gapRowsUpper = (upperGapStart..upperGapEnd).count { y ->
            val runs = rowRuns(y)
            runs.size >= 2 && (runs.last().first - runs.first().last - 1) >= minGap
        }
        val lowMidStart = minY + (bh * 40) / 100
        val lowMidEnd = (minY + (bh * 72) / 100 - 1).coerceAtLeast(lowMidStart)
        val lowMidTwoRuns = (lowMidStart..lowMidEnd).count { y ->
            val runs = rowRuns(y)
            runs.size >= 2 && (runs.last().first - runs.first().last - 1) >= minGap
        }
        val highTopEnd = (minY + kotlin.math.max(2, (bh * 18) / 100) - 1).coerceAtLeast(minY)
        val highTopSingle = (minY..highTopEnd).count { y -> rowRuns(y).size == 1 }

        if (!hasTopHorizontalBar && gapRowsUpper >= kotlin.math.max(2, (bh * 12) / 100) && highTopSingle >= 1) {
            val arcStart = minY + (bh * 22) / 100
            val arcEnd = (minY + (bh * 50) / 100 - 1).coerceAtLeast(arcStart)
            val midArcRuns = (arcStart..arcEnd).map { rowRuns(it) }.filter { it.isNotEmpty() }
            if (midArcRuns.isNotEmpty()) {
                val inset = if (stemNx >= 0.5) {
                    val arcRight = midArcRuns.maxOf { it.last().last }.toDouble()
                    val stemRight = singleBotRuns.sumOf { it.last.toDouble() } / singleBotRuns.size
                    (arcRight - stemRight) / bw
                } else {
                    val arcLeft = midArcRuns.minOf { it.first().first }.toDouble()
                    val stemLeft = singleBotRuns.sumOf { it.first.toDouble() } / singleBotRuns.size
                    (stemLeft - arcLeft) / bw
                }
                if (inset >= 0.10) return "roundabout"
            }
            if (lowMidTwoRuns >= kotlin.math.max(2, (bh * 12) / 100)) return "uturn"
        }

        // 7. Sharp turn vs ordinary 90-deg turn vs slight turn
        var topMassX = 0.0
        var topMassN = 0
        for (y in minY..topHalfEnd) {
            for (x in minX..maxX) {
                if (isForeground(x, y)) {
                    topMassX += (x - minX + 0.5) / bw
                    topMassN++
                }
            }
        }
        if (topMassN == 0) return "none"
        val topNx = topMassX / topMassN
        val shift = topNx - stemNx

        var widestY = minY
        var widestSpan = 0
        for (y in minY..maxY) {
            val runs = rowRuns(y)
            if (runs.size == 1) {
                val span = runs[0].last - runs[0].first + 1
                if (span > widestSpan) {
                    widestSpan = span
                    widestY = y
                }
            }
        }
        val widestNy = (widestY - minY + 0.5) / bh

        if (shift <= -0.10) {
            if (widestSpan >= bw * 0.72 && widestNy >= 0.45) return "sharp_left"
            if (widestSpan < bw * 0.68) return "slight_left"
            return "turn_left"
        }

        if (shift >= 0.10) {
            if (widestSpan >= bw * 0.72 && widestNy >= 0.45) return "sharp_right"
            if (widestSpan < bw * 0.68) return "slight_right"
            return "turn_right"
        }

        return "none"
    }
}
