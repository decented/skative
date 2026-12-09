package dev.forgesworn.skative.notify

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Settings > Notifications and the ledger beside it. One test rather than
 * several: the DataStore delegate is a process-wide singleton keyed by file
 * name (see SuggestionPreferencesTest), and both classes share one file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NotificationPreferencesTest {

    @Test
    fun `off by default, remembers the rider's choices, and the ledger round-trips`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val preferences = NotificationPreferences(context)

        assertEquals(false, preferences.enabled.first(), "off until the rider switches it on")
        assertEquals(3, preferences.intervalHours.first(), "every 3 hours by default")
        assertEquals(false, preferences.wifiOnly.first())

        preferences.setEnabled(true)
        preferences.setIntervalHours(6)
        preferences.setWifiOnly(true)
        assertEquals(true, preferences.enabled.first())
        assertEquals(6, preferences.intervalHours.first())
        assertEquals(true, preferences.wifiOnly.first())

        preferences.setIntervalHours(2)
        assertEquals(3, preferences.intervalHours.first(), "not a chip, so the default")
        preferences.setIntervalHours(6)

        val ledger = DataStoreInboxLedger(context)
        val owner = "A".repeat(64)
        assertNull(ledger.load(owner), "unseeded")

        ledger.save(owner, LedgerState(listOf("offer:1", "game:g:2"), heldCount = 3))
        assertEquals(LedgerState(listOf("offer:1", "game:g:2"), 3), ledger.load(owner.lowercase()), "an owner's case is not part of who they are")
        assertNull(ledger.load("b".repeat(64)), "per rider")

        ledger.clearAll()
        assertNull(ledger.load(owner), "switching on again re-seeds")
        assertEquals(true, preferences.enabled.first(), "clearing the ledger leaves the settings alone")
        assertEquals(6, preferences.intervalHours.first())
    }
}
