package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The rider's chosen area (§46): what is kept, and what logging out does to it. */
class DirectoryLocationTest {

    private val fix = Geohash.encode(53.3807, -1.4702, 8)

    @Test
    fun `only the chosen precision is kept from a finer geohash`() {
        val area = DirectoryLocation.of(fix, 5, null, DirectorySource.DEVICE)
        assertEquals(fix.take(5), area?.geohash)
        assertEquals(5, area?.precision)
    }

    @Test
    fun `a precision outside three to six is brought back in`() {
        assertEquals(6, DirectoryLocation.of(fix, 8, "Sheffield", DirectorySource.TOWN)?.precision)
        assertEquals(3, DirectoryLocation.of(fix, 1, "Sheffield", DirectorySource.TOWN)?.precision)
    }

    @Test
    fun `not a geohash is no area`() {
        assertNull(DirectoryLocation.of("not!a!hash", 4, null, DirectorySource.DEVICE))
    }

    @Test
    fun `logged out, a stored six behaves as four and nothing is rewritten`() {
        val stored = DirectoryLocation.of(fix, 6, "Sheffield", DirectorySource.TOWN)!!
        val out = stored.effective(loggedIn = false)
        assertEquals(fix.take(4), out.geohash)
        assertEquals("City", DirectoryPrecision.nameOf(out.precision))
        assertEquals(fix.take(6), stored.geohash)
    }

    @Test
    fun `logged out, region and city are left as they are`() {
        val region = DirectoryLocation.of(fix, 3, null, DirectorySource.DEVICE)!!
        val city = DirectoryLocation.of(fix, 4, null, DirectorySource.DEVICE)!!
        assertSame(region, region.effective(loggedIn = false))
        assertSame(city, city.effective(loggedIn = false))
    }

    @Test
    fun `logged in, all four stops are allowed and the stored area stands`() {
        val stored = DirectoryLocation.of(fix, 6, null, DirectorySource.DEVICE)!!
        assertSame(stored, stored.effective(loggedIn = true))
        assertEquals(listOf(3, 4, 5, 6), DirectoryPrecision.stops(loggedIn = true).map { it.precision })
        assertEquals(listOf("Region", "City"), DirectoryPrecision.stops(loggedIn = false).map { it.name })
    }

    @Test
    fun `the chip names the place and the stop`() {
        assertEquals("Near Sheffield · City", DirectoryLocation.of(fix, 4, "Sheffield", DirectorySource.TOWN)?.describe())
        assertEquals("Near you · District", DirectoryLocation.of(fix, 5, null, DirectorySource.DEVICE)?.describe())
    }
}
