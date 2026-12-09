package dev.forgesworn.skative.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The landing choice (login-gate plan, part C): logged out always wins over
 * onboarding, so a fresh install and a rider who has just logged out both
 * land on the directory, not on the sport pick.
 */
class AppScreenForTest {

    private val pubkey = "a".repeat(64)

    @Test
    fun `still loading the datastore renders nothing`() {
        assertEquals(
            AppScreen.LOADING,
            appScreenFor(onboardingComplete = null, visibilityExplainerShown = true, activePubkey = pubkey, handleNeeded = false),
        )
        assertEquals(
            AppScreen.LOADING,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = null, activePubkey = pubkey, handleNeeded = false),
        )
    }

    @Test
    fun `a fresh install that has never onboarded lands on the directory while logged out`() {
        assertEquals(
            AppScreen.LOGGED_OUT,
            appScreenFor(onboardingComplete = false, visibilityExplainerShown = false, activePubkey = null, handleNeeded = false),
        )
    }

    @Test
    fun `a rider who finished onboarding before still lands on the directory after logging out`() {
        assertEquals(
            AppScreen.LOGGED_OUT,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = true, activePubkey = null, handleNeeded = false),
        )
    }

    @Test
    fun `logging in for the first time goes to the sport pick, not the directory`() {
        assertEquals(
            AppScreen.ONBOARDING,
            appScreenFor(onboardingComplete = false, visibilityExplainerShown = false, activePubkey = pubkey, handleNeeded = false),
        )
    }

    @Test
    fun `a returning rider skips the sport pick`() {
        assertEquals(
            AppScreen.MAIN,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = true, activePubkey = pubkey, handleNeeded = false),
        )
    }

    @Test
    fun `an identity with no kind 0 name is asked for a skate handle before the bag`() {
        assertEquals(
            AppScreen.SKATE_HANDLE,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = true, activePubkey = pubkey, handleNeeded = true),
        )
    }

    @Test
    fun `the kind 0 lookup still running blocks the bag rather than showing it and popping the question on top`() {
        assertEquals(
            AppScreen.LOADING,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = true, activePubkey = pubkey, handleNeeded = null),
        )
    }

    @Test
    fun `the visibility explainer still shows once, after login, before the bag`() {
        assertEquals(
            AppScreen.VISIBILITY_EXPLAINER,
            appScreenFor(onboardingComplete = true, visibilityExplainerShown = false, activePubkey = pubkey, handleNeeded = false),
        )
    }
}
