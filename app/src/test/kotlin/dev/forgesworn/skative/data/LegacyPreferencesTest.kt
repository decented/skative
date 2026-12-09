package dev.forgesworn.skative.data

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.protocol.KeyGen
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review 2026-12-08 M4: 0.5.2 moved every rider preference into a file per
 * rider, and a phone upgraded from 0.5.1 found onboarding, the roll window
 * and automatic backup quietly back at their defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LegacyPreferencesTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val datastore: File get() = File(app.filesDir, "datastore")

    /** Writes [name]'s phone-wide file the way 0.5.1 did, without going through the app's delegates. */
    private fun writeLegacy(name: String, key: String, value: Boolean) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(datastore, "$name.preferences_pb") }
        store.edit { it[booleanPreferencesKey(key)] = value }
        scope.cancel()
    }

    @Test fun `the first rider after the upgrade keeps the phone's old settings`() = runBlocking<Unit> {
        writeLegacy("skative_prefs", "onboarding_complete", true)
        val alice = RiderStorage(app, KeyGen.randomSigner().pubkeyHex)

        alice.adoptLegacyPreferences()

        assertTrue(OnboardingPreferences(alice).onboardingComplete.first())
        assertTrue(File(datastore, "skative_prefs.preferences_pb").isFile, "the old file is left alone")
    }

    @Test fun `only the first rider adopts them, and never a guest`() = runBlocking<Unit> {
        writeLegacy("skative_prefs", "onboarding_complete", true)
        val guest = RiderStorage(app, null)
        guest.adoptLegacyPreferences()
        assertFalse(File(datastore, "skative_prefs_guest.preferences_pb").exists())

        val alice = RiderStorage(app, KeyGen.randomSigner().pubkeyHex)
        alice.adoptLegacyPreferences()
        val bob = RiderStorage(app, KeyGen.randomSigner().pubkeyHex)
        bob.adoptLegacyPreferences()

        assertTrue(File(datastore, "skative_prefs_${alice.directory}.preferences_pb").isFile)
        assertFalse(File(datastore, "skative_prefs_${bob.directory}.preferences_pb").exists())
    }

    @Test fun `a file the rider has already written is never overwritten`() {
        datastore.mkdirs()
        File(datastore, "skative_roll.preferences_pb").writeText("old")
        File(datastore, "skative_feed.preferences_pb").writeText("old feed")
        File(datastore, "skative_roll_someone.preferences_pb").writeText("mine")

        val copied = RiderStorage.copyLegacyPreferences(datastore, "someone")

        assertEquals(listOf("skative_feed"), copied)
        assertEquals("mine", File(datastore, "skative_roll_someone.preferences_pb").readText())
        assertEquals("old feed", File(datastore, "skative_feed_someone.preferences_pb").readText())
    }
}
