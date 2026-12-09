package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.PlayerDeck
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Spot page's "Your clips here" and the player's Spot shelf are one
 * function's output (navigation overhaul §2, §3).
 */
class SpotShelvesTest {

    private val day = 24 * 60 * 60 * 1000L
    private val base = 1_757_000_000_000L
    private val bagInputs = DeckResolver.BagInputs(ProgressionSettings(), BagShelves.Titles("l", "b", "l", "w", "f", "s"))

    private fun detail(id: String, spot: String?, at: Long, sport: Sport = Sport.SKATE, outcome: Outcome = Outcome.LANDED) =
        ClaimDetail(
            claim = Claim(
                id = id, sport = sport, trickId = "kickflip", contextId = "flat", label = id, clipId = "clip-$id",
                sessionId = "s", performedAt = at, claimedAt = at, spotId = spot, outcome = outcome,
            ),
            clip = null, source = null, session = null,
        )

    private val claims = listOf(
        detail("a", "osm:way:1", base),
        detail("b", "osm:way:1", base + day, sport = Sport.SCOOTER, outcome = Outcome.BAIL),
        // Filmed at the same instant as "b": the id breaks the tie, in the page and the player alike.
        detail("c", "osm:way:1", base + day, outcome = Outcome.SKETCHY),
        detail("d", "osm:way:1", base + 2 * day),
        detail("elsewhere", "osm:way:2", base + 3 * day),
        detail("nowhere", null, base + 4 * day),
    )

    /** The page: the spot's own claims (what the database query hands the view model), drawn through the builder. */
    private fun screen(atSpot: List<ClaimDetail>) =
        SpotShelves.yourClipsHere(atSpot, "Your clips here").map { Triple(it.id, it.title, it.items) }

    private fun player(all: List<ClaimDetail>) = DeckResolver.shelves(
        PlayerDeck.spot("osm:way:1", "a"), all, bagInputs, title = "Your clips here",
    ).map { Triple(it.id, it.title, it.items) }

    @Test
    fun `the Spot page's row is the player's shelf`() {
        val atSpot = claims.filter { it.claim.spotId == "osm:way:1" }
        repeat(4) { seed ->
            assertEquals(screen(atSpot.shuffled(Random(seed))), player(claims.shuffled(Random(50 + seed))))
        }
    }

    @Test
    fun `one row of every sport's clips here, newest first`() {
        assertEquals(
            listOf(Triple(SpotShelves.YOUR_CLIPS, "Your clips here", listOf("d", "b", "c", "a"))),
            player(claims),
        )
    }

    @Test
    fun `a spot with none of the rider's clips has no row`() {
        assertEquals(emptyList(), player(claims.filter { it.claim.spotId != "osm:way:1" }))
    }

    @Test
    fun `the Bag map's sheet at the same spot stays its own row`() {
        val sheet = DeckResolver.shelves(
            PlayerDeck.mapSpot("osm:way:1", Sport.SKATE.id, "a"), claims, bagInputs, title = "Baldwins Lane",
        )
        assertEquals(listOf("map:skate"), sheet.map { it.id })
        assertEquals(listOf("d", "c", "a"), sheet.single().items)
    }
}
