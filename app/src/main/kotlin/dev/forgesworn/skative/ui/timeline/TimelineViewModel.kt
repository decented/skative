package dev.forgesworn.skative.ui.timeline

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.Milestone
import dev.forgesworn.skative.core.MilestoneKind
import dev.forgesworn.skative.core.Milestones
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.social.FirstOnSkative
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

enum class TimelineKind { MILESTONE, SESSION, LINE }

data class TimelineStickerUi(
    val claimId: String,
    val sport: Sport,
    val stickerPath: String,
    val trickName: String,
    /** The session this clip belongs to: the deck its thumbnail opens (§20b). */
    val sessionId: String = "",
    /** How the clip went: the card wears the badge of a not-landed one (§20a). */
    val outcome: Outcome = Outcome.LANDED,
)

/**
 * One row of the timeline. [sport] is null when the entry belongs to the
 * rider rather than to a sport -- their first clip ever, a spot they had
 * never been to, an evening's session -- because sessions and spots are
 * shared across sports (§9) and a rider only has one of each.
 */
data class TimelineEntryUi(
    val at: Long,
    val sport: Sport?,
    val kind: TimelineKind,
    val milestoneKind: MilestoneKind? = null,
    val title: String = "",
    val stickers: List<TimelineStickerUi> = emptyList(),
    /**
     * "Here with you: A, B" (§5), or null when nobody was scanned in.
     *
     * `FriendsViewModel.markPresentToday` writes a `session_attendees` row
     * per in-person QR scan, but nothing read them back (review round 6, gap
     * survey item 9) -- so a session's own row never said who else was
     * there, even though the scan that put a friend there happened in this
     * same session. [TimelineAttendees.line] is the one-line rendering.
     */
    val attendeeLine: String? = null,
    /** For a [TimelineKind.LINE] row: the line a tap opens (§25o). */
    val lineId: String? = null,
    /**
     * For a [TimelineKind.SESSION] row: its heading as shown (the sports'
     * emoji, then [title]), and the id of the player row it is
     * ([TimelineShelves.Row]), which is what a tap opens and what Back returns to.
     */
    val heading: String = "",
    val shelfId: String? = null,
)

/**
 * The Bails filter (decisions-v0.2 §14).
 *
 * A timeline entry is a session or a milestone, not a clip, so "show me the
 * bails" cannot be a predicate over entries -- it has to reach inside a
 * session and keep only the slams, then drop the sessions that had none.
 * Milestones go entirely: there is no such thing as a bail milestone, and
 * leaving "first landed: ollie" in a bails view would be a lie.
 *
 * Pure, and here rather than in the view model, because it is the only part of
 * the timeline whose correctness is not obvious by reading it.
 */
object TimelineBails {
    fun filter(entries: List<TimelineEntryUi>, bailClaimIds: Set<String>): List<TimelineEntryUi> = entries
        .filter { it.kind == TimelineKind.SESSION || it.kind == TimelineKind.LINE }
        .map { entry -> entry.copy(stickers = entry.stickers.filter { it.claimId in bailClaimIds }) }
        .filter { it.stickers.isNotEmpty() }
}

/**
 * How the Timeline turns its session rows into entries, and what its chips
 * then leave (B2 review P3-3).
 *
 * Pure, and out of the view model, so the test that holds the Timeline's rows
 * equal to the player's goes through the screen's own path -- the row lookup,
 * the line split, the chips' second pass -- rather than [TimelineShelves.rows]
 * alone, which a change here could leave behind with the test still green.
 * What needs the database comes in as functions.
 */
object TimelineEntries {

    /**
     * One session milestone's entries: a Line entry per line filmed in it
     * (§25o, "Line · 3 tricks"), then the session's own row when the scope
     * keeps it -- [sessionRows]' clips, in its order, under its heading.
     */
    suspend fun forSession(
        milestone: Milestone,
        detailsById: Map<String, ClaimDetail>,
        sessionRows: Map<String, TimelineShelves.Row>,
        sticker: (String) -> TimelineStickerUi?,
        attendeeLine: suspend (sessionId: String) -> String?,
        lineTricks: suspend (lineId: String) -> Int,
    ): List<TimelineEntryUi> {
        val entries = mutableListOf<TimelineEntryUi>()
        val stickers = milestone.sessionClaimIds.mapNotNull(sticker)
        val anchor = milestone.sessionClaimIds.firstOrNull()?.let { detailsById[it] }
        val title = listOfNotNull(anchor?.session?.spotName, anchor?.session?.date).joinToString(" · ")
        // §25o: a line's tricks are one row of their own, "Line · 3
        // tricks", in the session's place rather than three loose
        // stickers; the rest of the evening stays a session row.
        val lineIdOf = { s: TimelineStickerUi -> detailsById[s.claimId]?.claim?.lineId }
        val (inLines, loose) = stickers.partition { lineIdOf(it) != null }
        for ((lineId, group) in inLines.groupBy { lineIdOf(it) }) {
            lineId ?: continue
            val tricks = lineTricks(lineId).takeIf { it > 0 } ?: group.size
            entries += TimelineEntryUi(
                at = group.mapNotNull { detailsById[it.claimId]?.claim?.performedAt }.minOrNull() ?: milestone.at,
                sport = null,
                kind = TimelineKind.LINE,
                title = "Line · $tricks tricks" + (title.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                stickers = group,
                lineId = lineId,
            )
        }
        // The session's own row comes from the one function the player
        // pages its rows with ([TimelineShelves]): same clips, same
        // order, same heading. What a sport chip or the Bails chip
        // leaves out is already out of it.
        val row = sessionRows[TimelineShelves.rowId(milestone.sessionId.orEmpty())] ?: return entries
        val stickersById = loose.associateBy { it.claimId }
        entries += TimelineEntryUi(
            at = row.at,
            sport = null,
            kind = TimelineKind.SESSION,
            title = row.title,
            heading = row.heading,
            shelfId = row.id,
            stickers = row.claimIds.mapNotNull { stickersById[it] },
            attendeeLine = anchor?.claim?.sessionId?.let { attendeeLine(it) },
        )
        return entries
    }

    /** The sport chip and the Bails chip over every entry, newest first. */
    fun chips(
        entries: List<TimelineEntryUi>,
        selected: Sport?,
        bailsOnly: Boolean,
        bailClaimIds: Set<String>,
    ): List<TimelineEntryUi> {
        val bySport = if (selected == null) entries else entries.mapNotNull { entry ->
            when {
                entry.sport == selected -> entry
                // Another sport's trick milestone: not this filter's business.
                entry.sport != null -> null
                // A session is one evening, so filtering by sport keeps the
                // evening and drops the stickers that belong to another sport.
                entry.kind == TimelineKind.SESSION || entry.kind == TimelineKind.LINE ->
                    entry.copy(stickers = entry.stickers.filter { it.sport == selected })
                        .takeIf { it.stickers.isNotEmpty() }
                // "Your first clip ever" and "new spot" are the rider's, not a
                // sport's, so they stay whichever chip is lit.
                else -> entry
            }
        }
        return (if (bailsOnly) TimelineBails.filter(bySport, bailClaimIds) else bySport)
            .sortedByDescending { it.at }
    }
}

data class TimelineMonthGroup(val label: String, val entries: List<TimelineEntryUi>)

/**
 * "Here with you: A, B" (§5, review round 6 gap survey item 9).
 *
 * Pure, and separate from the view model for the reason [TimelineBails] is:
 * turning a list of names into the one line a session row shows is the part
 * of this worth reading in isolation, not the query behind it.
 */
object TimelineAttendees {
    fun line(names: List<String>): String? =
        names.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "Here with you: $it" }
}

data class TimelineUiState(
    val loading: Boolean = true,
    val sports: List<Sport> = emptyList(),
    val selectedSport: Sport? = null,
    val bailsOnly: Boolean = false,
    val groups: List<TimelineMonthGroup> = emptyList(),
) {
    val isEmpty: Boolean get() = !loading && groups.isEmpty()
}

/**
 * The cross-sport progression history (spec §18): sessions with their
 * stickers, and milestones, reverse-chronological and grouped by month.
 */
class TimelineViewModel(
    application: Application,
    private val enabledSports: List<Sport>,
    /**
     * Where the chips live (B2 review P3-2): a player opened under a lit chip
     * keeps it in its route across process death, and Back has to come back
     * to the Timeline that drew the rows it was swiping, not a reset one.
     */
    private val handle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val selectedSport = handle.getStateFlow<String?>(SPORT_KEY, null).map { id -> Sport.fromIdOrNull(id) }
    private val bailsOnly = handle.getStateFlow(BAILS_KEY, false)

    private val _state = MutableStateFlow(TimelineUiState(sports = enabledSports))
    val state: StateFlow<TimelineUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val perSportClaims = enabledSports.map { sport ->
                container.scrapbook.observeClaims(sport).let { flow -> flow to sport }
            }
            if (perSportClaims.isEmpty()) {
                _state.value = TimelineUiState(loading = false, sports = enabledSports)
                return@launch
            }
            combine(
                combine(perSportClaims.map { (flow, sport) -> flow.map { claims -> sport to claims } }) { it.toList() },
                selectedSport,
                bailsOnly,
                container.progressionPreferences.settings,
            ) { rows, selected, bails, settings -> Timeline(rows.toList(), selected, bails, settings) }
                .collect { input ->
                    _state.value = buildState(input.rows.toMap(), input.selected, input.bailsOnly, input.settings)
                }
        }
    }

    fun selectSport(sport: Sport?) {
        handle[SPORT_KEY] = sport?.id
    }

    /** §14's Bails chip: the slams, session by session, with the milestones dropped. */
    fun showBailsOnly(only: Boolean) {
        handle[BAILS_KEY] = only
    }

    /** What one pass of [buildState] needs, so the combine can stay readable. */
    private data class Timeline(
        val rows: List<Pair<Sport, List<ClaimDetail>>>,
        val selected: Sport?,
        val bailsOnly: Boolean,
        val settings: ProgressionSettings,
    )

    private suspend fun buildState(
        claimsBySport: Map<Sport, List<ClaimDetail>>,
        selected: Sport?,
        bailsOnly: Boolean,
        settings: ProgressionSettings,
    ): TimelineUiState {
        val entries = mutableListOf<TimelineEntryUi>()
        val everyClaim = claimsBySport.entries.flatMap { (sport, claims) -> claims.map { sport to it } }
        val bailClaimIds = everyClaim
            // §20a: the one chip covers both not-landed outcomes -- bail and
            // fail, not sketchy (§30), which keeps a row of its own elsewhere
            // and must not leak into "Fails & Bails" here either.
            .filter { (_, detail) -> detail.claim.outcome.isFailOrBail }
            .map { (_, detail) -> detail.claim.id }
            .toSet()
        val detailsById = everyClaim.associate { (_, detail) -> detail.claim.id to detail }
        val sportByClaimId = everyClaim.associate { (sport, detail) -> detail.claim.id to sport }
        val catalogues = claimsBySport.keys.associateWith { container.catalogue.catalogue(it) }
        val storage = container.mediaStorage

        val sessionRows = TimelineShelves.rows(
            everyClaim.map { (_, detail) -> detail },
            TimelineShelves.Scope(enabledSports, selected, bailsOnly),
        ).associateBy { it.id }

        // Cross-sport, computed once over every claim: a rider has one first
        // clip ever, one first visit to a spot, and one session per evening
        // however many sports they filmed in it (§9). Per sport this used to
        // draw the same card twice and split the session in half.
        for (milestone in Milestones.crossSport(everyClaim.map { (_, detail) -> detail.toFact() })) {
            if (milestone.kind == MilestoneKind.SESSION) {
                entries += TimelineEntries.forSession(
                    milestone = milestone,
                    detailsById = detailsById,
                    sessionRows = sessionRows,
                    sticker = { id ->
                        val detail = detailsById[id]
                        val sport = sportByClaimId[id]
                        if (detail == null || sport == null) {
                            null
                        } else {
                            TimelineStickerUi(
                                claimId = id,
                                sport = sport,
                                stickerPath = storage.stickerFile(detail.claim.clipId).absolutePath,
                                trickName = catalogues[sport]?.trick(detail.claim.trickId)?.name ?: detail.claim.trickId,
                                sessionId = detail.claim.sessionId,
                                outcome = detail.claim.outcome,
                            )
                        }
                    },
                    // §5: who a QR scan marked present at this same session.
                    attendeeLine = { sessionId ->
                        val names = container.database.sessionAttendeeDao().observeForSession(sessionId).first()
                            .map { attendee ->
                                container.friends.friend(attendee.pubkey)?.displayName ?: shortAttendeeKey(attendee.pubkey)
                            }
                        TimelineAttendees.line(names)
                    },
                    lineTricks = { lineId -> container.lines.trickCount(lineId) },
                )
            } else {
                entries += TimelineEntryUi(
                    at = milestone.at,
                    sport = null,
                    kind = TimelineKind.MILESTONE,
                    milestoneKind = milestone.kind,
                    title = titleFor(milestone, catalogue = null),
                )
            }
        }

        // Per sport, because trick ids collide across catalogues: "ollie"
        // names a different trick on a scooter than on a skateboard.
        for ((sport, claims) in claimsBySport) {
            if (claims.isEmpty()) continue
            val catalogue = catalogues.getValue(sport)
            for (milestone in Milestones.perSport(claims.map { it.toFact() }, settings)) {
                entries += TimelineEntryUi(
                    at = milestone.at,
                    sport = sport,
                    kind = TimelineKind.MILESTONE,
                    milestoneKind = milestone.kind,
                    title = titleFor(milestone, catalogue),
                )
            }
        }

        // "First on record: <trick> at <spot>" (§25e). Cross-device, unlike
        // every milestone above: whether an own claim was the earliest the
        // app knows of at its spot turns on remote claims too, so it cannot
        // come out of core's Milestones (see MilestoneKind.FIRST_ON_RECORD's
        // kdoc). One query per spot the rider has landed something at, the
        // session-attendees loop above's reason: this is the read-time
        // derivation decisions-v0.2 §25e asks for, not a stored fact.
        val me = container.signers.activePubkey.value.orEmpty().lowercase()
        val ownLandedBySpot = everyClaim
            .filter { (_, detail) -> detail.claim.outcome == Outcome.LANDED && detail.claim.spotId != null }
            .groupBy { (_, detail) -> detail.claim.spotId }
        for ((spotId, atSpot) in ownLandedBySpot) {
            spotId ?: continue
            // A rider's own Public claim can echo back as a remote row too --
            // FirstOnSkative's own [me] guard drops it, so it never competes
            // with itself for "who was earliest".
            val remoteAtThisSpot = container.feed.observeAtSpot(spotId).first()
            val firstClaimIds = FirstOnSkative.choose(atSpot.map { (_, detail) -> detail.claim }, remoteAtThisSpot, me)
                .mapNotNull { it.ownClaimId }
                .toSet()
            for ((sport, detail) in atSpot) {
                if (detail.claim.id !in firstClaimIds) continue
                entries += TimelineEntryUi(
                    at = detail.claim.performedAt,
                    sport = sport,
                    kind = TimelineKind.MILESTONE,
                    milestoneKind = MilestoneKind.FIRST_ON_RECORD,
                    title = "First on record: ${detail.claim.label} at ${detail.spotLabel ?: "this spot"}",
                )
            }
        }

        val filtered = TimelineEntries.chips(entries, selected, bailsOnly, bailClaimIds)
        val groups = filtered
            .groupBy { monthLabel(it.at) }
            .map { (label, group) -> TimelineMonthGroup(label, group) }

        return TimelineUiState(
            loading = false,
            sports = enabledSports,
            selectedSport = selected,
            bailsOnly = bailsOnly,
            groups = groups,
        )
    }

    /** [catalogue] is null for the cross-sport milestones, which name no trick. */
    private fun titleFor(milestone: Milestone, catalogue: Catalogue?): String {
        val trickName = milestone.trickId?.let { catalogue?.trick(it)?.name ?: it }
        val contextName = milestone.contextId?.let { catalogue?.context(it)?.name ?: it }
        return when (milestone.kind) {
            MilestoneKind.FIRST_CLIP_EVER -> "Your first clip ever"
            MilestoneKind.FIRST_LANDED -> "First landed: $trickName on $contextName"
            MilestoneKind.FIRST_ON_NEW_CONTEXT -> "$trickName, now on $contextName too"
            MilestoneKind.IN_THE_BAG -> "$trickName on $contextName is in the bag"
            MilestoneKind.NEW_SPOT -> "New spot: ${milestone.spotName ?: "Unnamed spot"}"
            MilestoneKind.SESSION -> ""
            // core.Milestones never produces this one -- see its kdoc. The
            // entry is built, title included, directly in buildState.
            MilestoneKind.FIRST_ON_RECORD -> ""
        }
    }

    /** A friend with no display name is still shown as someone, not a blank. */
    private fun shortAttendeeKey(pubkey: String): String =
        if (pubkey.length <= 12) pubkey else pubkey.take(6) + "…" + pubkey.takeLast(4)

    private fun monthLabel(at: Long): String =
        Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault()))

    companion object {
        private const val SPORT_KEY = "timeline_sport"
        private const val BAILS_KEY = "timeline_bails_only"

        fun factory(application: Application, enabledSports: List<Sport>): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    TimelineViewModel(application, enabledSports, extras.createSavedStateHandle()) as T
            }
    }
}
