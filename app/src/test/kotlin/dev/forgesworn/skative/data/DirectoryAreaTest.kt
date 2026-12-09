package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectoryPrecision
import dev.forgesworn.skative.core.DirectorySource
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Town
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The shared area (§46): one holder in the container, read by both tabs'
 * view models, with only the truncated cell going to disk.
 *
 * The view models themselves are not built here -- they need an Application
 * and the whole container -- and they add nothing but a read of [DirectoryArea.location]
 * and [DirectoryArea.preciseFix], which is what these tests watch from two sides.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DirectoryAreaTest {

    private val sheffield = Town("Sheffield", 53.3807, -1.4702, "city", 547_000)
    private val fix = Geohash.encode(51.5063, -0.1156, 8)

    private class Disk(var stored: DirectoryLocation? = null) {
        val writes = mutableListOf<DirectoryLocation?>()
        suspend fun load() = stored
        suspend fun save(location: DirectoryLocation?) {
            stored = location
            writes += location
        }
    }

    private fun TestScope.area(disk: Disk, towns: List<Town> = emptyList()) = DirectoryArea(
        disk::load,
        disk::save,
        CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        townsNamed = { name -> towns.filter { it.name == name } },
    )

    @Test
    fun `setting the area through one tab is seen by the other`() = runTest {
        val area = area(Disk())
        // Each tab's view model holds the same flow; these are the two of them.
        val spotsTab = area.location
        val eventsTab = area.location
        advanceUntilIdle()
        assertNull(spotsTab.value)

        area.chooseTown(sheffield, precision = 4)
        assertEquals("Sheffield", spotsTab.value?.label)
        assertEquals(spotsTab.value, eventsTab.value)

        area.clear()
        assertNull(spotsTab.value)
        assertNull(eventsTab.value)
    }

    @Test
    fun `a fix from the phone is shared, kept in memory at full precision, and stored as a cell`() = runTest {
        val disk = Disk()
        val area = area(disk)
        area.useDevice(fix, precision = 5)
        advanceUntilIdle()

        assertEquals(fix, area.preciseFix.value)
        assertEquals(DirectoryLocation(fix.take(5), null, DirectorySource.DEVICE), area.location.value)
        assertEquals(fix.take(5), disk.stored?.geohash)
        assertEquals(5, disk.writes.last()?.precision)
    }

    @Test
    fun `choosing a town drops the phone's fix, so the list stops sorting by it`() = runTest {
        val area = area(Disk())
        area.useDevice(fix, precision = 4)
        area.chooseTown(sheffield, precision = 4)
        assertNull(area.preciseFix.value)
        assertEquals(DirectorySource.TOWN, area.location.value?.source)
    }

    @Test
    fun `sliding refines the area from the point known this session`() = runTest {
        val disk = Disk()
        val area = area(disk)
        area.chooseTown(sheffield, precision = 4)
        area.setPrecision(6)
        advanceUntilIdle()

        val cell = Geohash.encode(sheffield.lat, sheffield.lon, 6)
        assertEquals(cell, area.location.value?.geohash)
        assertEquals("Sheffield", area.location.value?.label)
        assertEquals(cell, disk.stored?.geohash)

        area.setPrecision(3)
        advanceUntilIdle()
        assertEquals(cell.take(3), disk.stored?.geohash)
    }

    @Test
    fun `a restored town refines from the town's own point`() = runTest {
        val point = Geohash.encode(sheffield.lat, sheffield.lon, 8)
        val stored = DirectoryLocation.of(point, 4, "Sheffield", DirectorySource.TOWN)
        val area = area(Disk(stored), towns = listOf(sheffield))
        advanceUntilIdle()
        assertEquals(stored, area.location.value)
        assertNull(area.preciseFix.value)
        assertEquals(6, area.finestPrecision.value)

        area.setPrecision(6)
        assertEquals(point.take(6), area.location.value?.geohash)
    }

    @Test
    fun `a duplicate name is resolved by the stored cell`() = runTest {
        val newportWales = Town("Newport", 51.5842, -2.9977, "city", 150_000)
        val newportWight = Town("Newport", 50.7008, -1.2949, "town", 25_000)
        val wightPoint = Geohash.encode(newportWight.lat, newportWight.lon, 8)
        // The Welsh one is first in the list, as the more populous, and is not the one chosen.
        val stored = DirectoryLocation.of(wightPoint, 4, "Newport", DirectorySource.TOWN)
        val area = area(Disk(stored), towns = listOf(newportWales, newportWight))
        advanceUntilIdle()

        area.setPrecision(6)
        assertEquals(wightPoint.take(6), area.location.value?.geohash)
    }

    @Test
    fun `a restored town that is not in the list behaves as a fix from the phone`() = runTest {
        val stored = DirectoryLocation.of(Geohash.encode(sheffield.lat, sheffield.lon, 8), 5, "Sheffield", DirectorySource.TOWN)
        val area = area(Disk(stored), towns = emptyList())
        advanceUntilIdle()
        assertEquals(5, area.finestPrecision.value)
    }

    @Test
    fun `a restored fix cannot go finer until there is a fix, and going coarser truncates`() = runTest {
        val disk = Disk(DirectoryLocation.of(fix, 5, null, DirectorySource.DEVICE))
        val area = area(disk)
        advanceUntilIdle()
        assertEquals(5, area.finestPrecision.value)

        area.setPrecision(6)
        assertEquals(fix.take(5), area.location.value?.geohash, "finer than the stored cell is refused")

        area.setPrecision(3)
        advanceUntilIdle()
        assertEquals(fix.take(3), area.location.value?.geohash)
        assertEquals(fix.take(3), disk.stored?.geohash)

        // Back up to what was stored is fine; past it is not.
        area.setPrecision(5)
        assertEquals(fix.take(5), area.location.value?.geohash)
        area.setPrecision(6)
        assertEquals(fix.take(5), area.location.value?.geohash)

        // A fix from the phone lifts the limit.
        area.useDevice(fix, precision = 4)
        assertEquals(6, area.finestPrecision.value)
        area.setPrecision(6)
        assertEquals(fix.take(6), area.location.value?.geohash)
    }

    @Test
    fun `a choice made before the disk answered is not overwritten by it`() = runTest {
        val disk = Disk(DirectoryLocation.of(fix, 4, null, DirectorySource.DEVICE))
        val area = area(disk)
        area.chooseTown(sheffield, precision = 4)
        advanceUntilIdle()
        assertEquals("Sheffield", area.location.value?.label)
    }

    @Test
    fun `logged out, the tabs read a stored six as a four, leave the stored value alone, and still sort by the fix`() {
        val stored = DirectoryLocation.of(fix, 6, null, DirectorySource.DEVICE)
        val out = AreaView.of(stored, preciseFix = null, loggedIn = false)
        assertEquals(fix.take(4), out.effective?.geohash)
        assertEquals(fix.take(4), out.sortFrom)
        assertEquals(stored, out.stored)

        val back = AreaView.of(stored, preciseFix = null, loggedIn = true)
        assertEquals(fix.take(6), back.effective?.geohash)

        assertEquals(fix, AreaView.of(stored, preciseFix = fix, loggedIn = false).sortFrom)
        assertNull(AreaView.of(null, preciseFix = null, loggedIn = true).sortFrom)
    }

    @Test
    fun `a new choice keeps the precision already set, held to what logging out allows`() {
        val six = DirectoryLocation.of(fix, 6, null, DirectorySource.DEVICE)
        assertEquals(DirectoryPrecision.DEFAULT, DirectoryArea.precisionForNewChoice(null, loggedIn = true))
        assertEquals(6, DirectoryArea.precisionForNewChoice(six, loggedIn = true))
        assertEquals(4, DirectoryArea.precisionForNewChoice(six, loggedIn = false))
    }
}
