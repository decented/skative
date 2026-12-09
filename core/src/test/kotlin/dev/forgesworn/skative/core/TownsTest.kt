package dev.forgesworn.skative.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The "Choose a town" search (§46): offline, over the bundled list. */
class TownsTest {

    private fun town(name: String, population: Int? = null) =
        Town(name = name, lat = 53.0, lon = -1.0, kind = "town", population = population)

    // In the order the file ships: most populous first.
    private val list = listOf(
        town("Sheffield", 547_000),
        town("Bristol", 472_000),
        town("Ashby Sheffield Road", 900),
        town("Shoreham", 20_000),
        town("Brontë", 100),
        town("Llandudno", 20_000),
    )

    @Test
    fun `case does not matter`() {
        assertEquals("Sheffield", Towns.search(list, "SHEFFIELD").first().name)
        assertEquals("Sheffield", Towns.search(list, "sheffield").first().name)
    }

    @Test
    fun `accents do not matter, either way round`() {
        assertEquals(listOf("Brontë"), Towns.search(list, "bronte").map { it.name })
        assertEquals(listOf("Brontë"), Towns.search(list, "BRONTË").map { it.name })
        assertEquals(listOf("Llandudno"), Towns.search(list, "llandudn").map { it.name })
    }

    @Test
    fun `names that start with the query come before names that only contain it`() {
        // "Ashby Sheffield Road" is earlier in the list than Shoreham and
        // contains "sh"; it still comes after the two that start with it.
        val names = Towns.search(list, "sh").map { it.name }
        assertEquals(listOf("Sheffield", "Shoreham", "Ashby Sheffield Road"), names)
    }

    @Test
    fun `inside each group the list's own order stands`() {
        val names = Towns.search(listOf(town("Big Stoke", 9), town("Stoke", 5), town("Stoker", 1)), "stoke").map { it.name }
        assertEquals(listOf("Stoke", "Stoker", "Big Stoke"), names)
    }

    @Test
    fun `at most twenty, and fewer when asked`() {
        val many = (1..50).map { town("Newtown $it") }
        assertEquals(20, Towns.search(many, "newtown").size)
        assertEquals(3, Towns.search(many, "newtown", limit = 3).size)
    }

    @Test
    fun `a blank query finds nothing`() {
        assertEquals(emptyList(), Towns.search(list, "  "))
    }

    @Test
    fun `the list that ships parses, and finds Sheffield`() {
        val file = File("../catalogue/places/gb-towns.json")
        if (!file.exists()) return
        val towns = Towns.parse(file.readText())
        assertTrue(towns.size > 1_000, "only ${towns.size} towns")
        assertTrue(towns.all { it.kind == "city" || it.kind == "town" })
        assertTrue(Towns.search(towns, "sheffield").first().name == "Sheffield")
    }
}
