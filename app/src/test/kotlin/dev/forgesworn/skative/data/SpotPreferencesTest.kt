package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [SpotPreferences.shouldAutoAsk] (bug sweep 2026-09-15, "two location asks
 * on one tab"): Events is a segment of the Spots tab, not a separate screen,
 * so a refusal on one must stop the automatic ask on the other too, or a
 * rider who declines twice hits Android 11's permanent-deny threshold from
 * one tab's worth of taps.
 */
class SpotPreferencesTest {

    @Test
    fun `neither segment has asked, so the ask goes ahead`() {
        assertTrue(SpotPreferences.shouldAutoAsk(selfAsked = false, otherAsked = false))
    }

    @Test
    fun `this segment already asked, so it does not ask again`() {
        assertFalse(SpotPreferences.shouldAutoAsk(selfAsked = true, otherAsked = false))
    }

    @Test
    fun `the other segment already asked, so this one defers to it`() {
        assertFalse(SpotPreferences.shouldAutoAsk(selfAsked = false, otherAsked = true))
    }

    @Test
    fun `both have asked, so still no`() {
        assertFalse(SpotPreferences.shouldAutoAsk(selfAsked = true, otherAsked = true))
    }
}
