package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Builders and suppliers as spots, and the link between a park and whoever
 * built it (decisions-v0.2 §13).
 *
 * The asymmetry pinned here is the one that matters: a park stores `builtBy`
 * and a builder stores nothing. "Which parks did this firm build" is a
 * question answered by looking at the parks, never a list kept on the firm --
 * because a seeded builder record and a seeded park record are edited by
 * different people at different times, and two lists that have to agree are
 * two lists that will not.
 */
class SpotBuildersTest {

    private fun park(id: String, name: String, builtBy: List<String> = emptyList(), year: Int? = null) = Spot(
        id = id,
        name = name,
        kind = SpotVocabulary.KIND_PARK,
        builtBy = builtBy,
        builtYear = year,
    )

    private fun builder(id: String, name: String, kind: String = SpotVocabulary.KIND_BUILDER) =
        Spot(id = id, name = name, kind = kind, source = SpotVocabulary.SOURCE_CURATED)

    private val directory = listOf(
        builder("builder:maverick", "Maverick Skateparks"),
        builder("builder:a1", "A1 Skate Ramps", SpotVocabulary.KIND_SUPPLIER),
        park("osm:way:1", "Beaminster", listOf("builder:maverick"), 2019),
        park("osm:way:2", "Bridport", listOf("builder:maverick", "builder:a1")),
        park("osm:way:3", "Nobody's park"),
    )

    @Test
    fun `builder and supplier are business kinds and a park is not`() {
        assertTrue(SpotBuilders.isBusiness(SpotVocabulary.KIND_BUILDER))
        assertTrue(SpotBuilders.isBusiness(SpotVocabulary.KIND_SUPPLIER))
        assertFalse(SpotBuilders.isBusiness(SpotVocabulary.KIND_PARK))
        assertFalse(SpotBuilders.isBusiness(SpotVocabulary.KIND_SHOP))
    }

    @Test
    fun `the parks a builder built are derived from the parks, not stored on the builder`() {
        assertEquals(
            listOf("Beaminster", "Bridport"),
            SpotBuilders.builtParks(directory, "builder:maverick").map { it.name },
        )
        assertEquals(listOf("Bridport"), SpotBuilders.builtParks(directory, "builder:a1").map { it.name })
    }

    @Test
    fun `a builder nobody has credited has built nothing, and that is not an error`() {
        assertEquals(emptyList(), SpotBuilders.builtParks(directory, "builder:unknown"))
    }

    @Test
    fun `the parks come back in name order, whatever order the directory is in`() {
        val shuffled = directory.reversed()
        assertEquals(
            listOf("Beaminster", "Bridport"),
            SpotBuilders.builtParks(shuffled, "builder:maverick").map { it.name },
        )
    }

    @Test
    fun `a park names its builders in the order it published them, resolved where they are known`() {
        val bridport = directory.single { it.id == "osm:way:2" }
        assertEquals(
            listOf("Maverick Skateparks", "A1 Skate Ramps"),
            SpotBuilders.buildersOf(directory, bridport).map { it.name },
        )
    }

    @Test
    fun `a builder id nobody has a record for is dropped rather than shown as a blank row`() {
        val orphan = park("osm:way:9", "Orphan", listOf("builder:maverick", "builder:gone"))
        assertEquals(listOf("Maverick Skateparks"), SpotBuilders.buildersOf(directory, orphan).map { it.name })
    }

    /**
     * A record off a relay was written by somebody else's client, and nothing
     * on the wire stops it crediting the same firm twice. The screen draws one
     * row per builder, and two rows for one firm would be two lazy items under
     * the same key.
     */
    @Test
    fun `a firm credited twice on one park is still one row`() {
        val doubled = park("osm:way:8", "Doubled", listOf("builder:maverick", "BUILDER:Maverick "))
        assertEquals(listOf("Maverick Skateparks"), SpotBuilders.buildersOf(directory, doubled).map { it.name })
    }

    @Test
    fun `a business is only itself, never one of the parks it built`() {
        // A builder that is somehow also credited on a park must not turn up
        // in its own "parks built" list -- the row would link to itself.
        val selfCredited = builder("builder:maverick", "Maverick Skateparks")
            .copy(builtBy = listOf("builder:maverick"))
        val spots = directory.filterNot { it.id == "builder:maverick" } + selfCredited
        assertEquals(
            listOf("Beaminster", "Bridport"),
            SpotBuilders.builtParks(spots, "builder:maverick").map { it.name },
        )
    }
}
