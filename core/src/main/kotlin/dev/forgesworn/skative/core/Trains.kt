package dev.forgesworn.skative.core

import kotlinx.serialization.Serializable

/**
 * A train: one source video that several riders appear in (decisions-v0.2 §15).
 *
 * The filmer tags it once -- sport, spot and context are asked for a single
 * time, because a train is one run at one obstacle -- and then marks in and
 * out on the timeline, saying who is riding each segment.
 *
 * The sport, spot and context live on the train rather than on each segment
 * for the same reason: they are properties of the *session at the obstacle*,
 * not of any one trick. Everything that differs between riders -- the trick,
 * the modifiers, whether they rolled away -- is on the segment.
 */
@Serializable
data class Train(
    val id: String,
    val sourceVideoId: String,
    val sport: Sport,
    val spotId: String? = null,
    /** The catalogue context (the obstacle) every segment shares. */
    val contextId: String,
    val sessionId: String,
    val createdAt: Long,
    /**
     * The trimmed clip covering the whole train, `min(start)..max(end)`.
     *
     * Written at save time and stored like any other clip, because the source
     * video's URI is a photo-picker grant that stops resolving once the picker
     * session ends -- so "play the train" cannot depend on the original file
     * still being reachable. Null only while a save is part-way through.
     */
    val clipId: String? = null,
    /**
     * The tier the whole train has been shared at, if it has (§15's "Publish
     * train"). Private is not a publication: it is the default and the state a
     * train stays in unless the filmer chooses otherwise (§4).
     */
    val visibility: Visibility = Visibility.PRIVATE,
    /**
     * The brands the filmer tagged on the whole run (decisions-v0.2 §17).
     *
     * On the train rather than on each segment, for the same reason the sport
     * and the obstacle are: a train is one run at one spot, and the filmer is
     * asked once. A rider who takes their segment as a claim tags their own.
     */
    val brandIds: List<String> = emptyList(),
    /** Milliseconds, as this device published it. */
    val publishedAt: Long? = null,
    /**
     * The NIP-71 video event a Public train went out as, and its kind.
     *
     * A train is not a claim -- nobody is claiming a trick by publishing the
     * whole run -- so unlike a Public clip it publishes *once*, as a video,
     * with no kind 30580 beside it. The id is kept so it can be withdrawn.
     */
    val videoEventId: String? = null,
    val videoKind: Int? = null,
    /**
     * The filmer's own quarter turn, clockwise, from the add flow's rotate
     * control. Kept on the row so a retry after a save that died before its
     * first cut -- when there is no cut sibling to read the turn off -- cuts
     * the rest the way the filmer chose. Null on rows from before this was
     * kept: those fall back to reading a cut clip.
     */
    val rotation: Int? = null,
)

/**
 * Where one segment of a train has got to (decisions-v0.2 §15).
 *
 * [OWN] is the filmer's own segment, which becomes an ordinary claim and needs
 * nobody's permission. The other four are the life of a clip offer: sent,
 * answered yes, answered no, or never answered inside the 30 days §15 allows.
 */
@Serializable
enum class TrainSegmentState {
    /** The filmer's own segment. It became a claim of theirs, or is about to. */
    OWN,

    /** The offer has gone out to the rider and nothing has come back. */
    OFFERED,

    /** The rider took it: their claim exists, and the filmer has vouched. */
    ACCEPTED,

    /**
     * The rider said no.
     *
     * Only ever set locally by the rider's own device -- §15 is explicit that
     * Decline sends nothing, so a filmer never learns this and never shows it.
     */
    DECLINED,

    /** Thirty days went by with no answer. */
    EXPIRED,
}

/**
 * One rider's part of a train: a half-open span `[startMs, endMs)` of the
 * source video and what they did in it.
 *
 * [riderPubkey] is null for the filmer themselves, rather than their own
 * pubkey, so a segment stays the filmer's own across a change of signer -- a
 * rider who connects My Signet after tagging a train has not stopped being the
 * person in the clip.
 */
@Serializable
data class TrainSegment(
    val id: String,
    val trainId: String,
    val startMs: Long,
    val endMs: Long,
    /** The friend riding this segment, or null for the filmer themselves. */
    val riderPubkey: String? = null,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String> = emptyList(),
    val outcome: Outcome = Outcome.LANDED,
    val state: TrainSegmentState = TrainSegmentState.OWN,
    /** The claim this became, for an own segment. */
    val claimId: String? = null,
    /** The [dev.forgesworn.skative.protocol.ClipOffer] id, for a friend's segment. */
    val offerId: String? = null,
    /**
     * The claim content hash the offer predicted, recorded when it went out.
     *
     * §15 hands the filmer's witnessed-in-person vouch out without a tap,
     * because the filmer was holding the camera -- but that reasoning covers
     * the trick they *filmed*. The rider may re-tag before accepting, and the
     * acceptance carries the hash of what they claimed. Without this, the
     * filmer had nothing to compare it to, and signed for whatever came back.
     * Null on a segment offered by a build that did not record it, which is
     * "unknown" and never "as offered".
     */
    val offerContentHash: String? = null,
    /** The hash the rider's acceptance actually reported, once one has come back. */
    val acceptedContentHash: String? = null,
    /**
     * The encrypted blob this segment's offer was uploaded as, and the key
     * that opens it, recorded the moment the upload succeeded.
     *
     * A retry that re-encrypts the same clip gets a fresh nonce and so a
     * different sha256 -- a second copy of a friend's riding on a public blob
     * store, uploaded again over exactly the signal that failed the first
     * time. [offerClipSha256] is the clip file's own hash at that moment, so a
     * segment the filmer has since re-trimmed is uploaded afresh rather than
     * offered a blob of something else.
     */
    val offerBlobUrl: String? = null,
    val offerBlobHash: String? = null,
    val offerStickerUrl: String? = null,
    val offerStickerHash: String? = null,
    val offerContentKeyHex: String? = null,
    val offerClipSha256: String? = null,
    /**
     * The `30580:<rider>:<d>` coordinate of the claim the rider made by
     * accepting, once they have.
     *
     * A coordinate rather than an id because it is *their* claim: it lives on
     * their phone, not this one, and the only thing this device can hold is
     * the address the acceptance named -- which is also what the filmer's
     * automatic vouch binds itself to.
     */
    val claimAddress: String? = null,
    /** The trimmed clip cut for this segment. */
    val clipId: String? = null,
    /**
     * Why the last attempt to save this segment failed, in words the rider can
     * act on, or null.
     *
     * Per segment rather than per train because §15's promise is that one
     * failure does not lose the others: the train view shows a Retry beside
     * the segment that failed and leaves the rest alone.
     */
    val lastError: String? = null,
) {
    val durationMs: Long get() = endMs - startMs

    /** Whether this is the filmer's own segment, [me] being their active pubkey. */
    fun isMine(me: String): Boolean = riderPubkey == null || riderPubkey.equals(me, ignoreCase = true)

    /**
     * Whether the rider accepted something other than what was offered.
     *
     * Shown on the chapter bar, and it is the reason there is no automatic
     * vouch on this segment. Deliberately false when either hash is missing:
     * this device not having recorded one is not evidence the rider changed
     * anything, and the row should not say it was.
     */
    val acceptedWithChanges: Boolean
        get() = offerContentHash != null &&
            acceptedContentHash != null &&
            !offerContentHash.equals(acceptedContentHash, ignoreCase = true)
}
