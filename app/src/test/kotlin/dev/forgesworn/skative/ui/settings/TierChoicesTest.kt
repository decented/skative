package dev.forgesworn.skative.ui.settings

import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.TierAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Settings > Feed > What you see": the dependant lock on the Show/Blur/Hide choices. */
class TierChoicesTest {

    @Test
    fun `an adult may pick anything for every tier, and nothing is locked`() {
        for (tier in ReportTier.entries) {
            for (action in TierAction.entries) assertTrue(TierChoices.enabled(tier, action, dependant = false))
            assertFalse(TierChoices.locked(tier, dependant = false))
        }
    }

    @Test
    fun `a dependant can only tighten, so never Never OK or Harmful below Hide`() {
        assertEquals(listOf(TierAction.HIDE), TierAction.entries.filter { TierChoices.enabled(ReportTier.A, it, dependant = true) })
        assertEquals(listOf(TierAction.HIDE), TierAction.entries.filter { TierChoices.enabled(ReportTier.B, it, dependant = true) })
    }

    @Test
    fun `a dependant's Unpleasant may be Blur or Hide, not Show`() {
        assertFalse(TierChoices.enabled(ReportTier.C, TierAction.SHOW, dependant = true))
        assertTrue(TierChoices.enabled(ReportTier.C, TierAction.BLUR, dependant = true))
        assertTrue(TierChoices.enabled(ReportTier.C, TierAction.HIDE, dependant = true))
    }

    @Test
    fun `every tier row says who set it for a dependant`() {
        for (tier in ReportTier.entries) assertTrue(TierChoices.locked(tier, dependant = true))
    }
}
