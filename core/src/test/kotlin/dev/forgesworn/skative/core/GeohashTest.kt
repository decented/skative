package dev.forgesworn.skative.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeohashTest {

    @Test
    fun `encodes the reference point at precision 8`() {
        assertEquals("u4pruydq", Geohash.encode(57.64911, 10.40744, 8))
    }

    @Test
    fun `encodes the reference point at every shorter precision as a prefix`() {
        assertEquals("u4pr", Geohash.encode(57.64911, 10.40744, 4))
        assertEquals("u4pruy", Geohash.encode(57.64911, 10.40744, 6))
    }

    @Test
    fun `encodes a London point`() {
        // The Southbank undercroft, 51.5063 / -0.1156.
        assertEquals("gcpvj27", Geohash.encode(51.5063, -0.1156, 7))
    }

    @Test
    fun `decodes back to within the cell`() {
        val decoded = Geohash.decode("u4pruydq")!!
        assertTrue(abs(decoded.latitude - 57.64911) < 0.001, "lat was ${decoded.latitude}")
        assertTrue(abs(decoded.longitude - 10.40744) < 0.001, "lon was ${decoded.longitude}")
    }

    @Test
    fun `decode refuses a hash with a character outside the alphabet`() {
        assertNull(Geohash.decode("u4pra!"))
        assertNull(Geohash.decode(""))
    }

    @Test
    fun `neighbours are the eight cells around a hash`() {
        val neighbours = Geohash.neighbours("u4pruyd")
        assertEquals(8, neighbours.size)
        assertEquals(8, neighbours.toSet().size)
        assertTrue("u4pruyd" !in neighbours)
        // Known neighbours of u4pruyd, all of the same length.
        assertTrue(neighbours.all { it.length == 7 })
        assertTrue("u4pruye" in neighbours, "east missing from $neighbours")
        assertTrue("u4pruy9" in neighbours, "west missing from $neighbours")
        assertTrue("u4pruyf" in neighbours, "north missing from $neighbours")
        assertTrue("u4pruy6" in neighbours, "south missing from $neighbours")
    }

    @Test
    fun `distance orders the nearer cell first`() {
        val here = "gcpvj27"
        val near = Geohash.encode(51.5070, -0.1160, 7)
        val far = Geohash.encode(53.4808, -2.2426, 7)
        assertTrue(Geohash.distanceMetres(here, near)!! < Geohash.distanceMetres(here, far)!!)
    }

    @Test
    fun `distance between two points is roughly the great-circle distance`() {
        // London to Manchester is about 262 km.
        val london = Geohash.encode(51.5074, -0.1278, 9)
        val manchester = Geohash.encode(53.4808, -2.2426, 9)
        val metres = Geohash.distanceMetres(london, manchester)!!
        assertTrue(metres in 255_000.0..270_000.0, "got $metres")
    }

    @Test
    fun `distance is null when either hash is unusable`() {
        assertNull(Geohash.distanceMetres("gcpuvpj", "nonsense!"))
    }

    @Test
    fun `precision is clamped to something a geohash can express`() {
        assertEquals(1, Geohash.encode(51.5063, -0.1156, 0).length)
        assertEquals(12, Geohash.encode(51.5063, -0.1156, 40).length)
    }
}
