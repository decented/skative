package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The key a search row is drawn under (spec §34).
 *
 * Written from the crash it exists to stop: a rider searching on the dogfood
 * Pixel took the app down twice with
 * `IllegalArgumentException: Key "TRICKone-hander" was already used`, because
 * "one-hander" is a trick in both scooter's catalogue and BMX's -- 69 ids are
 * in more than one -- and search lists every sport at once. The key is a
 * function on the result rather than an expression inside the composable so
 * that this can be a JVM test rather than a rider's phone.
 */
class SearchRowKeyTest {

    private fun catalogue(sportId: String, sportName: String) = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = sportId, name = sportName, catalogueVersion = 1, emoji = "🛴"),
        contexts = listOf(Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT)),
        modifiers = emptyList(),
        tricks = listOf(
            Trick(
                id = "one-hander",
                name = "One-hander",
                family = "grab",
                difficulty = 2,
                description = "",
                contexts = listOf("flat"),
            ),
        ),
        progressions = emptyList(),
    )

    private val catalogues = mapOf(
        Sport.SCOOTER to catalogue("scooter", "Scootering"),
        Sport.BMX to catalogue("bmx", "BMX"),
    )

    @Test
    fun `the same trick id in two sports is two different rows`() {
        val results = SearchIndex.search(catalogues, spots = emptyList(), claims = emptyList(), query = "one-hander")

        val tricks = results.tricks
        assertEquals(2, tricks.size, "both sports' one-hander should be found")
        assertEquals(setOf(Sport.SCOOTER, Sport.BMX), tricks.mapNotNull { it.sport }.toSet())
        assertNotEquals(tricks[0].rowKey, tricks[1].rowKey)
    }

    @Test
    fun `every row on one screenful of results has a key of its own`() {
        val results = SearchIndex.search(
            catalogues,
            spots = listOf(SearchableSpot(id = "one-hander", name = "One-hander ledge")),
            claims = listOf(
                SearchableClaim(claimId = "c1", sport = Sport.SCOOTER, label = "One-hander on flat"),
                SearchableClaim(claimId = "c2", sport = Sport.BMX, label = "One-hander on flat"),
            ),
            query = "one-hander",
        )

        val rows = results.tricks + results.contexts + results.spots + results.claims
        val keys = rows.map { it.rowKey }
        assertEquals(keys.size, keys.toSet().size, "duplicate keys among $keys")
    }

    @Test
    fun `a sport and an id are kept apart rather than glued together`() {
        val sported = SearchResult(
            kind = SearchResultKind.TRICK,
            id = "one-hander",
            title = "One-hander",
            sport = Sport.BMX,
        )
        // A spot has no sport, and a spot id can be anything an editor typed.
        val sportless = SearchResult(
            kind = SearchResultKind.TRICK,
            id = "bmxone-hander",
            title = "One-hander",
        )

        assertNotEquals(sported.rowKey, sportless.rowKey)
        assertTrue(sported.rowKey.contains("bmx"))
    }
}
