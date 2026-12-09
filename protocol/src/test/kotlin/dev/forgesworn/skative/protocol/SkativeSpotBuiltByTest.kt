package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A kind 30581 carrying who built the park (decisions-v0.2 §13).
 *
 * [BuiltBy] owns the tag spelling and the plausibility rule; this is the
 * record actually using it, so that a park published by Skative and a park
 * published by anything else are read by the same code.
 */
class SkativeSpotBuiltByTest {

    @Test
    fun `a park round-trips its builders and its year`() {
        val park = SkativeSpot(
            id = "osm:way:1",
            name = "Beaminster",
            geohash = "gcn119v6",
            builtBy = listOf("builder:maverick", "builder:a1"),
            builtYear = 2019,
        )
        val parsed = checkNotNull(SkativeSpot.parseTags(park.toTags(), park.description))
        assertEquals(listOf("builder:maverick", "builder:a1"), parsed.builtBy)
        assertEquals(2019, parsed.builtYear)
    }

    @Test
    fun `the tags are the ones BuiltBy names, repeatable and in order`() {
        val park = SkativeSpot(id = "x", name = "X", builtBy = listOf("a", "b"), builtYear = 2001)
        val tags = park.toTags()
        assertEquals(
            listOf("a", "b"),
            tags.filter { it[0] == BuiltBy.BUILT_BY }.map { it[1] },
        )
        assertEquals(listOf("2001"), tags.filter { it[0] == BuiltBy.BUILT_YEAR }.map { it[1] })
    }

    @Test
    fun `a park nobody has credited carries neither tag`() {
        val tags = SkativeSpot(id = "x", name = "X").toTags()
        assertTrue(tags.none { it[0] == BuiltBy.BUILT_BY || it[0] == BuiltBy.BUILT_YEAR })
    }

    @Test
    fun `blanks and repeats are dropped, and an impossible year never goes out`() {
        val park = SkativeSpot(
            id = "x",
            name = "X",
            builtBy = listOf("a", " ", "a", " b "),
            builtYear = 19,
        )
        val parsed = checkNotNull(SkativeSpot.parseTags(park.toTags(), ""))
        assertEquals(listOf("a", "b"), parsed.builtBy)
        assertNull(parsed.builtYear)
    }

    @Test
    fun `a builder is a spot, so its own record uses the business kinds`() {
        val builder = SkativeSpot(
            id = "builder:maverick",
            name = "Maverick Skateparks",
            kind = SkativeSpot.KIND_BUILDER,
            website = "https://example.invalid/",
            source = SkativeSpot.SOURCE_CURATED,
        )
        val parsed = checkNotNull(SkativeSpot.parseTags(builder.toTags(), ""))
        assertEquals(SkativeSpot.KIND_BUILDER, parsed.kind)
        assertEquals("curated", parsed.source)
        assertEquals("https://example.invalid/", parsed.website)
    }
}
