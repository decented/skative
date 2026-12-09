package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.ui.events.MapViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** §25n: pins per viewport, so the map never carries the whole seed. */
class SpotsViewportTest {

    private fun spot(id: String, latitude: Double, longitude: Double) = Spot(
        id = id,
        name = id,
        geohash = Geohash.encode(latitude, longitude, Geohash.SPOT_PRECISION),
    )

    /** §12's seed is Great Britain, and §25n opens the map on it. */
    private val GREAT_BRITAIN = MapViewport(south = 49.8, west = -8.7, north = 60.9, east = 1.8)

    private fun around(latitude: Double, longitude: Double, halfDegrees: Double) = MapViewport(
        south = latitude - halfDegrees,
        west = longitude - halfDegrees,
        north = latitude + halfDegrees,
        east = longitude + halfDegrees,
    )

    // ---- the query -------------------------------------------------------

    @Test
    fun `a street corner asks for the finest prefixes`() {
        val regions = SpotsViewport.regions(around(51.5055, -0.1150, 0.002))
        assertTrue(regions.isNotEmpty())
        assertTrue(regions.all { it.length == SpotsViewport.FINEST_PRECISION })
    }

    @Test
    fun `the whole country asks for coarse prefixes, not thousands of fine ones`() {
        val regions = SpotsViewport.regions(GREAT_BRITAIN)
        assertTrue(regions.isNotEmpty())
        assertTrue(regions.size <= SpotsViewport.MAX_REGIONS)
        // Great Britain at precision 4 would be tens of thousands of cells;
        // the precision has to come down to fit the cap.
        assertTrue(regions.first().length <= 2)
    }

    @Test
    fun `every viewport stays inside the cap`() {
        val boxes = listOf(
            around(51.5, -0.12, 0.001),
            around(51.5, -0.12, 0.05),
            around(51.5, -0.12, 0.5),
            around(53.5, -2.2, 3.0),
            around(0.0, 0.0, 80.0),
            MapViewport(south = -90.0, west = -180.0, north = 90.0, east = 180.0),
        )
        boxes.forEach { box ->
            val regions = SpotsViewport.regions(box)
            assertTrue("$box gave ${regions.size}", regions.size <= SpotsViewport.MAX_REGIONS)
        }
    }

    @Test
    fun `the prefixes cover every corner of the box`() {
        val box = around(51.5055, -0.1150, 0.02)
        val regions = SpotsViewport.regions(box)
        val corners = listOf(
            box.south to box.west,
            box.south to box.east,
            box.north to box.west,
            box.north to box.east,
            (box.south + box.north) / 2 to (box.west + box.east) / 2,
        )
        corners.forEach { (latitude, longitude) ->
            val hash = Geohash.encode(latitude, longitude, Geohash.SPOT_PRECISION)
            assertTrue(
                "$latitude,$longitude not covered by $regions",
                regions.any { hash.startsWith(it) },
            )
        }
    }

    @Test
    fun `a box across the antimeridian is still a box`() {
        val regions = SpotsViewport.regions(
            MapViewport(south = -1.0, west = 179.0, north = 1.0, east = -179.0),
        )
        assertTrue(regions.isNotEmpty())
        assertTrue(regions.size <= SpotsViewport.MAX_REGIONS)
        listOf(179.5, -179.5).forEach { longitude ->
            val hash = Geohash.encode(0.0, longitude, Geohash.SPOT_PRECISION)
            assertTrue("$longitude not covered by $regions", regions.any { hash.startsWith(it) })
        }
    }

    @Test
    fun `a box with no height asks for nothing`() {
        assertEquals(
            emptyList<String>(),
            SpotsViewport.regions(MapViewport(south = 10.0, west = 0.0, north = 9.0, east = 1.0)),
        )
    }

    @Test
    fun `a cell is square at odd precisions and twice as wide at even ones`() {
        // Five bits a character, longitude first: an odd-length hash has the
        // extra longitude bit, which is what squares it up.
        assertEquals(SpotsViewport.latitudeStep(5), SpotsViewport.longitudeStep(5), 1e-9)
        assertEquals(2.0 * SpotsViewport.latitudeStep(4), SpotsViewport.longitudeStep(4), 1e-9)
    }

    // ---- what it draws ---------------------------------------------------

    @Test
    fun `only the spots in the box come back`() {
        val southbank = spot("southbank", 51.5061, -0.1160)
        val aberdeen = spot("aberdeen", 57.1497, -2.0943)
        val visible = SpotsViewport.visible(listOf(southbank, aberdeen), around(51.5055, -0.1150, 0.02))
        assertEquals(listOf("southbank"), visible.map { it.id })
    }

    @Test
    fun `the whole country is capped, and no part of it goes bare`() {
        // Stand in for §12's seed: far more parks than any screen can show,
        // spread over Great Britain rather than heaped in one county.
        val seed = (0 until 2_638).map { index ->
            spot("park-$index", 50.0 + (index % 47) * 0.2, -7.0 + (index % 31) * 0.28)
        }
        val visible = SpotsViewport.visible(seed, GREAT_BRITAIN)
        assertTrue("${visible.size} pins", visible.size <= SpotsViewport.MAX_PINS)

        // The cap thins by cell, so every cell the query asked for that has
        // anything in it keeps at least one pin: the failure this replaces
        // was a distance-sorted disc round the middle of Britain, with
        // London, Cornwall and Scotland bare.
        val regions = SpotsViewport.regions(GREAT_BRITAIN)
        fun cellsHolding(spots: List<Spot>) = regions
            .filter { region -> spots.any { it.geohash!!.startsWith(region) } }
            .toSet()
        assertEquals(cellsHolding(seed), cellsHolding(visible))
    }

    @Test
    fun `a dense city does not crowd out the rest of the country`() {
        val london = (0 until 2_000).map { index ->
            spot("london-$index", 51.50 + (index % 50) * 0.001, -0.12 + (index / 50) * 0.001)
        }
        val elsewhere = listOf(
            spot("newquay", 50.4155, -5.0730),
            spot("aberdeen", 57.1497, -2.0943),
            spot("inverness", 57.4778, -4.2247),
        )
        val visible = SpotsViewport.visible(london + elsewhere, GREAT_BRITAIN)
        val kept = visible.map { it.id }.toSet()
        elsewhere.forEach { assertTrue("${it.id} was dropped", it.id in kept) }
        // And the city still gets most of the budget rather than one token pin.
        assertTrue(visible.count { it.id.startsWith("london-") } > SpotsViewport.MAX_PINS / 2)
    }

    @Test
    fun `the cell the rider is looking at takes its turn first`() {
        val box = around(51.50, -0.12, 0.05)
        val middle = spot("middle", 51.50, -0.12)
        val corner = spot("corner", 51.545, -0.165)
        // The point of the test is that these are in different cells; if they
        // were not, the ordering below would say nothing.
        val regions = SpotsViewport.regions(box)
        val cellOf = { s: Spot -> regions.first { s.geohash!!.startsWith(it) } }
        assertTrue(cellOf(middle) != cellOf(corner))
        assertEquals(listOf("middle"), SpotsViewport.visible(listOf(corner, middle), box, limit = 1).map { it.id })
    }

    @Test
    fun `a spot with no geohash is not a pin`() {
        val placeless = Spot(id = "online", name = "A brand with no door")
        assertTrue(SpotsViewport.visible(listOf(placeless), around(51.5, -0.12, 0.05)).isEmpty())
    }

    @Test
    fun `a spot whose geohash is coarser than the query still shows`() {
        // A hand-added spot can carry a shorter geohash than the prefix the
        // viewport asked for; matching only one way round would hide the
        // rider's own spot from the map of the town they added it in. The pin
        // sits at the middle of its cell, so that is where the box is looked
        // at from.
        val hash = Geohash.encode(51.505, -0.115, 4)
        val cell = requireNotNull(Geohash.decode(hash))
        val coarse = Spot(id = "rough", name = "Somewhere", geohash = hash)
        val box = around(cell.latitude, cell.longitude, 0.02)
        assertTrue(SpotsViewport.regions(box).all { it.length > hash.length })
        assertEquals(listOf("rough"), SpotsViewport.visible(listOf(coarse), box).map { it.id })
    }

    @Test
    fun `nothing at all is an empty map, not a crash`() {
        assertTrue(SpotsViewport.visible(emptyList(), around(51.5, -0.12, 0.05)).isEmpty())
        assertFalse(SpotsViewport.regions(around(51.5, -0.12, 0.05)).isEmpty())
    }
}
