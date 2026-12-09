package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A coach's listing on the wire (decisions-v0.2 §21a).
 *
 * A coach is a 30581 like a shop or a brand, with four fields nothing else
 * uses: how they teach, the minimum a group needs, the ages they take and the
 * spots they cover. The round trip is what these tests are for -- a coach
 * publishes from one device and is read on another, and a field that does not
 * survive that is a field the directory does not have.
 */
class SkativeSpotCoachTest {

    @Test
    fun `a coach's fields survive a round trip through the tags`() {
        val original = SkativeSpot(
            id = "coach:abc-skateboarding",
            name = "ABC Skateboarding",
            kind = SkativeSpot.KIND_COACH,
            geohash = "gcpw",
            sports = listOf("skate"),
            website = "https://example.invalid/",
            formats = listOf("1to1", "group"),
            minRiders = 3,
            ages = listOf("5-8", "adults"),
            covers = listOf("osm:node:1", "osm:way:2"),
            prices = listOf(SkativeSpot.Price("Group lesson", "20.00", "GBP")),
            description = "Coaches around Hertfordshire.",
        )
        val parsed = SkativeSpot.parseTags(original.toTags(), original.description)
        assertEquals(original, parsed)
    }

    @Test
    fun `formats, ages and covered spots are repeatable tags with the names §21a gives them`() {
        val tags = SkativeSpot(
            id = "coach:x",
            name = "X",
            kind = SkativeSpot.KIND_COACH,
            formats = listOf("1to1", "group"),
            minRiders = 4,
            ages = listOf("5-8", "9-12"),
            covers = listOf("osm:node:1", "osm:way:2"),
        ).toTags()

        assertEquals(listOf("1to1", "group"), tags.filter { it[0] == "format" }.map { it[1] })
        assertEquals(listOf("5-8", "9-12"), tags.filter { it[0] == "ages" }.map { it[1] })
        // §21a: "the spots or area covered (`spot` repeatable)".
        assertEquals(listOf("osm:node:1", "osm:way:2"), tags.filter { it[0] == "spot" }.map { it[1] })
        assertEquals("4", tags.first { it[0] == "min_riders" }[1])
    }

    @Test
    fun `a listing that is not a coach carries none of the coach tags`() {
        val park = SkativeSpot(id = "osm:way:1", name = "Wirksworth").toTags()
        assertTrue(park.none { it[0] in setOf("format", "min_riders", "ages", "spot") }, park.toString())
    }

    @Test
    fun `a nonsense minimum is dropped rather than shown as a number`() {
        // A group that "needs 0" is a group with no minimum, and a card
        // reading "needs 0" is worse than one that says nothing.
        val parsed = SkativeSpot.parseTags(
            listOf(listOf("d", "coach:x"), listOf("name", "X"), listOf("kind", "coach"), listOf("min_riders", "0")),
            "",
        )
        assertNull(parsed?.minRiders)
        val notANumber = SkativeSpot.parseTags(
            listOf(listOf("d", "coach:x"), listOf("name", "X"), listOf("min_riders", "a few")),
            "",
        )
        assertNull(notANumber?.minRiders)
    }

    @Test
    fun `repeated values are read once, so a record equals itself through a round trip`() {
        val parsed = SkativeSpot.parseTags(
            listOf(
                listOf("d", "coach:x"),
                listOf("name", "X"),
                listOf("kind", "coach"),
                listOf("format", "group"),
                listOf("format", "group"),
                listOf("spot", "osm:way:1"),
                listOf("spot", "osm:way:1"),
            ),
            "",
        )
        assertEquals(listOf("group"), parsed?.formats)
        assertEquals(listOf("osm:way:1"), parsed?.covers)
    }

    @Test
    fun `a coach's area cell is published at the precision it was given`() {
        // Precision 4 is a county, and §21a says that is what a roaming coach
        // publishes. `geohashTags` must not pad it or drop it.
        val tags = SkativeSpot(id = "coach:x", name = "X", kind = SkativeSpot.KIND_COACH, geohash = "gcpw").toTags()
        assertEquals(listOf("gcpw"), tags.filter { it[0] == "g" }.map { it[1] })
        assertEquals("gcpw", SkativeSpot.parseTags(tags, "")?.geohash)
    }
}
