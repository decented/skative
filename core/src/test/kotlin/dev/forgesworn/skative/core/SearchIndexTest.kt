package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SearchIndex] finds tricks, contexts, spots and the rider's own claims by
 * name (spec §34): searching "tailwhip" should surface the whole family, not
 * one database row, and results come back grouped by kind.
 */
class SearchIndexTest {

    private val skate = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = listOf(
            Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT),
            Context(id = "ledge", name = "Ledge", aliases = listOf("box"), category = ContextCategory.STREET),
        ),
        modifiers = emptyList(),
        tricks = listOf(
            Trick(id = "ollie", name = "Ollie", family = "ollie", difficulty = 2, description = "", contexts = listOf("flat")),
            Trick(
                id = "kickflip",
                name = "Kickflip",
                aliases = listOf("magic flip"),
                family = "flip",
                difficulty = 3,
                description = "",
                contexts = listOf("flat"),
            ),
        ),
        progressions = emptyList(),
    )

    private val scooter = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "scooter", name = "Scootering", catalogueVersion = 1, emoji = "🛴"),
        contexts = emptyList(),
        modifiers = emptyList(),
        tricks = listOf(
            Trick(
                id = "tailwhip",
                name = "Tailwhip",
                family = "whip",
                difficulty = 3,
                description = "",
                contexts = listOf("flat"),
            ),
        ),
        progressions = emptyList(),
    )

    private val catalogues = mapOf(Sport.SKATE to skate, Sport.SCOOTER to scooter)

    private val spots = listOf(
        SearchableSpot(id = "spot-1", name = "Manchester Skatepark"),
        SearchableSpot(id = "spot-2", name = "Home ledge"),
    )

    private val claims = listOf(
        SearchableClaim(claimId = "c1", sport = Sport.SKATE, label = "Kickflip on Flat ground"),
        SearchableClaim(claimId = "c2", sport = Sport.SCOOTER, label = "Tailwhip on Flat ground"),
    )

    private fun search(query: String) = SearchIndex.search(catalogues, spots, claims, query)

    @Test
    fun `a blank query returns nothing`() {
        val result = search("  ")
        assertTrue(result.isEmpty)
    }

    @Test
    fun `finds a trick by name across sports`() {
        val result = search("tailwhip")
        assertTrue(result.tricks.any { it.id == "tailwhip" && it.sport == Sport.SCOOTER })
    }

    @Test
    fun `finds a trick by alias`() {
        val result = search("magic flip")
        assertTrue(result.tricks.any { it.id == "kickflip" })
    }

    @Test
    fun `finds a context by alias`() {
        val result = search("box")
        assertTrue(result.contexts.any { it.id == "ledge" })
    }

    @Test
    fun `finds a spot by name`() {
        val result = search("manchester")
        assertEquals(listOf("spot-1"), result.spots.map { it.id })
    }

    @Test
    fun `finds the rider's own claims by label`() {
        val result = search("kickflip")
        assertTrue(result.claims.any { it.id == "c1" })
    }

    @Test
    fun `results are grouped by kind not mixed together`() {
        val result = search("flat")
        assertTrue(result.contexts.isNotEmpty())
        assertTrue(result.claims.isNotEmpty())
        assertTrue(result.contexts.all { it.kind == SearchResultKind.CONTEXT })
        assertTrue(result.claims.all { it.kind == SearchResultKind.CLAIM })
    }
}
