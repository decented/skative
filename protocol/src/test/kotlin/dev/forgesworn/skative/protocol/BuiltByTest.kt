package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BuiltByTest {

    @Test
    fun `one tag per builder, then the year`() {
        assertEquals(
            listOf(
                listOf("built_by", "osm:way:1"),
                listOf("built_by", "skative:builder:canvas"),
                listOf("built_year", "2019"),
            ),
            BuiltBy.tagsFor(listOf("osm:way:1", "skative:builder:canvas"), 2019),
        )
    }

    @Test
    fun `no builders and no year is no tags`() {
        assertEquals(emptyList(), BuiltBy.tagsFor(emptyList(), null))
    }

    @Test
    fun `blank and duplicate builder ids are dropped`() {
        assertEquals(
            listOf(listOf("built_by", "a"), listOf("built_by", "b")),
            BuiltBy.tagsFor(listOf("a", " ", "b", "a", ""), null),
        )
    }

    @Test
    fun `an implausible year is not published`() {
        assertEquals(emptyList(), BuiltBy.tagsFor(emptyList(), 12))
        assertEquals(emptyList(), BuiltBy.tagsFor(emptyList(), 0))
    }

    @Test
    fun `parse reads back what tagsFor wrote`() {
        val built = BuiltBy.Built(listOf("osm:way:1", "skative:builder:canvas"), 2019)
        assertEquals(built, BuiltBy.parse(BuiltBy.tagsFor(built.builders, built.year)))
    }

    @Test
    fun `parse ignores tags it does not own`() {
        val parsed = BuiltBy.parse(
            listOf(
                listOf("d", "osm:way:99"),
                listOf("built_by", "b1"),
                listOf("name", "Wheels"),
                listOf("built_by", "b2"),
            ),
        )
        assertEquals(listOf("b1", "b2"), parsed.builders)
        assertNull(parsed.year)
    }

    @Test
    fun `a year that is not a plausible year is dropped on the way in`() {
        assertNull(BuiltBy.parse(listOf(listOf("built_year", "nineteen"))).year)
        assertNull(BuiltBy.parse(listOf(listOf("built_year", "19"))).year)
    }

    @Test
    fun `a spot with neither tag parses to the empty record`() {
        assertEquals(BuiltBy.Built(emptyList(), null), BuiltBy.parse(emptyList()))
    }
}
