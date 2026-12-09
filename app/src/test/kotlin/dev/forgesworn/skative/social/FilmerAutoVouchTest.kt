package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.protocol.OfferAccepted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When the filmer's automatic witness statement is actually earned
 * (decisions-v0.2 §15, review round 2).
 *
 * §15 gives the filmer's vouch away without a tap, because the filmer was
 * holding the camera. That reasoning only covers the trick they *filmed*. The
 * rider is free to re-tag before accepting -- change the trick, the context,
 * the modifiers, the date -- and an acceptance carries the hash of what they
 * claimed, not of what was offered. Auto-vouching on that would have the
 * filmer testifying, in a signed attestation, to a trick they never saw.
 *
 * So the hash the offer predicted is stored on the segment when the offer goes
 * out, and the acceptance is checked against it. A mismatch is not an error --
 * it is a rider tagging their own clip honestly -- it simply means the vouch
 * is the filmer's to give by hand.
 */
class FilmerAutoVouchTest {

    private val me = "a".repeat(64)
    private val rider = "b".repeat(64)
    private val asOffered = "1".repeat(64)
    private val asClaimed = "2".repeat(64)

    private fun segment(
        offerHash: String? = asOffered,
        state: TrainSegmentState = TrainSegmentState.OFFERED,
    ) = TrainSegment(
        id = "seg-1",
        trainId = "train-1",
        startMs = 0,
        endMs = 1_000,
        riderPubkey = rider,
        trickId = "kickflip",
        contextId = "ledge",
        state = state,
        offerId = "offer-1",
        offerContentHash = offerHash,
    )

    private fun acceptance(hash: String) = OfferAccepted(
        offerId = "offer-1",
        claimAddress = "30580:$rider:claim-1",
        claimContentHash = hash,
        filmerPubkey = me,
    )

    @Test
    fun `a claim exactly as offered earns the automatic vouch`() {
        assertEquals(
            TrainAcceptance.Match.AS_OFFERED,
            TrainAcceptance.match(acceptance(asOffered), segment()),
        )
        assertTrue(TrainAcceptance.autoVouches(acceptance(asOffered), segment()))
    }

    @Test
    fun `a claim the rider re-tagged does not`() {
        assertEquals(
            TrainAcceptance.Match.CHANGED,
            TrainAcceptance.match(acceptance(asClaimed), segment()),
        )
        assertFalse(
            TrainAcceptance.autoVouches(acceptance(asClaimed), segment()),
            "the filmer did not film that; the vouch is theirs to give by hand",
        )
    }

    @Test
    fun `an offer made before the hash was stored is unknown, not assumed`() {
        // A segment offered by an earlier build has nothing to compare. That
        // is not a match, and silence is not permission to sign for somebody.
        assertEquals(
            TrainAcceptance.Match.UNKNOWN,
            TrainAcceptance.match(acceptance(asOffered), segment(offerHash = null)),
        )
        assertFalse(TrainAcceptance.autoVouches(acceptance(asOffered), segment(offerHash = null)))
    }

    @Test
    fun `the comparison ignores hex case, as every other hash check does`() {
        assertTrue(TrainAcceptance.autoVouches(acceptance(asOffered.uppercase()), segment()))
    }

    @Test
    fun `a segment nobody offered is no match at all`() {
        assertEquals(TrainAcceptance.Match.UNKNOWN, TrainAcceptance.match(acceptance(asOffered), null))
        assertFalse(TrainAcceptance.autoVouches(acceptance(asOffered), null))
    }

    @Test
    fun `the train view says which of the two happened`() {
        val changed = segment(state = TrainSegmentState.ACCEPTED).copy(acceptedContentHash = asClaimed)
        assertTrue(changed.acceptedWithChanges)

        val clean = segment(state = TrainSegmentState.ACCEPTED).copy(acceptedContentHash = asOffered)
        assertFalse(clean.acceptedWithChanges)

        // Nothing to compare is not "changed": the row should not accuse a
        // rider of re-tagging when this device simply never recorded the hash.
        val unknown = segment(offerHash = null, state = TrainSegmentState.ACCEPTED)
            .copy(acceptedContentHash = asClaimed)
        assertFalse(unknown.acceptedWithChanges)
    }
}
