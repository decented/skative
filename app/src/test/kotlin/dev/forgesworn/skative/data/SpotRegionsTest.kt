package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Geohash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpotRegionsTest {

    @Test
    fun `the rider's own cell and its neighbours are all subscribed to`() {
        val here = Geohash.encode(51.5063, -0.1156, 8)
        val regions = SpotRegions.forSubscription(here, emptyList())
        assertTrue(regions.contains("gcpv"), "own region missing from $regions")
        assertEquals(9, regions.size)
        assertTrue(regions.all { it.length == 4 })
    }

    @Test
    fun `the regions of the rider's own spots are subscribed to as well`() {
        val regions = SpotRegions.forSubscription(null, listOf("gcw2m0nq", "gcpvj27h"))
        assertEquals(setOf("gcw2", "gcpv"), regions.toSet())
    }

    @Test
    fun `a spot with a short or unusable geohash contributes nothing`() {
        assertEquals(emptyList(), SpotRegions.forSubscription(null, listOf("gcp", "not!a!hash", "")))
    }

    @Test
    fun `no location and no spots is no subscription rather than the whole world`() {
        assertEquals(emptyList(), SpotRegions.forSubscription(null, emptyList()))
    }

    @Test
    fun `the filter is capped so one relay query cannot ask for the planet`() {
        val many = (0 until 200).map { Geohash.encode(50.0 + it * 0.3, -3.0 + it * 0.3, 8) }
        val regions = SpotRegions.forSubscription(null, many)
        assertTrue(regions.size <= SpotRegions.MAX_REGIONS, "got ${regions.size}")
    }

    @Test
    fun `the rider's own region survives the cap`() {
        val here = Geohash.encode(51.5063, -0.1156, 8)
        val many = (0 until 200).map { Geohash.encode(50.0 + it * 0.3, -3.0 + it * 0.3, 8) }
        assertTrue(SpotRegions.forSubscription(here, many).contains("gcpv"))
    }

    @Test
    fun `nothing granted and nothing saved subscribes to nothing`() {
        assertTrue(SpotRegions.subscribesToNothing(null, emptyList(), emptyList()))
    }

    @Test
    fun `a location alone is something to subscribe to`() {
        assertTrue(!SpotRegions.subscribesToNothing("gcpvj0", emptyList(), emptyList()))
    }

    @Test
    fun `a known region alone is something to subscribe to`() {
        assertTrue(!SpotRegions.subscribesToNothing(null, listOf("gcpv"), emptyList()))
    }

    @Test
    fun `a claimed spot alone is something to subscribe to`() {
        assertTrue(!SpotRegions.subscribesToNothing(null, emptyList(), listOf("gcpvj27h")))
    }

    // ---- the rider's chosen area (§46) -----------------------------------

    private val here8 = Geohash.encode(51.5063, -0.1156, 8)

    @Test
    fun `a region of three characters asks for its 32 cells of four, and no neighbours`() {
        val regions = SpotRegions.forSubscription(here8.take(3), emptyList())
        assertEquals(32, regions.size)
        assertEquals(Geohash.ALPHABET.map { here8.take(3) + it }.toSet(), regions.toSet())
        assertTrue(regions.all { it.length == 4 && it.startsWith(here8.take(3)) })
    }

    @Test
    fun `a region's 32 cells are followed by up to eight of the rider's known spots, so the cap there is forty`() {
        val elsewhere = (0 until 50).map { Geohash.encode(55.0 + it * 0.05, -4.0 + it * 0.05, 8) }
        val regions = SpotRegions.forSubscription(here8.take(3), elsewhere)
        assertEquals(SpotRegions.REGION_CAP, regions.size)
        assertEquals(40, SpotRegions.REGION_CAP)
        assertEquals(Geohash.ALPHABET.map { here8.take(3) + it }, regions.take(32))
        assertEquals(8, regions.drop(32).size)
        assertTrue(regions.drop(32).all { it.length == 4 && it !in regions.take(32) })
    }

    @Test
    fun `a known spot inside the region is one of its 32 cells already and is not counted twice`() {
        val inside = Geohash.encode(51.5063, -0.1156, 8)
        val regions = SpotRegions.forSubscription(here8.take(3), listOf(inside))
        assertEquals(32, regions.size)
        assertEquals(regions.size, regions.toSet().size)
    }

    @Test
    fun `other precisions keep the cap of 32`() {
        val elsewhere = (0 until 200).map { Geohash.encode(50.0 + it * 0.3, -3.0 + it * 0.3, 8) }
        for (length in 4..6) {
            assertEquals(SpotRegions.MAX_REGIONS, SpotRegions.forSubscription(here8.take(length), elsewhere).size)
        }
    }

    @Test
    fun `at three characters the rider's own cell is in whatever the cap cuts`() {
        val many = (0 until 200).map { Geohash.encode(50.0 + it * 0.3, -3.0 + it * 0.3, 8) }
        assertTrue(SpotRegions.forSubscription(here8.take(3), many).contains(here8.take(4)))
    }

    @Test
    fun `five and six characters ask for exactly what four does`() {
        val four = SpotRegions.forSubscription(here8.take(4), emptyList())
        assertEquals(four, SpotRegions.forSubscription(here8.take(5), emptyList()))
        assertEquals(four, SpotRegions.forSubscription(here8.take(6), emptyList()))
        assertEquals(four, SpotRegions.forSubscription(here8, emptyList()))
    }

    @Test
    fun `nothing finer than four characters is ever asked for`() {
        for (length in 3..6) {
            val regions = SpotRegions.forSubscription(here8.take(length), listOf(here8))
            assertTrue(regions.all { it.length == 4 }, "at $length: $regions")
        }
    }

    @Test
    fun `a rider's area of three characters is something to subscribe to`() {
        assertTrue(!SpotRegions.subscribesToNothing(here8.take(3), emptyList(), emptyList()))
    }

    @Test
    fun `an area of one or two characters is not a subscription`() {
        assertEquals(emptyList(), SpotRegions.forSubscription("gc", emptyList()))
    }
}
