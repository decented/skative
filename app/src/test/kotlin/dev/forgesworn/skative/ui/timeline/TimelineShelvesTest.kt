package dev.forgesworn.skative.ui.timeline

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.MilestoneKind
import dev.forgesworn.skative.core.Milestones
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.DeckKind
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.PlayerDeck
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Timeline's session rows and the player's Timeline shelves are one
 * function's output (navigation overhaul §2, §3): what the rider sees on the
 * Timeline is what they swipe in the player -- the same sessions, the same
 * headings, the same clips in the same order, under the same filters.
 */
class TimelineShelvesTest {

    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour
    private val base = 1_757_000_000_000L

    private val bagTitles = BagShelves.Titles("l", "b", "l", "w", "f", "s")
    private val bagInputs = DeckResolver.BagInputs(ProgressionSettings(), bagTitles)

    private fun detail(
        id: String,
        session: String,
        at: Long,
        sport: Sport = Sport.SKATE,
        outcome: Outcome = Outcome.LANDED,
        spot: String? = null,
        line: String? = null,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = sport,
            trickId = "kickflip",
            contextId = "flat",
            label = id,
            clipId = "clip-$id",
            sessionId = session,
            performedAt = at,
            claimedAt = at,
            outcome = outcome,
            lineId = line,
        ),
        clip = null,
        source = null,
        session = Session(id = session, date = SessionGrouper.localDate(at), spotName = spot, createdAt = at),
    )

    private val claims = listOf(
        // Three evenings: a skate-only one, one with a scooter in it, and one with a line.
        detail("a1", "s1", base, spot = "Baldwins Lane"),
        detail("a2", "s1", base + hour, outcome = Outcome.BAIL),
        detail("a3", "s1", base + 2 * hour, outcome = Outcome.SKETCHY),
        detail("b1", "s2", base + day, spot = "Southbank"),
        detail("b2", "s2", base + day + hour, sport = Sport.SCOOTER),
        detail("b3", "s2", base + day + 2 * hour, sport = Sport.SCOOTER, outcome = Outcome.FAIL),
        detail("c1", "s3", base + 2 * day),
        detail("c2", "s3", base + 2 * day + hour, line = "line-1"),
        detail("c3", "s3", base + 2 * day + 2 * hour, line = "line-1"),
        // A sport the rider has switched off: not on the Timeline, so not in the player.
        detail("d1", "s4", base + 3 * day, sport = Sport.BMX),
    )

    private val all = TimelineShelves.Scope(listOf(Sport.SKATE, Sport.SCOOTER))

    /**
     * The rows exactly as the Timeline draws them: through the view model's
     * own path (B2 review P3-3) -- the session milestones, the row lookup and
     * the line split ([TimelineEntries.forSession]), then the chips' second
     * pass ([TimelineEntries.chips]) -- not [TimelineShelves.rows] alone.
     */
    private fun screen(scope: TimelineShelves.Scope, input: List<ClaimDetail> = claims) = runBlocking {
        // The view model reads only the enabled sports' claims.
        val read = input.filter { it.claim.sport in scope.sports }
        val detailsById = read.associateBy { it.claim.id }
        val sessionRows = TimelineShelves.rows(read, scope).associateBy { it.id }
        val bailClaimIds = read.filter { it.claim.outcome.isFailOrBail }.map { it.claim.id }.toSet()
        val entries = Milestones.crossSport(read.map { it.toFact() })
            .filter { it.kind == MilestoneKind.SESSION }
            .flatMap { milestone ->
                TimelineEntries.forSession(
                    milestone = milestone,
                    detailsById = detailsById,
                    sessionRows = sessionRows,
                    sticker = { id ->
                        detailsById[id]?.let { d ->
                            TimelineStickerUi(id, d.claim.sport, "", d.claim.trickId, d.claim.sessionId, d.claim.outcome)
                        }
                    },
                    attendeeLine = { null },
                    lineTricks = { 0 },
                )
            }
        TimelineEntries.chips(entries, scope.selected, scope.bailsOnly, bailClaimIds)
            .filter { it.kind == TimelineKind.SESSION }
            .map { Triple(it.shelfId.orEmpty(), it.heading, it.stickers.map { sticker -> sticker.claimId }) }
    }

    /** The rows exactly as the player pages them: what PlayerViewModel resolves from every claim, in any order. */
    private fun player(scope: TimelineShelves.Scope, input: List<ClaimDetail> = claims.shuffled(Random(7))) =
        DeckResolver.shelves(
            PlayerDeck.timeline(scope.key(), TimelineShelves.rowId("s1"), "a1"),
            input,
            bagInputs,
            title = "",
        ).map { Triple(it.id, it.title, it.items) }

    @Test
    fun `the Timeline's session rows are the player's shelves`() {
        assertEquals(screen(all), player(all))
    }

    @Test
    fun `the rows are in screen order and each session plays in the order it shows`() {
        assertEquals(
            listOf(
                // Newest session first; a line's tricks are the Timeline's Line entry, not session clips.
                Triple("session:s3", "🛹 ${SessionGrouper.localDate(base + 2 * day)}", listOf("c1")),
                Triple("session:s2", "🛹 🛴 Southbank · ${SessionGrouper.localDate(base + day)}", listOf("b1", "b2", "b3")),
                Triple("session:s1", "🛹 Baldwins Lane · ${SessionGrouper.localDate(base)}", listOf("a1", "a2", "a3")),
            ),
            player(all),
        )
    }

    @Test
    fun `a disabled sport is on neither the Timeline nor in the player`() {
        assertTrue(player(all).none { (_, _, items) -> "d1" in items })
        val withBmx = TimelineShelves.Scope(Sport.entries)
        assertEquals(screen(withBmx), player(withBmx))
        assertEquals("session:s4", player(withBmx).first().first)
    }

    @Test
    fun `the sport chip thins a session's clips and its heading, in the screen and the player alike`() {
        val scooter = all.copy(selected = Sport.SCOOTER)
        assertEquals(screen(scooter), player(scooter))
        assertEquals(
            listOf(Triple("session:s2", "🛴 Southbank · ${SessionGrouper.localDate(base + day)}", listOf("b2", "b3"))),
            player(scooter),
        )
    }

    @Test
    fun `the Bails chip keeps the fails and bails and drops the sessions with none`() {
        val bails = all.copy(bailsOnly = true)
        assertEquals(screen(bails), player(bails))
        // Sketchy is its own row elsewhere and is not a bail (§30): a1's session keeps only its bail.
        assertEquals(
            listOf("session:s2" to listOf("b3"), "session:s1" to listOf("a2")),
            player(bails).map { it.first to it.third },
        )
        val skateBails = bails.copy(selected = Sport.SKATE)
        assertEquals(screen(skateBails), player(skateBails))
        assertEquals(listOf("session:s1"), player(skateBails).map { it.first })
    }

    @Test
    fun `a session with no spot or date is still a row, called Session`() {
        val bare = detail("x1", "s9", base).copy(session = null)
        val rows = player(all, listOf(bare))
        assertEquals(listOf(Triple("session:s9", "🛹 Session", listOf("x1"))), rows)
    }

    @Test
    fun `the flat deck behind the rows is every row's clips, in order`() {
        val deck = PlayerDeck.timeline(all.key(), "session:s2", "b1")
        assertEquals(
            listOf("c1", "b1", "b2", "b3", "a1", "a2", "a3"),
            DeckResolver.resolve(deck, claims.shuffled(Random(3))).map { it.claim.id },
        )
    }

    @Test
    fun `the start is the tapped clip in the tapped row`() {
        val deck = PlayerDeck.timeline(all.key(), "session:s2", "b3")
        val shelves = DeckResolver.shelves(deck, claims, bagInputs, "")
        val cursor = dev.forgesworn.skative.ui.player.ShelfCursor.startPosition(shelves, deck.shelf, deck.startId)
        assertEquals(1 to 2, cursor)
    }

    @Test
    fun `the scope survives its route`() {
        listOf(
            all,
            all.copy(selected = Sport.SCOOTER),
            all.copy(bailsOnly = true),
            TimelineShelves.Scope(Sport.entries, Sport.BMX, true),
            TimelineShelves.Scope(emptyList()),
        ).forEach { scope ->
            assertEquals(scope, TimelineShelves.Scope.fromKey(scope.key()), scope.key())
        }
        // A sport this build does not know is dropped, not thrown on.
        assertEquals(listOf(Sport.SKATE), TimelineShelves.Scope.fromKey("skate,hoverboard").sports)
    }

    @Test
    fun `an old session or day route still resolves, as the one row it always was`() {
        val session = DeckResolver.shelves(PlayerDeck.session("s2", "b1"), claims, bagInputs, "title")
        assertEquals(listOf("session"), session.map { it.id })
        assertEquals(DeckKind.SESSION.routeValue, session.single().id)
    }
}
