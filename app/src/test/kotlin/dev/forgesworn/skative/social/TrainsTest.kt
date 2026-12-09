package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.TrainEntity
import dev.forgesworn.skative.protocol.TrainSegments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The train's own rules: whose segment is whose, what the timeline editor
 * refuses, and what an acceptance coming back off a relay is allowed to move
 * (decisions-v0.2 §15).
 */
class TrainsTest {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)

    private fun segment(
        id: String,
        startMs: Long,
        endMs: Long,
        rider: String? = null,
        state: TrainSegmentState = TrainSegmentState.OWN,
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
        offerId = offerId,
    )

    @Test
    fun `a segment with no rider is mine and a friend's is not`() {
        assertTrue(segment("s", 0, 1).isMine(me))
        assertTrue(segment("s", 0, 1, rider = me.uppercase()).isMine(me))
        assertFalse(segment("s", 0, 1, rider = friend).isMine(me))
    }

    @Test
    fun `two riders overlapping is the point of a train, not a mistake`() {
        val faults = Trains.validate(
            listOf(segment("mine", 0, 4_000), segment("theirs", 1_000, 5_000, rider = friend)),
            durationMs = 10_000,
            me = me,
        )
        assertTrue(faults.isEmpty(), "expected no faults, got $faults")
    }

    @Test
    fun `one rider cannot be doing two tricks at the same moment`() {
        val faults = Trains.validate(
            listOf(segment("first", 0, 4_000), segment("second", 1_000, 5_000)),
            durationMs = 10_000,
            me = me,
        )
        assertEquals(listOf(TrainSegments.Problem.RIDER_OVERLAP), faults.map { it.problem })
    }

    @Test
    fun `a segment that runs past the end of the video is refused`() {
        val faults = Trains.validate(listOf(segment("s", 0, 11_000)), durationMs = 10_000, me = me)
        assertEquals(listOf(TrainSegments.Problem.OUT_OF_RANGE), faults.map { it.problem })
    }

    @Test
    fun `a train needs at least one segment before it can be saved`() {
        assertFalse(Trains.canSave(emptyList(), durationMs = 10_000, me = me))
        assertTrue(Trains.canSave(listOf(segment("s", 0, 1_000)), durationMs = 10_000, me = me))
        assertFalse(Trains.canSave(listOf(segment("s", 0, 11_000)), durationMs = 10_000, me = me))
    }

    @Test
    fun `an acceptance finds the segment whose offer it answers`() {
        val segments = listOf(
            segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1"),
            segment("b", 2_000, 3_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-2"),
        )
        assertEquals("b", TrainAcceptance.match(segments, "offer-2")?.id)
        assertNull(TrainAcceptance.match(segments, "offer-3"))
    }

    @Test
    fun `the filmer's automatic vouch is issued once, for a segment still waiting on an answer`() {
        val offered = segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1")
        assertTrue(TrainAcceptance.shouldVouch(offered))
        // A relay re-delivering the same acceptance must not send a second vouch.
        assertFalse(TrainAcceptance.shouldVouch(offered.copy(state = TrainSegmentState.ACCEPTED)))
        assertFalse(TrainAcceptance.shouldVouch(null))
    }

    @Test
    fun `an acceptance for a segment the filmer never offered is ignored`() {
        val mine = segment("a", 0, 1_000, state = TrainSegmentState.OWN)
        assertFalse(TrainAcceptance.shouldVouch(mine))
    }

    // ---- what an acceptance off a relay is allowed to move -----------------

    private fun acceptance(
        offerId: String = "offer-1",
        rider: String = friend,
        filmer: String = me,
    ) = dev.forgesworn.skative.protocol.OfferAccepted(
        offerId = offerId,
        claimAddress = "30580:$rider:claim-1",
        claimContentHash = "c".repeat(64),
        filmerPubkey = filmer,
    )

    @Test
    fun `an acceptance from the rider it names, for my segment, is acted on`() {
        val offered = segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1")
        assertTrue(TrainAcceptance.accepts(acceptance(), sender = friend, me = me, segment = offered))
    }

    @Test
    fun `somebody answering for a rider who is not them is ignored`() {
        val offered = segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1")
        val stranger = "c".repeat(64)
        assertFalse(TrainAcceptance.accepts(acceptance(), sender = stranger, me = me, segment = offered))
    }

    @Test
    fun `an acceptance addressed to a different filmer is not mine to act on`() {
        val offered = segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.OFFERED, offerId = "offer-1")
        val someoneElse = "d".repeat(64)
        assertFalse(
            TrainAcceptance.accepts(acceptance(filmer = someoneElse), sender = friend, me = me, segment = offered),
        )
    }

    @Test
    fun `an acceptance naming a segment offered to somebody else is ignored`() {
        val other = "e".repeat(64)
        val offered = segment("a", 0, 1_000, rider = other, state = TrainSegmentState.OFFERED, offerId = "offer-1")
        assertFalse(TrainAcceptance.accepts(acceptance(), sender = friend, me = me, segment = offered))
    }

    @Test
    fun `a second delivery of the same acceptance changes nothing`() {
        val accepted = segment("a", 0, 1_000, rider = friend, state = TrainSegmentState.ACCEPTED, offerId = "offer-1")
        assertFalse(TrainAcceptance.accepts(acceptance(), sender = friend, me = me, segment = accepted))
    }

    @Test
    fun `an acceptance matching no segment of mine is ignored`() {
        assertFalse(TrainAcceptance.accepts(acceptance(), sender = friend, me = me, segment = null))
    }

    // ---- taking a published train back (§9, §14, §15) --------------------

    private val videoId = "1".repeat(64)
    private val clipBlob = "2".repeat(64)
    private val stickerBlob = "3".repeat(64)

    private fun train(
        visibility: String = "PUBLIC",
        videoEventId: String? = videoId,
        videoKind: Int? = 22,
        contentKeyHex: String? = null,
    ) = TrainEntity(
        id = "train-1",
        sourceVideoId = "source-1",
        sport = "skate",
        spotId = null,
        contextId = "flat",
        sessionId = "session-1",
        createdAt = 1,
        clipId = "clip-1",
        visibility = visibility,
        videoEventId = videoEventId,
        videoKind = videoKind,
        blobHash = clipBlob,
        blobUrl = "https://server-a.example/$clipBlob.mp4",
        contentKeyHex = contentKeyHex,
        stickerHash = stickerBlob,
        stickerUrl = "https://server-a.example/$stickerBlob.jpg",
    )

    @Test
    fun `narrowing withdraws public trains and Friends trains with an encrypted blob`() {
        assertTrue(TrainUnpublishPlan.needsWithdrawal(train(), Visibility.PRIVATE))
        assertTrue(TrainUnpublishPlan.needsWithdrawal(train(), Visibility.FRIENDS))
        assertFalse(
            TrainUnpublishPlan.needsWithdrawal(train(), Visibility.PUBLIC),
            "a re-tag is not a change of audience",
        )
        assertTrue(TrainUnpublishPlan.needsWithdrawal(train(visibility = "FRIENDS"), Visibility.PRIVATE), "an older public id must still be withdrawn")
        assertTrue(TrainUnpublishPlan.needsWithdrawal(train(visibility = "FRIENDS", videoEventId = null, contentKeyHex = "k"), Visibility.PRIVATE))
        assertFalse(TrainUnpublishPlan.needsWithdrawal(train(videoEventId = null), Visibility.PRIVATE))
        assertFalse(TrainUnpublishPlan.needsWithdrawal(null, Visibility.PRIVATE))
    }

    /**
     * A NIP-71 video is a regular event, so its id is the whole of what a
     * deletion request can name -- and the row is rewritten by the publish
     * queued behind this one, so the id has to travel in the payload.
     */
    @Test
    fun `the payload carries the video and both clear blobs with their host`() {
        val payload = TrainUnpublishPlan.payload("train-1", train())
        val (id, kind) = TrainUnpublishPlan.targets(payload, train = null)
        assertEquals(videoId, id)
        assertEquals(22, kind)
        assertEquals(
            listOf(clipBlob to "https://server-a.example", stickerBlob to "https://server-a.example"),
            TrainUnpublishPlan.clearBlobs(payload, train = null).map { it.hash to it.server },
        )
        assertEquals(listOf(listOf("e", videoId), listOf("k", "22")), TrainUnpublishPlan.tags(id, kind))
    }

    /** §54 drops the encrypted bytes too. */
    @Test
    fun `an encrypted train blob and sticker are captured for deletion`() {
        assertEquals(listOf(clipBlob, stickerBlob), TrainUnpublishPlan.clearBlobs(train(contentKeyHex = "k".repeat(64))).map { it.hash })
    }

    @Test
    fun `nothing to name is no tags at all, rather than a kind 5 about nothing`() {
        assertTrue(TrainUnpublishPlan.tags(null, 22).isEmpty())
    }

    /** Review A P2-4: a whole-train offer's key on a Private train is not a Friends share. */
    @Test
    fun `an offer's key on a Private train withdraws nothing from Kin`() {
        val offered = train(visibility = "PRIVATE", videoEventId = null, contentKeyHex = "k".repeat(64))
        val offers = setOf(clipBlob)
        assertFalse(TrainUnpublishPlan.needsWithdrawal(offered, Visibility.PRIVATE, offers))
        assertFalse(TrainUnpublishPlan.leavesFriends(offered, Visibility.PUBLIC, offers))
        val payload = TrainUnpublishPlan.payload("train-1", offered, offerBlobs = offers)
        assertNull(TrainUnpublishPlan.friendWithdrawal(payload, offered, 100))
        assertTrue(TrainUnpublishPlan.clearBlobs(payload, null).isEmpty(), "the offer's blob is the riders' too")
    }

    /**
     * Review W P2-4: the tier is written on the tap, so a Friends tap that
     * never went out reads FRIENDS; only a finished or tried Friends publish
     * makes the offer's key a share.
     */
    @Test
    fun `an offer's key on a train tapped Friends is no share until a Friends publish is tried`() {
        val tapped = train(visibility = "FRIENDS", videoEventId = null, contentKeyHex = "k".repeat(64))
        val offers = setOf(clipBlob)
        assertFalse(TrainUnpublishPlan.wasFriendsShare(tapped, offers))
        assertFalse(TrainUnpublishPlan.needsWithdrawal(tapped, Visibility.PRIVATE, offers))
        assertTrue(TrainUnpublishPlan.wasFriendsShare(tapped, offers, friendsTried = true))
        assertTrue(TrainUnpublishPlan.wasFriendsShare(tapped.copy(publishedAt = 5), offers))
        assertTrue(TrainUnpublishPlan.wasFriendsShare(tapped), "a key that is no offer's is the rider's own share")
    }

    /** Review A P2-2: Friends -> Public withdraws the Friends copy before the Public publish rewrites the row. */
    @Test
    fun `a Friends train going Public leaves friends to be withdrawn`() {
        val shared = train(visibility = "FRIENDS", videoEventId = null, contentKeyHex = "k".repeat(64))
        assertTrue(TrainUnpublishPlan.leavesFriends(shared, Visibility.PUBLIC))
        assertFalse(TrainUnpublishPlan.leavesFriends(shared, Visibility.FRIENDS))
        assertFalse(TrainUnpublishPlan.leavesFriends(train(), Visibility.PUBLIC), "a Public re-tag has no Friends copy")
    }

    /** Review A P2-1: a captured payload answers alone; the live row may be a newer Friends share. */
    @Test
    fun `a captured train withdrawal never names the live row's newer blob`() {
        val payload = TrainUnpublishPlan.payload("train-1", train())
        val newerShare = train(visibility = "FRIENDS", videoEventId = null, contentKeyHex = "k".repeat(64))
            .copy(blobHash = "9".repeat(64), publishedAt = 5)
        assertNull(TrainUnpublishPlan.friendWithdrawal(payload, newerShare, 100))
        assertTrue(TrainUnpublishPlan.rewrittenSince(payload, newerShare))
        assertFalse(TrainUnpublishPlan.rewrittenSince(payload, newerShare.copy(visibility = "PRIVATE")))
        // An uncaptured payload still reads the row, as before.
        assertEquals("9".repeat(64), FriendTrains.parseWithdrawal(TrainUnpublishPlan.friendWithdrawal("{}", newerShare, 100)!!))
    }
}
