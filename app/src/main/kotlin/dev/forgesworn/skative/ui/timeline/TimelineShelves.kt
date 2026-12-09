package dev.forgesworn.skative.ui.timeline

import dev.forgesworn.skative.core.MilestoneKind
import dev.forgesworn.skative.core.Milestones
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.player.Shelf

/**
 * The Timeline's rows of clips, in screen order (navigation overhaul §2, §3).
 *
 * One row per session, newest session first, each holding its clips in the
 * order the session row shows them (the order they were filmed). The one
 * function both the Timeline and the player build their rows with: the screen
 * draws a session's stickers from [Row.claimIds], the player pages the same
 * ids under the same [Row.heading].
 *
 * What is not a row: a line's tricks (the Timeline shows a line as its own
 * entry, and a tap on it opens the line, not the player), and the milestones.
 *
 * The rows depend on the Timeline's filters, so they travel in the route as a
 * [Scope]: which sports are enabled, the sport chip, and the Bails chip.
 */
object TimelineShelves {

    /** What a session with neither a spot nor a date is called. */
    const val UNTITLED_SESSION = "Session"

    /**
     * Which claims the Timeline was showing: the enabled sports the screen
     * reads, the one sport its chip picked (if any), and whether the Bails
     * chip was on. [key] is the route's deck key.
     */
    data class Scope(
        val sports: List<Sport>,
        val selected: Sport? = null,
        val bailsOnly: Boolean = false,
    ) {
        fun key(): String =
            sports.joinToString(",") { it.id } +
                (selected?.let { SELECTED + it.id } ?: "") +
                if (bailsOnly) BAILS else ""

        companion object {
            private const val SELECTED = "@"
            private const val BAILS = "!bails"

            /** Reads a key back. An id this build does not know is dropped: a route is untrusted input. */
            fun fromKey(key: String): Scope {
                val bails = key.endsWith(BAILS)
                val body = key.removeSuffix(BAILS)
                val enabled = body.substringBefore(SELECTED)
                    .split(',')
                    .mapNotNull { Sport.fromIdOrNull(it) }
                    .distinct()
                val selected = if (SELECTED in body) Sport.fromIdOrNull(body.substringAfter(SELECTED)) else null
                return Scope(enabled, selected, bails)
            }
        }
    }

    /** One session row as the Timeline draws it, before it is a [Shelf]. */
    data class Row(
        val id: String,
        /** When the session began: what the Timeline orders and groups its entries by. */
        val at: Long,
        /** The session's name without its sports ("Baldwins Lane · 2026-09-14"), blank if it has none. */
        val title: String,
        /** The row's heading as shown: the sports' emoji, then the name. */
        val heading: String,
        /** The clips the row shows, in the order it shows them. */
        val claimIds: List<String>,
    ) {
        fun shelf() = Shelf(id, heading, claimIds)
    }

    /** The row id of the session [sessionId]. */
    fun rowId(sessionId: String): String = "session:$sessionId"

    /** The emoji of every sport the session's clips are from, in chip order, then the name. */
    fun heading(sports: Collection<Sport>, title: String): String =
        sports.distinct().sortedBy { it.ordinal }.joinToString("") { "${it.emoji} " } +
            title.ifBlank { UNTITLED_SESSION }

    /**
     * The session rows for [claims] under [scope], newest session first.
     *
     * [claims] is every claim the caller has; the scope's sports pick the ones
     * the Timeline reads. Sessions are cut across the enabled sports (a rider
     * has one session per evening, however many sports they filmed in it,
     * decisions §9), and only then do the sport and Bails chips thin a
     * session's clips; a session left with none is not a row.
     */
    fun rows(claims: List<ClaimDetail>, scope: Scope): List<Row> {
        val read = claims.filter { it.claim.sport in scope.sports }
        val byId = read.associateBy { it.claim.id }
        return Milestones.crossSport(read.map { it.toFact() })
            .filter { it.kind == MilestoneKind.SESSION }
            .mapNotNull { session ->
                val inSession = session.sessionClaimIds.mapNotNull { byId[it] }
                val shown = inSession
                    // A line's tricks are the Timeline's "Line" entry, not a session row.
                    .filter { it.claim.lineId == null }
                    .filter { scope.selected == null || it.claim.sport == scope.selected }
                    .filter { !scope.bailsOnly || it.claim.outcome.isFailOrBail }
                if (shown.isEmpty()) return@mapNotNull null
                val anchor = inSession.first()
                val title = listOfNotNull(anchor.session?.spotName, anchor.session?.date).joinToString(" · ")
                Row(
                    id = rowId(session.sessionId.orEmpty()),
                    at = session.at,
                    title = title,
                    heading = heading(shown.map { it.claim.sport }, title),
                    claimIds = shown.map { it.claim.id },
                )
            }
            // Stable: sessions that began together keep the order the milestones came in.
            .sortedByDescending { it.at }
    }

    /** The same rows as player shelves. */
    fun shelves(claims: List<ClaimDetail>, scope: Scope): List<Shelf> = rows(claims, scope).map { it.shelf() }
}
