package dev.forgesworn.skative.ui.common

import dev.forgesworn.skative.protocol.FlagReason
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.TrustedReporters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules behind the blur covers and "It's fine": pure, so no Compose is needed. */
class FlagLineTest {

    private fun reason(
        tier: ReportTier = ReportTier.B,
        trusted: Boolean = true,
        count: Int = 1,
        selfTaggedU18: Boolean = false,
    ) = FlagReason(tier, listOf(ReportType.HARASSMENT), trusted, count, selfTaggedU18)

    private val none = TrustedReporters(emptyList(), false)

    @Test
    fun `only Blur and Hide put a cover over the item`() {
        assertFalse(FlagLine.covers(Verdict.Show))
        assertFalse(FlagLine.covers(Verdict.ShowWithNote(reason())))
        assertTrue(FlagLine.covers(Verdict.Blur(reason())))
        assertTrue(FlagLine.covers(Verdict.Hide(reason())))
    }

    @Test
    fun `an adult can always lift a cover`() {
        assertTrue(FlagLine.canShow(Verdict.Blur(reason()), dependant = false))
        assertTrue(FlagLine.canShow(Verdict.Hide(reason(ReportTier.A)), dependant = false))
    }

    @Test
    fun `a dependant gets the warning without Show on a Hide, and Show on a Blur`() {
        assertFalse(FlagLine.canShow(Verdict.Hide(reason(ReportTier.B)), dependant = true))
        assertTrue(FlagLine.canShow(Verdict.Blur(reason(ReportTier.C)), dependant = true))
    }

    @Test
    fun `a dependant gets no Show on a tier A or B Blur, a stranger blur included, and keeps it on tier C`() {
        for (tier in listOf(ReportTier.A, ReportTier.B)) {
            assertFalse(FlagLine.canShow(Verdict.Blur(reason(tier, trusted = false, count = 3)), dependant = true), "$tier")
            assertFalse(FlagLine.canShow(Verdict.Blur(reason(tier)), dependant = true), "$tier")
            assertTrue(FlagLine.canShow(Verdict.Blur(reason(tier, trusted = false, count = 3)), dependant = false), "$tier")
        }
        assertTrue(FlagLine.canShow(Verdict.Blur(reason(ReportTier.C, trusted = false, count = 3)), dependant = true))
    }

    @Test
    fun `the blur is a real blur from Android 12, and a plain cover before it`() {
        assertFalse(FlagLine.canBlur(sdk = 29))
        assertFalse(FlagLine.canBlur(sdk = 30))
        assertTrue(FlagLine.canBlur(sdk = 31))
    }

    @Test
    fun `a dependant is offered It's fine on tier C only, an adult on any flag, nobody on nothing`() {
        assertFalse(FlagLine.canFine(Verdict.Blur(reason(ReportTier.B)), dependant = true))
        assertFalse(FlagLine.canFine(Verdict.Hide(reason(ReportTier.A)), dependant = true))
        assertTrue(FlagLine.canFine(Verdict.Blur(reason(ReportTier.C)), dependant = true))
        assertTrue(FlagLine.canFine(Verdict.Blur(reason(ReportTier.B)), dependant = false))
        assertFalse(FlagLine.canFine(Verdict.Show, dependant = false))
    }

    @Test
    fun `a trusted reporter is named, a stranger is only counted`() {
        assertEquals(
            FlagWho.Named(listOf("Ada"), includesMe = false),
            FlagLine.who(reason(trusted = true), TrustedReporters(listOf("Ada"), false)),
        )
        // Strangers are counted even if the rider has a friend who reported something else.
        assertEquals(
            FlagWho.Strangers(3),
            FlagLine.who(reason(trusted = false, count = 3), TrustedReporters(listOf("Ada"), false)),
        )
    }

    @Test
    fun `a trusted reporter with no name left reads as a friend, the rider's own report as you`() {
        assertEquals(FlagWho.Friend, FlagLine.who(reason(trusted = true), none))
        assertEquals(FlagWho.Named(emptyList(), includesMe = true), FlagLine.who(reason(trusted = true), TrustedReporters(emptyList(), true)))
    }

    @Test
    fun `the sharer's own u18 tag with no reporter is said as that`() {
        assertEquals(FlagWho.SharerTag, FlagLine.who(reason(count = 0, selfTaggedU18 = true), none))
    }

    @Test
    fun `reasonOf is null for Show and carries the reason otherwise`() {
        assertNull(FlagLine.reasonOf(Verdict.Show))
        assertNotNull(FlagLine.reasonOf(Verdict.Blur(reason())))
    }

    @Test
    fun `every report type has a label, and the serious ones a help line`() {
        ReportType.entries.forEach { assertTrue(FlagLine.labelRes(it) != 0) }
        assertNotNull(FlagLine.helpRes(ReportType.ILLEGAL))
        assertNotNull(FlagLine.helpRes(ReportType.NUDITY))
        assertNull(FlagLine.helpRes(ReportType.SPAM))
    }
}
