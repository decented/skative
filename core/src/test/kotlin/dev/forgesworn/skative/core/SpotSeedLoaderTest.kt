package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotSeedLoaderTest {

    private val oneSpot = """
        {
          "version": 3,
          "attribution": "© OpenStreetMap contributors, ODbL",
          "spots": [
            {
              "id": "osm:way:123456",
              "name": "Hackney Bumps",
              "kind": "park",
              "geohash": "gcpvnc0k",
              "lat": 51.5461,
              "lon": -0.0489,
              "sports": ["skate", "bmx"],
              "features": ["street", "banks"],
              "surface": "concrete",
              "areaM2": 2400,
              "indoor": false,
              "lit": true,
              "access": "free",
              "hours": "24/7",
              "website": "https://example.org/bumps",
              "description": "Restored 1980s bumps, Hackney, London",
              "status": "open",
              "source": "osm",
              "sourceRef": "osm:way:123456",
              "updatedAt": 1750000000
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `reads every field of a seed entry`() {
        val seed = SpotSeedLoader.parse(oneSpot)
        assertEquals(3, seed.version)
        val spot = seed.spots.single()
        assertEquals("osm:way:123456", spot.id)
        assertEquals("Hackney Bumps", spot.name)
        assertEquals("park", spot.kind)
        assertEquals("gcpvnc0k", spot.geohash)
        assertEquals(51.5461, spot.latitude)
        assertEquals(-0.0489, spot.longitude)
        assertEquals(listOf("skate", "bmx"), spot.sports)
        assertEquals(listOf("street", "banks"), spot.features)
        assertEquals("concrete", spot.surface)
        assertEquals(2400, spot.areaM2)
        assertEquals(false, spot.indoor)
        assertEquals(true, spot.lit)
        assertEquals("free", spot.access)
        assertEquals("24/7", spot.hours)
        assertEquals("https://example.org/bumps", spot.website)
        assertEquals("Restored 1980s bumps, Hackney, London", spot.description)
        assertEquals("open", spot.status)
        assertEquals("osm", spot.source)
        assertEquals("osm:way:123456", spot.sourceRef)
        assertEquals(1750000000L, spot.updatedAt)
    }

    @Test
    fun `schemaVersion is the version, because that is what the generator writes`() {
        val seed = SpotSeedLoader.parse("""{"schemaVersion":1,"spots":[{"id":"a","name":"A"}]}""")
        assertEquals(1, seed.version)
    }

    @Test
    fun `an ISO-8601 updatedAt is read as epoch seconds`() {
        val seed = SpotSeedLoader.parse(
            """{"spots":[{"id":"a","name":"A","updatedAt":"2026-09-07T05:31:07.389Z"}]}""",
        )
        assertEquals(1788759067L, seed.spots.single().updatedAt)
    }

    @Test
    fun `an unparseable updatedAt does not cost the file its spots`() {
        val seed = SpotSeedLoader.parse("""{"spots":[{"id":"a","name":"A","updatedAt":"last Tuesday"}]}""")
        assertEquals(0L, seed.spots.single().updatedAt)
    }

    @Test
    fun `omitted keys take their defaults`() {
        val seed = SpotSeedLoader.parse("""{"spots":[{"id":"a","name":"A park","kind":"street"}]}""")
        val spot = seed.spots.single()
        assertEquals(emptyList(), spot.sports)
        assertNull(spot.geohash)
        assertNull(spot.areaM2)
        assertNull(spot.indoor)
        assertEquals("unknown", spot.status)
        assertEquals("user", spot.source)
    }

    @Test
    fun `a geohash is derived from the coordinates when the file omits it`() {
        val seed = SpotSeedLoader.parse(
            """{"spots":[{"id":"a","name":"A park","kind":"park","lat":57.64911,"lon":10.40744}]}""",
        )
        assertEquals("u4pruydq", seed.spots.single().geohash)
    }

    @Test
    fun `coordinates are derived from the geohash when the file omits them`() {
        val spot = SpotSeedLoader.parse("""{"spots":[{"id":"a","name":"A","geohash":"u4pruydq"}]}""").spots.single()
        assertTrue(spot.latitude!! in 57.648..57.650, "lat was ${spot.latitude}")
        assertTrue(spot.longitude!! in 10.406..10.409, "lon was ${spot.longitude}")
    }

    @Test
    fun `a bare array is a seed file too`() {
        val seed = SpotSeedLoader.parse("""[{"id":"a","name":"A park"}]""")
        assertEquals(1, seed.spots.size)
        assertNull(seed.version)
    }

    @Test
    fun `an entry with no id or no name is skipped rather than failing the file`() {
        val seed = SpotSeedLoader.parse(
            """{"spots":[{"name":"No id"},{"id":"b"},{"id":"c","name":"Fine"}]}""",
        )
        assertEquals(listOf("c"), seed.spots.map { it.id })
    }

    @Test
    fun `an unknown key does not fail the file`() {
        val seed = SpotSeedLoader.parse("""{"spots":[{"id":"a","name":"A","wibble":42}],"wobble":true}""")
        assertEquals(1, seed.spots.size)
    }

    @Test
    fun `malformed json is an empty seed rather than a crash`() {
        assertEquals(emptyList(), SpotSeedLoader.parse("not json at all").spots)
    }

    /**
     * The seed files that actually ship, read the way the app reads them.
     *
     * The importer that writes them is a separate program with its own tests;
     * this is the join between the two, and it is the join that has been wrong
     * before (an ISO-8601 `updatedAt` against a numeric field silently emptied
     * the whole file). Skipped rather than failed when the files are not
     * there, so a checkout without them still builds.
     */
    @Test
    fun `the seed files that ship parse into spots`() {
        listOf("gb-osm.json", "classic-gb.json").forEach { name ->
            val file = java.io.File("../catalogue/spots/$name")
            if (!file.exists()) return@forEach
            val seed = SpotSeedLoader.parse(file.readText())
            assertTrue(seed.spots.isNotEmpty(), "$name parsed to no spots")
            assertTrue(seed.spots.all { it.id.isNotBlank() && it.name.isNotBlank() }, "$name has a blank id or name")
            assertTrue(
                seed.spots.count { it.geohash != null } > seed.spots.size / 2,
                "$name gave mostly spots with no location",
            )
        }
    }
}
