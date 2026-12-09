package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpotSearchTest {

    private fun spot(id: String, name: String, geohash: String? = null, description: String? = null) =
        Spot(id = id, name = name, kind = "park", geohash = geohash, description = description)

    private val southbank = spot("1", "Southbank Undercroft", "gcpvj27h", "The undercroft, Waterloo, London")
    private val hackney = spot("2", "Hackney Bumps", "gcpvnc0k", "Restored bumps, Hackney, London")
    private val projekts = spot("3", "Projekts MCR", "gcw2m0nq", "Under the Mancunian Way, Manchester")
    private val southSea = spot("4", "Southsea Skatepark", "gcp5rr2q", "Portsmouth")
    private val all = listOf(hackney, projekts, southSea, southbank)

    @Test
    fun `a name prefix comes before a name that merely contains the query`() {
        val results = SpotSearch.search(all + spot("5", "The Southbank Annexe"), "south")
        assertEquals(listOf("Southbank Undercroft", "Southsea Skatepark", "The Southbank Annexe"), results.map { it.name })
    }

    @Test
    fun `a search matches a word inside the name`() {
        assertEquals(listOf("Hackney Bumps"), SpotSearch.search(all, "bumps").map { it.name })
    }

    @Test
    fun `a search finds the town from the description`() {
        assertEquals(listOf("Projekts MCR"), SpotSearch.search(all, "manchester").map { it.name })
    }

    @Test
    fun `a name match beats a town match`() {
        val results = SpotSearch.search(all + spot("6", "London Road Park", null, "Somewhere else"), "london")
        assertEquals("London Road Park", results.first().name)
    }

    @Test
    fun `an empty query returns everything in name order`() {
        assertEquals(
            listOf("Hackney Bumps", "Projekts MCR", "Southbank Undercroft", "Southsea Skatepark"),
            SpotSearch.search(all, "  ").map { it.name },
        )
    }

    @Test
    fun `a query nothing matches returns nothing`() {
        assertEquals(emptyList(), SpotSearch.search(all, "velodrome"))
    }

    @Test
    fun `with a location the nearest match comes first`() {
        // Standing in Manchester, "skatepark" should not put Portsmouth first.
        val here = Geohash.encode(53.4808, -2.2426, 8)
        val results = SpotSearch.search(all, "", near = here)
        assertEquals("Projekts MCR", results.first().name)
    }

    @Test
    fun `nearest orders by distance and drops the spots with no geohash`() {
        val here = Geohash.encode(51.5063, -0.1156, 8)
        val results = SpotSearch.nearest(all + spot("7", "No location"), here, limit = 3)
        assertEquals(listOf("Southbank Undercroft", "Hackney Bumps", "Southsea Skatepark"), results.map { it.name })
    }

    @Test
    fun `nearest with no location keeps name order`() {
        val results = SpotSearch.nearest(all, null, limit = 2)
        assertEquals(listOf("Hackney Bumps", "Projekts MCR"), results.map { it.name })
    }

    @Test
    fun `the town is the part of the description after the first comma`() {
        assertEquals("Waterloo, London", SpotSearch.town(southbank))
        assertEquals("Manchester", SpotSearch.town(projekts))
        assertEquals("Portsmouth", SpotSearch.town(southSea))
    }

    @Test
    fun `a prose description has no town, however many commas it has`() {
        val classic = spot(
            "9",
            "Southbank Undercroft",
            null,
            "The oldest continuously skated spot in the world, skated since the early 1970s and " +
                "saved from redevelopment by a long community campaign",
        )
        assertTrue(SpotSearch.town(classic) == null, "got ${SpotSearch.town(classic)}")
    }

    @Test
    fun `a spot with no description has no town`() {
        assertTrue(SpotSearch.town(spot("8", "Nowhere")) == null)
    }
}
