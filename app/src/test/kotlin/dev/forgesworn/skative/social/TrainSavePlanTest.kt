package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.protocol.TrainSegments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The save plan for a train (decisions-v0.2 §15).
 *
 * The whole of the correctness is here: which segments become the rider's own
 * claims, which become clip offers, what the "train clip" spans, and which
 * segments a retry is allowed to do again. None of it needs a database.
 */
class TrainSavePlanTest {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)

    private fun segment(
        id: String,
        startMs: Long,
        endMs: Long,
        rider: String? = null,
        state: TrainSegmentState = TrainSegmentState.OWN,
        claimId: String? = null,
        offerId: String? = null,
    ) = TrainSegment(
        id = id,
        trainId = "train-1",
        startMs = startMs,
        endMs = endMs,
        riderPubkey = rider,
        trickId = "ollie",
        contextId = "flat",
        state = state,
        claimId = claimId,
        offerId = offerId,
    )

    @Test
    fun `a segment with no rider is the filmer's own`() {
        val plan = TrainSavePlan.build(listOf(segment("s1", 0, 1_000)), me)
        assertEquals(listOf<TrainSavePlan.Step>(TrainSavePlan.Step.Own(segment("s1", 0, 1_000))), plan.steps)
    }

    @Test
    fun `a segment naming the filmer is still the filmer's own`() {
        val plan = TrainSavePlan.build(listOf(segment("s1", 0, 1_000, rider = me.uppercase())), me)
        assertTrue(plan.steps.single() is TrainSavePlan.Step.Own)
    }

    @Test
    fun `a friend's segment becomes an offer to that friend`() {
        val plan = TrainSavePlan.build(listOf(segment("s1", 0, 1_000, rider = friend)), me)
        val step = plan.steps.single()
        assertTrue(step is TrainSavePlan.Step.Offer)
        assertEquals(friend, step.riderPubkey)
    }

    @Test
    fun `the steps come out in timeline order whatever order they were tagged in`() {
        val plan = TrainSavePlan.build(
            listOf(
                segment("late", 5_000, 6_000),
                segment("early", 1_000, 2_000, rider = friend),
                segment("middle", 3_000, 4_000),
            ),
            me,
        )
        assertEquals(listOf("early", "middle", "late"), plan.steps.map { it.segment.id })
    }

    @Test
    fun `the train clip spans the first mark in to the last mark out`() {
        val plan = TrainSavePlan.build(
            listOf(segment("s1", 3_000, 4_000), segment("s2", 1_200, 2_000, rider = friend)),
            me,
        )
        assertEquals(TrainSegments.Span(1_200, 4_000), plan.trainSpan)
    }

    @Test
    fun `an empty train has nothing to trim and nothing to do`() {
        val plan = TrainSavePlan.build(emptyList(), me)
        assertNull(plan.trainSpan)
        assertTrue(plan.steps.isEmpty())
    }

    @Test
    fun `a segment that already became a claim is not done again`() {
        val plan = TrainSavePlan.build(
            listOf(segment("done", 0, 1_000, claimId = "claim-1"), segment("todo", 2_000, 3_000)),
            me,
        )
        assertEquals(listOf("todo"), plan.steps.map { it.segment.id })
    }

    @Test
    fun `a segment whose offer has gone out is not offered again`() {
        val plan = TrainSavePlan.build(
            listOf(
                segment("sent", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1"),
                segment("todo", 2_000, 3_000, rider = friend),
            ),
            me,
        )
        assertEquals(listOf("todo"), plan.steps.map { it.segment.id })
    }

    @Test
    fun `a segment marked offered but carrying no offer id is retried`() {
        val plan = TrainSavePlan.build(
            listOf(segment("half", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED)),
            me,
        )
        assertEquals(listOf("half"), plan.steps.map { it.segment.id })
    }

    @Test
    fun `an accepted or declined segment is finished either way`() {
        val plan = TrainSavePlan.build(
            listOf(
                segment("yes", 0, 1_000, rider = friend, state = TrainSegmentState.ACCEPTED, offerId = "o1"),
                segment("no", 2_000, 3_000, rider = friend, state = TrainSegmentState.DECLINED, offerId = "o2"),
            ),
            me,
        )
        assertTrue(plan.steps.isEmpty())
    }

    @Test
    fun `the train clip still spans every segment even when none of them need doing`() {
        val plan = TrainSavePlan.build(
            listOf(segment("done", 500, 1_000, claimId = "claim-1")),
            me,
        )
        assertEquals(TrainSegments.Span(500, 1_000), plan.trainSpan)
    }
}

/**
 * Who a published train is allowed to name (decisions-v0.2 §15 and §4).
 *
 * §15 already says the `p` tags on a Public train name only accepted riders.
 * The title is the same promise in prose, and it is the one a human actually
 * reads: "Bo · Kickflip" in the title of a world-readable event says Bo was
 * there and did that, whether or not Bo ever agreed to it.
 */
class TrainTitleTest {

    private val me = "a".repeat(64)
    private val bo = "b".repeat(64)
    private val cass = "c".repeat(64)

    private fun segment(
        id: String,
        startMs: Long,
        rider: String?,
        state: TrainSegmentState,
        trick: String,
    ) = TrainSegment(
        id = id,
        trainId = "train-1",
        startMs = startMs,
        endMs = startMs + 1_000,
        riderPubkey = rider,
        trickId = trick,
        contextId = "flat",
        state = state,
    )

    private val segments = listOf(
        segment("s1", 0, null, TrainSegmentState.OWN, "ollie"),
        segment("s2", 1_000, bo, TrainSegmentState.ACCEPTED, "kickflip"),
        segment("s3", 2_000, cass, TrainSegmentState.DECLINED, "heelflip"),
        segment("s4", 3_000, cass, TrainSegmentState.OFFERED, "shuvit"),
        segment("s5", 4_000, bo, TrainSegmentState.EXPIRED, "nollie"),
    )

    private fun name(pubkey: String?): String = when (pubkey) {
        null -> "Me"
        bo -> "Bo"
        cass -> "Cass"
        else -> "Somebody"
    }

    @Test
    fun `a public train names only the filmer and the riders who accepted`() {
        assertEquals("Me · ollie, Bo · kickflip", TrainTitle.build(segments, public = true, name = ::name))
    }

    @Test
    fun `a rider who declined is not named anywhere in a public train`() {
        val title = TrainTitle.build(segments, public = true, name = ::name)
        assertTrue("Cass" !in title, "a decline is an answer, and publishing it overrides it")
        assertTrue("heelflip" !in title)
        assertTrue("shuvit" !in title, "an unanswered offer is not consent either")
        assertTrue("nollie" !in title, "and neither is one that ran out of time")
    }

    @Test
    fun `a train nobody has accepted is still publishable under a plain name`() {
        val onlyOffered = listOf(segment("s4", 0, cass, TrainSegmentState.OFFERED, "shuvit"))
        assertEquals("Train", TrainTitle.build(onlyOffered, public = true, name = ::name))
    }

    @Test
    fun `a train shared to friends keeps everyone, because a wrap is not a broadcast`() {
        // The Friends tier delivers to named recipients inside a gift wrap and
        // carries no `p` tags at all, so the filmer's own view of their run is
        // not a statement about Cass to the rest of Nostr.
        val title = TrainTitle.build(segments, public = false, name = ::name)
        assertTrue("Cass" in title)
        assertTrue("nollie" in title)
    }
}
