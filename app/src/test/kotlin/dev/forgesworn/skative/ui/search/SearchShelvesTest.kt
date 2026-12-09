package dev.forgesworn.skative.ui.search

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.SearchIndex
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.PlayerDeck
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Search's "Your clips" row and the player's Search shelf are one function's
 * output (navigation overhaul §2, §3): the clips the search found, in result
 * order.
 */
class SearchShelvesTest {

    private val day = 24 * 60 * 60 * 1000L
    private val base = 1_757_000_000_000L
    private val bagInputs = DeckResolver.BagInputs(ProgressionSettings(), BagShelves.Titles("l", "b", "l", "w", "f", "s"))

    private fun detail(id: String, label: String, at: Long, sport: Sport = Sport.SKATE) = ClaimDetail(
        claim = Claim(
            id = id, sport = sport, trickId = "kickflip", contextId = "flat", label = label, clipId = "clip-$id",
            sessionId = "s", performedAt = at, claimedAt = at, outcome = Outcome.LANDED,
        ),
        clip = null, source = null, session = null,
    )

    private val claims = listOf(
        detail("a", "Kickflip on flat", base),
        detail("b", "Kickflip", base + day),
        detail("c", "Backside kickflip down the 5", base + 2 * day),
        detail("d", "Kickflip", base + 3 * day, sport = Sport.SCOOTER),
        detail("e", "Heelflip", base + 4 * day),
    )

    /** The screen: the view model's results from the claims in its own database order, drawn through the shelf. */
    private fun screen(inDbOrder: List<ClaimDetail>, query: String) = SearchShelves.shelf(
        SearchIndex.search(emptyMap(), emptyList(), SearchShelves.searchable(inDbOrder), query).claims,
        "Your clips",
    ).map { Triple(it.id, it.title, it.items) }

    private fun player(all: List<ClaimDetail>, query: String) = DeckResolver.shelves(
        PlayerDeck.search(query, "b"), all, bagInputs, title = "Your clips",
    ).map { Triple(it.id, it.title, it.items) }

    @Test
    fun `Search's row is the player's shelf, whatever order the database hands the claims in`() {
        listOf("kickflip", "flip", "Kick Flip", "heel").forEach { query ->
            repeat(4) { seed ->
                assertEquals(
                    screen(claims.shuffled(Random(seed)), query),
                    player(claims.shuffled(Random(40 + seed)), query),
                    query,
                )
            }
        }
    }

    @Test
    fun `the clips are in result order, the best match first and then newest`() {
        // "Kickflip" is an exact match for b and d (newest first); the others merely contain it.
        assertEquals(
            listOf(Triple(SearchShelves.CLIPS, "Your clips", listOf("d", "b", "a", "c"))),
            player(claims, "kickflip"),
        )
    }

    @Test
    fun `a query that finds no clip has no row`() {
        assertEquals(emptyList(), player(claims, "nosuchtrick"))
        assertEquals(emptyList(), player(claims, "   "))
    }
}
