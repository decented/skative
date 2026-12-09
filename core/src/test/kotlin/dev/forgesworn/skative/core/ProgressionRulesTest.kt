package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The in-the-bag rule from decisions-v0.2 §3: three distinct landed clips of
 * the same trick variant, where distinct means a different source video
 * sha256, and then either a different session or capture times at least 30
 * minutes apart. Two clips out of one recording are one land whatever else is
 * true of them -- see `ProgressionRules.isDistinct`.
 */
class ProgressionRulesTest {

    private val hour = 60 * 60 * 1000L
    private val minute = 60 * 1000L
    private val base = 1_700_000_000_000L

    private fun landed(
        id: String,
        sha: String,
        at: Long,
        session: String = "session-1",
    ) = ClaimEvidence(claimId = id, sourceSha256 = sha, capturedAt = at, sessionId = session, outcome = Outcome.LANDED)

    @Test
    fun `no claims means unattempted`() {
        assertEquals(ProgressionState.UNATTEMPTED, ProgressionRules.stateFor(emptyList()))
    }

    @Test
    fun `only bail clips means attempting`() {
        val bails = listOf(
            landed("c1", "aaa", base).copy(outcome = Outcome.BAIL),
            landed("c2", "bbb", base + 5 * hour, session = "session-2").copy(outcome = Outcome.BAIL),
            landed("c3", "ccc", base + 30 * hour, session = "session-3").copy(outcome = Outcome.BAIL),
        )
        assertEquals(ProgressionState.ATTEMPTING, ProgressionRules.stateFor(bails))
    }

    @Test
    fun `one landed clip means landed`() {
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(listOf(landed("c1", "aaa", base))))
    }

    @Test
    fun `three distinct landed clips means in the bag`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + hour),
            landed("c3", "ccc", base + 2 * hour),
        )
        assertEquals(ProgressionState.IN_THE_BAG, ProgressionRules.stateFor(claims))
    }

    @Test
    fun `the same source file trimmed twice counts once`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "aaa", base + 2 * hour),
            landed("c3", "bbb", base + 3 * hour),
        )
        assertEquals(2, ProgressionRules.distinctLandedCount(claims))
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(claims))
    }

    @Test
    fun `different sources filmed within thirty minutes count once`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + 10 * minute),
            landed("c3", "ccc", base + 20 * minute),
        )
        assertEquals(1, ProgressionRules.distinctLandedCount(claims))
    }

    @Test
    fun `exactly thirty minutes apart with a different source counts as distinct`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + 30 * minute),
        )
        assertEquals(2, ProgressionRules.distinctLandedCount(claims))
    }

    /**
     * One recording is one land, whatever session the clips end up filed in.
     *
     * A session difference used to be enough on its own -- and a rider can
     * change a session (`ScrapbookRepository.moveClaimToSession`). So two
     * clips trimmed out of one take, with one of them dragged into a session
     * of its own, were two "distinct" lands off a trick filmed once.
     */
    @Test
    fun `clips from one source video are one land however many sessions they sit in`() {
        val claims = listOf(
            landed("c1", "aaa", base, session = "monday"),
            landed("c2", "aaa", base + minute, session = "tuesday"),
            landed("c3", "aaa", base + 2 * minute, session = "wednesday"),
        )
        assertEquals(1, ProgressionRules.distinctLandedCount(claims))
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(claims))
    }

    @Test
    fun `different source videos in different sessions are distinct`() {
        val claims = listOf(
            landed("c1", "aaa", base, session = "monday"),
            landed("c2", "bbb", base + minute, session = "tuesday"),
        )
        assertEquals(2, ProgressionRules.distinctLandedCount(claims))
    }

    @Test
    fun `different source videos ten minutes apart in one session are one land`() {
        val claims = listOf(
            landed("c1", "aaa", base, session = "monday"),
            landed("c2", "bbb", base + 10 * minute, session = "monday"),
        )
        assertEquals(1, ProgressionRules.distinctLandedCount(claims))
    }

    @Test
    fun `bail clips do not count towards the bag`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + hour),
            landed("c3", "ccc", base + 2 * hour).copy(outcome = Outcome.BAIL),
        )
        assertEquals(2, ProgressionRules.distinctLandedCount(claims))
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(claims))
    }

    @Test
    fun `a fail counts towards attempting and never towards the bag`() {
        // §20a: FAIL is new, and every rule that decides what a rider can do
        // asks `== LANDED` rather than `!= BAIL` precisely so that it cannot
        // arrive in the bag by not being the outcome that was excluded.
        val onlyFails = listOf(
            landed("c1", "aaa", base).copy(outcome = Outcome.FAIL),
            landed("c2", "bbb", base + hour, session = "session-2").copy(outcome = Outcome.FAIL),
            landed("c3", "ccc", base + 30 * hour, session = "session-3").copy(outcome = Outcome.FAIL),
        )
        assertEquals(0, ProgressionRules.distinctLandedCount(onlyFails))
        assertEquals(ProgressionState.ATTEMPTING, ProgressionRules.stateFor(onlyFails))

        val mixed = listOf(
            landed("c1", "aaa", base).copy(outcome = Outcome.FAIL),
            landed("c2", "bbb", base + hour, session = "session-2").copy(outcome = Outcome.BAIL),
            landed("c3", "ccc", base + 30 * hour, session = "session-3"),
        )
        assertEquals(1, ProgressionRules.distinctLandedCount(mixed))
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(mixed))
    }

    @Test
    fun `a sketchy counts towards attempting and never towards the bag`() {
        // §30: SKETCHY is new, same rule as FAIL and BAIL -- every rule that
        // decides what a rider can do asks `== LANDED`, so a fourth outcome
        // cannot arrive in the bag by not being one of the ones excluded.
        val onlySketchy = listOf(
            landed("c1", "aaa", base).copy(outcome = Outcome.SKETCHY),
            landed("c2", "bbb", base + hour, session = "session-2").copy(outcome = Outcome.SKETCHY),
            landed("c3", "ccc", base + 30 * hour, session = "session-3").copy(outcome = Outcome.SKETCHY),
        )
        assertEquals(0, ProgressionRules.distinctLandedCount(onlySketchy))
        assertEquals(ProgressionState.ATTEMPTING, ProgressionRules.stateFor(onlySketchy))

        val mixed = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + hour, session = "session-2").copy(outcome = Outcome.SKETCHY),
            landed("c3", "ccc", base + 30 * hour, session = "session-3").copy(outcome = Outcome.SKETCHY),
        )
        assertEquals(1, ProgressionRules.distinctLandedCount(mixed))
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(mixed))
    }

    @Test
    fun `the bag threshold is configurable`() {
        val claims = listOf(
            landed("c1", "aaa", base),
            landed("c2", "bbb", base + hour),
        )
        assertEquals(
            ProgressionState.IN_THE_BAG,
            ProgressionRules.stateFor(claims, ProgressionSettings(inTheBagCount = 2)),
        )
        assertEquals(
            ProgressionState.LANDED,
            ProgressionRules.stateFor(claims, ProgressionSettings(inTheBagCount = 5)),
        )
    }

    @Test
    fun `a landed clip alongside bails is still landed not attempting`() {
        val claims = listOf(
            landed("c1", "aaa", base).copy(outcome = Outcome.BAIL),
            landed("c2", "bbb", base + hour),
        )
        assertEquals(ProgressionState.LANDED, ProgressionRules.stateFor(claims))
    }

    @Test
    fun `distinct counting is order independent`() {
        val claims = listOf(
            landed("c3", "ccc", base + 2 * hour),
            landed("c1", "aaa", base),
            landed("c2", "aaa", base + hour),
        )
        assertEquals(2, ProgressionRules.distinctLandedCount(claims))
    }

    @Test
    fun `states group by variant across a mixed claim list`() {
        val kickflip = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat")
        val heelflip = TrickVariantKey.of(Sport.SKATE, "heelflip", "flat")
        val states = ProgressionRules.statesByVariant(
            mapOf(
                kickflip to listOf(landed("c1", "aaa", base), landed("c2", "bbb", base + hour), landed("c3", "ccc", base + 2 * hour)),
                heelflip to listOf(landed("c4", "ddd", base).copy(outcome = Outcome.BAIL)),
            ),
        )
        assertEquals(ProgressionState.IN_THE_BAG, states[kickflip])
        assertEquals(ProgressionState.ATTEMPTING, states[heelflip])
    }

    @Test
    fun `four clips whose distinctness overlaps are three, and that is in the bag`() {
        // A clashes with B on time and with C on source video; B, C and D are
        // mutually distinct. Counting oldest-first would stop at two and leave
        // the variant merely landed.
        val claims = listOf(
            landed("A", "src1", base),
            landed("B", "src2", base + 10 * minute),
            landed("C", "src1", base + hour),
            landed("D", "src3", base + 2 * hour),
        )
        assertEquals(3, ProgressionRules.distinctLandedCount(claims))
        assertEquals(ProgressionState.IN_THE_BAG, ProgressionRules.stateFor(claims))
    }
}
