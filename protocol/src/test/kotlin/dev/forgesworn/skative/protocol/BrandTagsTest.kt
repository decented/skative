package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BrandTagsTest {

    @Test
    fun `a tagged brand carries its id and the name it was shown under`() {
        assertEquals(
            listOf(
                listOf("brand", "brand:zero-skateboards"),
                listOf("brandname", "brand:zero-skateboards", "Zero Skateboards"),
                listOf("brand", "brand:blind"),
                listOf("brandname", "brand:blind", "Blind"),
            ),
            BrandTags.tagsFor(
                listOf("brand:zero-skateboards", "brand:blind"),
                mapOf("brand:zero-skateboards" to "Zero Skateboards", "brand:blind" to "Blind"),
            ),
        )
    }

    @Test
    fun `the name rides in the same tag as the id it belongs to`() {
        // Two parallel lists of tags would silently mis-pair the moment a relay
        // or a client dropped one of them, and the mis-pairing would show as a
        // brand's name against another brand's clips.
        val tags = BrandTags.tagsFor(listOf("brand:a", "brand:b"), mapOf("brand:b" to "Bee"))
        assertEquals(listOf(listOf("brandname", "brand:b", "Bee")), tags.filter { it[0] == "brandname" })
    }

    @Test
    fun `a brand with no name is still tagged`() {
        assertEquals(
            listOf(listOf("brand", "brand:zero-skateboards")),
            BrandTags.tagsFor(listOf("brand:zero-skateboards")),
        )
    }

    @Test
    fun `blank ids are dropped and repeats collapsed`() {
        assertEquals(
            listOf(listOf("brand", "brand:a")),
            BrandTags.tagsFor(listOf("brand:a", "  ", "", " brand:a ")),
        )
    }

    @Test
    fun `a name for a brand that was not tagged is not published`() {
        assertEquals(
            listOf(listOf("brand", "brand:a")),
            BrandTags.tagsFor(listOf("brand:a"), mapOf("brand:b" to "Bee")),
        )
    }

    @Test
    fun `parse reads the ids in published order and the names beside them`() {
        val tags = BrandTags.tagsFor(listOf("brand:a", "brand:b"), mapOf("brand:a" to "Ay"))
        val parsed = BrandTags.parse(tags)
        assertEquals(listOf("brand:a", "brand:b"), parsed.brandIds)
        assertEquals(mapOf("brand:a" to "Ay"), parsed.names)
        assertEquals("Ay", parsed.nameFor("brand:a"))
        assertNull(parsed.nameFor("brand:b"))
    }

    @Test
    fun `parse ignores the other tags on a claim`() {
        val claim = SkativeClaim(id = "c1", sport = "skate", trick = "kickflip")
        val tags = claim.toTags() + BrandTags.tagsFor(listOf("brand:a"))
        assertEquals(listOf("brand:a"), BrandTags.parse(tags).brandIds)
    }

    @Test
    fun `parse drops a name for a brand the tags never claimed`() {
        val tags = listOf(listOf("brand", "brand:a"), listOf("brandname", "brand:b", "Bee"))
        assertEquals(emptyMap(), BrandTags.parse(tags).names)
    }

    @Test
    fun `a two-part brandname from another client is read when there is only one brand`() {
        // `["brandname", "Zero"]` is what a client following the decisions
        // table literally would write. With one brand tagged there is exactly
        // one thing it can mean, so it is read rather than thrown away.
        val tags = listOf(listOf("brand", "brand:a"), listOf("brandname", "Ay"))
        assertEquals(mapOf("brand:a" to "Ay"), BrandTags.parse(tags).names)
    }

    @Test
    fun `a two-part brandname is ignored when several brands are tagged`() {
        val tags = listOf(
            listOf("brand", "brand:a"),
            listOf("brand", "brand:b"),
            listOf("brandname", "Ay"),
        )
        val parsed = BrandTags.parse(tags)
        assertEquals(listOf("brand:a", "brand:b"), parsed.brandIds)
        assertEquals(emptyMap(), parsed.names)
    }

    @Test
    fun `a malformed tag list parses to nothing rather than throwing`() {
        val tags = listOf(listOf("brand"), listOf("brandname"), emptyList(), listOf("brand", "  "))
        val parsed = BrandTags.parse(tags)
        assertEquals(emptyList(), parsed.brandIds)
        assertEquals(emptyMap(), parsed.names)
    }
}
