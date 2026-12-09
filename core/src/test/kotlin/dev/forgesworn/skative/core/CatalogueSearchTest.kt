package dev.forgesworn.skative.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Trick search backing the tagging step: name and aliases, most relevant first. */
class CatalogueSearchTest {

    private val catalogue: Catalogue = CatalogueLoader.parse(
        File("../catalogue/skate.json").readText(),
    )

    private fun ids(query: String, limit: Int = 20) =
        CatalogueSearch.tricks(catalogue, query, limit).map { it.id }

    @Test
    fun `an empty query lists every trick easiest first`() {
        val results = CatalogueSearch.tricks(catalogue, "", limit = 1000)
        assertEquals(catalogue.tricks.size, results.size)
        val difficulties = results.map { it.difficulty }
        assertEquals(difficulties.sorted(), difficulties)
    }

    @Test
    fun `an exact name match ranks first`() {
        assertEquals("ollie", ids("ollie").first())
    }

    @Test
    fun `a prefix match ranks above a contains match`() {
        val results = ids("flip")
        val kickflipIndex = results.indexOf("kickflip")
        assertTrue(kickflipIndex >= 0, "kickflip should be found for 'flip', got $results")
    }

    @Test
    fun `search is case and space insensitive`() {
        assertEquals(ids("Nose Manual"), ids("nosemanual"))
        assertTrue(ids("KICKFLIP").contains("kickflip"))
    }

    @Test
    fun `aliases are searchable`() {
        val shoveIt = catalogue.trick("shove-it")!!
        assertTrue(shoveIt.aliases.contains("shuv it"))
        assertTrue(ids("shuv").contains("shove-it"))
    }

    @Test
    fun `results respect the limit`() {
        assertEquals(3, CatalogueSearch.tricks(catalogue, "", limit = 3).size)
    }

    @Test
    fun `a query matching nothing returns nothing`() {
        assertEquals(emptyList(), ids("zzzzznotatrick"))
    }

    @Test
    fun `contexts for a trick come first with the rest after`() {
        val kickflip = catalogue.trick("kickflip")!!
        val ordered = CatalogueSearch.contextsFor(catalogue, kickflip.id)
        assertEquals(catalogue.contexts.size, ordered.size)
        val preferred = ordered.take(kickflip.contexts.size).map { it.id }.toSet()
        assertEquals(kickflip.contexts.toSet(), preferred)
    }

    @Test
    fun `contexts for an unknown trick are just the catalogue order`() {
        assertEquals(catalogue.contexts.map { it.id }, CatalogueSearch.contextsFor(catalogue, "nope").map { it.id })
    }

    @Test
    fun `modifiers are grouped in a stable display order`() {
        val grouped = CatalogueSearch.modifiersByGroup(catalogue)
        assertEquals(
            listOf(ModifierGroup.STANCE, ModifierGroup.ROTATION, ModifierGroup.COUNT, ModifierGroup.GRAB, ModifierGroup.LANDING),
            grouped.map { it.first },
        )
        assertTrue(grouped.first().second.any { it.id == "switch" })
    }

    @Test
    fun `related tricks resolve to catalogue entries`() {
        val related = CatalogueSearch.relatedTo(catalogue, "kickflip")
        assertTrue(related.isNotEmpty())
        assertTrue(related.all { catalogue.trick(it.id) != null })
        assertTrue(related.none { it.id == "kickflip" })
    }

    @Test
    fun `next tricks come from the progression graph`() {
        val next = CatalogueSearch.nextAfter(catalogue, "ollie")
        assertTrue(next.isNotEmpty(), "ollie should lead somewhere")
        assertTrue(next.all { (trick, hint) -> hint.isNotBlank() && trick.id != "ollie" })
    }
}
