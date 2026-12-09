package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Sport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Onboarding is something that happened, not a description of the sports list
 * (decisions-v0.2 §1).
 *
 * The two used to be one flag: `setEnabledSports` wrote ONBOARDING_COMPLETE =
 * `sports.isNotEmpty()`, so a rider who turned their last sport off in
 * Settings was thrown straight back into first-run onboarding -- Settings
 * asking a question it would not accept "none" as the answer to.
 *
 * One test rather than four, deliberately: the DataStore delegate is a
 * process-wide singleton, so several methods in one class would be reading
 * each other's file. The sequence below is the journey that used to go wrong.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, for [dev.forgesworn.skative.data.db.RoomTest]'s reason:
// `SkativeApplication.onCreate` builds the whole container, which mints an
// identity in the Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class OnboardingPreferencesTest {

    @Test
    fun `onboarding is finished once and stays finished however the sports change`() = runTest {
        val preferences = OnboardingPreferences(RuntimeEnvironment.getApplication())

        assertFalse(preferences.onboardingComplete.first(), "a fresh install has not been through it")
        assertEquals(emptySet(), preferences.enabledSports.first())

        // Settings, before onboarding: changes the list, says nothing about
        // whether the rider has been shown the first-run screens.
        preferences.setEnabledSports(setOf(Sport.SCOOTER))
        assertEquals(setOf(Sport.SCOOTER), preferences.enabledSports.first())
        assertFalse(
            preferences.onboardingComplete.first(),
            "only the onboarding screen finishing gets to say onboarding finished",
        )

        preferences.completeOnboarding(setOf(Sport.SKATE, Sport.BMX))
        assertTrue(preferences.onboardingComplete.first())
        assertEquals(setOf(Sport.SKATE, Sport.BMX), preferences.enabledSports.first())

        // The bug: turning the last sport off in Settings.
        preferences.setEnabledSports(emptySet())
        assertEquals(emptySet(), preferences.enabledSports.first())
        assertTrue(
            preferences.onboardingComplete.first(),
            "zero sports is a state the Bag's empty state handles, not a reason to re-run first-run",
        )
    }
}
