package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectorySource
import dev.forgesworn.skative.core.Geohash
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The area the rider chose, through the real DataStore (§46).
 *
 * One test, for [RollPreferencesTest]'s reason: the DataStore delegate is a
 * process-wide singleton per file, so a journey reads better than several
 * methods sharing one on-disk file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DirectoryPreferencesTest {

    private val fix = Geohash.encode(53.3807, -1.4702, 8)

    @Test
    fun `the area round-trips, and only the truncated cell is ever stored`() = runTest {
        val preferences = SpotPreferences(RuntimeEnvironment.getApplication())
        assertNull(preferences.directoryLocation(), "a fresh install has no area")

        preferences.setDirectoryLocation(DirectoryLocation.of(fix, 4, "Sheffield", DirectorySource.TOWN))
        assertEquals(
            DirectoryLocation(fix.take(4), "Sheffield", DirectorySource.TOWN),
            preferences.directoryLocation(),
        )

        // A device fix has no name, and the label from before must not linger.
        preferences.setDirectoryLocation(DirectoryLocation.of(fix, 5, null, DirectorySource.DEVICE))
        assertEquals(DirectoryLocation(fix.take(5), null, DirectorySource.DEVICE), preferences.directoryLocation())

        // A town the rider picked lands on disk at the chosen precision...
        preferences.setDirectoryLocation(DirectoryLocation.of(fix, 6, "Sheffield", DirectorySource.TOWN))
        assertEquals(fix.take(6), preferences.directoryLocation()?.geohash)

        // ...but the phone's own fix is never kept finer than a district (§4),
        // even at Neighbourhood...
        preferences.setDirectoryLocation(DirectoryLocation.of(fix, 6, null, DirectorySource.DEVICE))
        assertEquals(fix.take(5), preferences.directoryLocation()?.geohash)

        // ...and even handed the whole precision-8 geohash.
        preferences.setDirectoryLocation(DirectoryLocation(fix, null, DirectorySource.DEVICE))
        assertEquals(5, preferences.directoryLocation()?.geohash?.length)

        preferences.setDirectoryLocation(null)
        assertNull(preferences.directoryLocation())
    }
}
