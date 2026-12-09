package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectorySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a finished "Use my location" does to the Spots state (device check 2026-10-01). */
class SpotsLocationFixTest {

    private val sheffield = DirectoryLocation(geohash = "gcqz", label = "Sheffield", source = DirectorySource.TOWN)

    @Test
    fun `a failed fix with an area set keeps the area and says so, rather than showing the landing card`() {
        val before = SpotsUiState(hasLocation = true, area = sheffield, region = "gcqz", locating = true)

        val after = before.afterFix(fixed = false)

        assertTrue(after.hasLocation, "the landing card is gated on this, and the area is still there")
        assertEquals(sheffield, after.area)
        assertEquals("gcqz", after.region)
        assertTrue(after.locationFailed)
        assertFalse(after.locating)
    }

    @Test
    fun `a failed fix with no area leaves the landing card, and still says so`() {
        val after = SpotsUiState(locating = true).afterFix(fixed = false)

        assertFalse(after.hasLocation)
        assertTrue(after.locationFailed)
    }

    @Test
    fun `a fix that arrives clears the failure`() {
        val after = SpotsUiState(locationFailed = true, locating = true).afterFix(fixed = true)

        assertTrue(after.hasLocation)
        assertFalse(after.locationFailed)
    }
}
