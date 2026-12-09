package dev.forgesworn.skative.ui.home

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.timeline.TimelineBails
import dev.forgesworn.skative.ui.timeline.TimelineEntryUi
import dev.forgesworn.skative.ui.timeline.TimelineKind
import dev.forgesworn.skative.ui.timeline.TimelineStickerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How the Bag splits a sport's claims once bails have a section of their own
 * (decisions-v0.2 §14).
 *
 * The whole risk in this change is that "give bails their own section" quietly
 * becomes "take bails out of the progression", which would delete the fact that
 * a rider has been trying something. These are the tests that catch that.
 */
class BagSectionsTest {

    private var next = 0

    private fun detail(
        outcome: Outcome,
        performedAt: Long,
        trick: String = "ollie",
        sessionId: String = "session-1",
    ): ClaimDetail {
        val id = "claim-${next++}"
        return ClaimDetail(
            claim = Claim(
                id = id,
                sport = Sport.SKATE,
                trickId = trick,
                contextId = "flat",
                label = "$trick on Flat ground",
                clipId = "clip-$id",
                sessionId = sessionId,
                performedAt = performedAt,
                claimedAt = performedAt,
                outcome = outcome,
            ),
            clip = null,
            source = null,
            session = null,
        )
    }

    @Test
    fun `the Bails section is the bail clips, newest first`() {
        val claims = listOf(
            detail(Outcome.BAIL, performedAt = 100),
            detail(Outcome.LANDED, performedAt = 200),
            detail(Outcome.BAIL, performedAt = 300),
        )
        val bails = BagSections.bails(claims)
        assertEquals(2, bails.size)
        assertEquals(listOf(300L, 100L), bails.map { it.claim.performedAt })
        assertTrue(bails.all { it.claim.outcome.isAttempt })
    }

    @Test
    fun `a bail still counts towards attempting`() {
        // §14 and ProgressionRules agree: a bail is evidence of attempting.
        // The Bails section must not have changed that.
        val onlySlams = listOf(detail(Outcome.BAIL, 100), detail(Outcome.BAIL, 200))
        val state = ProgressionRules.stateFor(
            BagSections.progressionInput(onlySlams).map { it.evidence() },
        )
        assertEquals(ProgressionState.ATTEMPTING, state)
    }

    @Test
    fun `bails never make a variant landed, however many there are`() {
        val slams = (1..10).map { detail(Outcome.BAIL, performedAt = it * 1_000_000L, sessionId = "s$it") }
        assertEquals(
            ProgressionState.ATTEMPTING,
            ProgressionRules.stateFor(BagSections.progressionInput(slams).map { it.evidence() }),
        )
    }

    @Test
    fun `three landed clips still put a variant in the bag with bails alongside`() {
        val claims = listOf(
            detail(Outcome.LANDED, performedAt = 1_000_000, sessionId = "a"),
            detail(Outcome.BAIL, performedAt = 1_100_000, sessionId = "a"),
            detail(Outcome.LANDED, performedAt = 2_000_000, sessionId = "b"),
            detail(Outcome.LANDED, performedAt = 3_000_000, sessionId = "c"),
        )
        assertEquals(
            ProgressionState.IN_THE_BAG,
            ProgressionRules.stateFor(BagSections.progressionInput(claims).map { it.evidence() }),
        )
        assertEquals(1, BagSections.bails(claims).size)
    }

    @Test
    fun `a fail is kept in the same section as a bail`() {
        // §20a: "Fails & Bails" stays one section, so the filter asks for
        // "not landed" rather than naming the two outcomes.
        val details = listOf(
            detail(Outcome.FAIL, performedAt = 100),
            detail(Outcome.LANDED, performedAt = 200),
            detail(Outcome.BAIL, performedAt = 300),
        )
        val kept = BagSections.bails(details)
        assertEquals(2, kept.size)
        assertEquals(listOf(Outcome.BAIL, Outcome.FAIL), kept.map { it.claim.outcome })
    }

    @Test
    fun `sketchy has its own row, and Fails and Bails still holds only bail and fail`() {
        // §30: a fourth outcome, own filter row. "Fails & Bails" must not
        // widen to include it just because it is also not landed.
        val claims = listOf(
            detail(Outcome.BAIL, performedAt = 100),
            detail(Outcome.FAIL, performedAt = 150),
            detail(Outcome.SKETCHY, performedAt = 200),
            detail(Outcome.LANDED, performedAt = 300),
        )
        val bails = BagSections.bails(claims)
        assertEquals(2, bails.size)
        assertEquals(setOf(Outcome.BAIL, Outcome.FAIL), bails.map { it.claim.outcome }.toSet())
        assertTrue(bails.none { it.claim.outcome == Outcome.SKETCHY })

        val sketchy = BagSections.sketchy(claims)
        assertEquals(1, sketchy.size)
        assertEquals(Outcome.SKETCHY, sketchy.single().claim.outcome)
    }

    @Test
    fun `a sketchy still counts towards attempting`() {
        val onlySketchy = listOf(detail(Outcome.SKETCHY, 100), detail(Outcome.SKETCHY, 200))
        val state = ProgressionRules.stateFor(
            BagSections.progressionInput(onlySketchy).map { it.evidence() },
        )
        assertEquals(ProgressionState.ATTEMPTING, state)
    }

    @Test
    fun `a variant's face is its newest landed clip, never a later bail`() {
        val landed = detail(Outcome.LANDED, performedAt = 100)
        val laterSlam = detail(Outcome.BAIL, performedAt = 900)
        assertEquals(landed.claim.id, BagSections.face(listOf(landed, laterSlam))?.claim?.id)
    }

    @Test
    fun `a variant with only bails still has a face, or it would vanish from the grid`() {
        val slam = detail(Outcome.BAIL, performedAt = 100)
        assertEquals(slam.claim.id, BagSections.face(listOf(slam))?.claim?.id)
    }

    @Test
    fun `two clips cut from one source at one time have the same face whichever order they come in`() {
        val first = detail(Outcome.LANDED, performedAt = 500)
        val second = detail(Outcome.LANDED, performedAt = 500)
        val face = BagSections.face(listOf(first, second))?.claim?.id
        assertEquals(face, BagSections.face(listOf(second, first))?.claim?.id)
        assertEquals(maxOf(first.claim.id, second.claim.id), face, "the greater id breaks the tie")

        val bailA = detail(Outcome.BAIL, performedAt = 700)
        val bailB = detail(Outcome.BAIL, performedAt = 700)
        assertEquals(BagSections.face(listOf(bailA, bailB)), BagSections.face(listOf(bailB, bailA)))
    }
}

/** The Timeline's Bails chip (§14). */
class TimelineBailsTest {

    private fun session(at: Long, vararg claimIds: String) = TimelineEntryUi(
        at = at,
        sport = Sport.SKATE,
        kind = TimelineKind.SESSION,
        stickers = claimIds.map { TimelineStickerUi(claimId = it, sport = Sport.SKATE, stickerPath = "/x", trickName = "Ollie") },
    )

    private fun milestone(at: Long) = TimelineEntryUi(
        at = at,
        sport = Sport.SKATE,
        kind = TimelineKind.MILESTONE,
        title = "First landed: Ollie on Flat ground",
    )

    @Test
    fun `only the bail clips of a session survive`() {
        val entries = listOf(session(1, "a", "b", "c"))
        val filtered = TimelineBails.filter(entries, bailClaimIds = setOf("b"))
        assertEquals(1, filtered.size)
        assertEquals(listOf("b"), filtered.first().stickers.map { it.claimId })
    }

    @Test
    fun `a session with no bails is dropped rather than shown empty`() {
        val filtered = TimelineBails.filter(listOf(session(1, "a")), bailClaimIds = setOf("z"))
        assertTrue(filtered.isEmpty())
    }

    @Test
    fun `milestones are dropped, because there is no such thing as a bail milestone`() {
        val entries = listOf(milestone(2), session(1, "a"))
        val filtered = TimelineBails.filter(entries, bailClaimIds = setOf("a"))
        assertEquals(listOf(TimelineKind.SESSION), filtered.map { it.kind })
    }

    @Test
    fun `a line's row keeps only its bails, like a session's (§25o)`() {
        val line = session(1, "a", "b").copy(kind = TimelineKind.LINE, lineId = "line-1")
        val filtered = TimelineBails.filter(listOf(line), bailClaimIds = setOf("a"))

        assertEquals(listOf(TimelineKind.LINE), filtered.map { it.kind })
        assertEquals(listOf("a"), filtered.single().stickers.map { it.claimId })
        assertEquals("line-1", filtered.single().lineId)
    }
}
