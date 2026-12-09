package dev.forgesworn.skative.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The Keep window's storage (decisions-v0.2 §25k): a range check rather than
 * membership in [RollPreferences.WINDOWS], so a custom length is a legitimate
 * stored value and a preset list that changes shape does not strand an older
 * build's choice.
 *
 * One test rather than several, for [dev.forgesworn.skative.data.OnboardingPreferencesTest]'s
 * reason: the DataStore delegate is a process-wide singleton keyed by file
 * name, so several `@Test` methods each constructing a fresh [RollPreferences]
 * would still be reading and writing the same on-disk file as each other --
 * one journey avoids that, and reads as the sequence a rider's settings
 * actually go through.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RollPreferencesTest {

    @Test
    fun `the window is a range check, and the custom value is remembered beside it`() = runTest {
        val preferences = RollPreferences(RuntimeEnvironment.getApplication())

        // A fresh install has no stored window: the default, not a crash on a
        // missing key.
        assertEquals(RollPreferences.DEFAULT_WINDOW_SECONDS, preferences.windowSeconds.first())
        assertNull(preferences.customWindowSeconds.first(), "no custom length until the rider sets one")

        // §25k dropped 60 from RollPreferences.WINDOWS (10, 15, 20, 30, 45
        // replace it at the front), but the stored int check is a range, not
        // membership in that list -- a rider's 60 from a build before the
        // presets changed is still 5..120 and must stay valid rather than
        // silently snapping back to the default.
        preferences.setWindowSeconds(60)
        assertEquals(60, preferences.windowSeconds.first(), "an old preset outside the new list is still in range")

        // A value that was never one of the presets at all -- a custom length
        // -- is just as valid a stored window.
        preferences.setWindowSeconds(25)
        assertEquals(25, preferences.windowSeconds.first())

        // The boundaries of 5..120 are valid...
        preferences.setWindowSeconds(RollPreferences.MIN_WINDOW_SECONDS)
        assertEquals(RollPreferences.MIN_WINDOW_SECONDS, preferences.windowSeconds.first())
        preferences.setWindowSeconds(RollPreferences.MAX_WINDOW_SECONDS)
        assertEquals(RollPreferences.MAX_WINDOW_SECONDS, preferences.windowSeconds.first())

        // ...and one step past either side falls back to the default rather
        // than being handed back as-is.
        preferences.setWindowSeconds(RollPreferences.MIN_WINDOW_SECONDS - 1)
        assertEquals(RollPreferences.DEFAULT_WINDOW_SECONDS, preferences.windowSeconds.first())
        preferences.setWindowSeconds(RollPreferences.MAX_WINDOW_SECONDS + 1)
        assertEquals(RollPreferences.DEFAULT_WINDOW_SECONDS, preferences.windowSeconds.first())

        // The custom value is a key of its own: setting it, then tapping back
        // to a preset, must not lose it -- the Custom chip has to still be
        // able to show and re-offer it afterwards.
        preferences.setCustomWindowSeconds(25)
        assertEquals(25, preferences.customWindowSeconds.first())
        preferences.setWindowSeconds(15)
        assertEquals(15, preferences.windowSeconds.first())
        assertEquals(25, preferences.customWindowSeconds.first(), "a preset window must not clear the remembered custom value")

        // A new custom value replaces the old one.
        preferences.setCustomWindowSeconds(90)
        assertEquals(90, preferences.customWindowSeconds.first())

        // Out of range is refused outright -- a caller bug, not a rider input
        // to clamp and store anyway -- and the last good value is untouched.
        assertFailsWith<IllegalArgumentException> {
            preferences.setCustomWindowSeconds(RollPreferences.MIN_WINDOW_SECONDS - 1)
        }
        assertFailsWith<IllegalArgumentException> {
            preferences.setCustomWindowSeconds(RollPreferences.MAX_WINDOW_SECONDS + 1)
        }
        assertEquals(90, preferences.customWindowSeconds.first())
    }
}
