package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.protocol.OfferAccepted
import dev.forgesworn.skative.protocol.TrainSegments

/**
 * The timeline editor's rules, over the domain's [TrainSegment]
 * (decisions-v0.2 §15).
 *
 * [dev.forgesworn.skative.protocol.TrainSegments] is where the arithmetic
 * lives and it knows nothing about a filmer: every segment there names a
 * rider. This is the thin layer that says the filmer's own segments -- the
 * ones with no rider on them -- are theirs, so that two of the *filmer's* own
 * marks overlapping is caught the same way two of a friend's are.
 */
object Trains {

    /** [segments] as the protocol sees them: the filmer's own resolved to [me]. */
    fun toProtocol(segments: List<TrainSegment>, me: String): List<TrainSegments.Segment> =
        segments.map {
            TrainSegments.Segment(
                span = TrainSegments.Span(it.startMs, it.endMs),
                riderPubkey = it.riderPubkey ?: me,
            )
        }

    /** Every fault in [segments] against a source video of [durationMs]. */
    fun validate(segments: List<TrainSegment>, durationMs: Long, me: String): List<TrainSegments.Fault> =
        TrainSegments.validate(toProtocol(segments, me), durationMs)

    /**
     * Whether Save should be offered.
     *
     * An empty train is not a train: there is nothing to trim and nobody to
     * offer anything to, and saving one would leave a row nothing renders.
     */
    fun canSave(segments: List<TrainSegment>, durationMs: Long, me: String): Boolean =
        segments.isNotEmpty() && validate(segments, durationMs, me).isEmpty()
}

/**
 * What saving a train actually does, decided before anything touches the disk
 * or the network (decisions-v0.2 §15).
 *
 * Pure on purpose. The save itself is a long sequence of trims, sticker
 * extractions, encryptions and uploads, any of which can fail on a phone in a
 * car park -- so what has to be right is *which* segments still need doing,
 * and that is decided here where it can be read and tested without a database.
 *
 * The same call builds the plan for a first save and for a retry: a segment
 * that already produced a claim or already had its offer delivered is simply
 * not in the plan, so pressing Retry after two of three segments succeeded
 * does the third and leaves the other two exactly as they are.
 */
object TrainSavePlan {

    /** One segment's worth of work. */
    sealed interface Step {
        val segment: TrainSegment

        /** The filmer's own: trim, sticker, claim, as an ordinary import does. */
        data class Own(override val segment: TrainSegment) : Step

        /** A friend's: trim, sticker, encrypt, upload, and gift-wrap the offer. */
        data class Offer(override val segment: TrainSegment, val riderPubkey: String) : Step
    }

    /**
     * [trainSpan] is the range the whole-train clip is cut from, and it covers
     * every segment whether or not that segment still needs doing -- a retry
     * must not shrink the clip the train view plays.
     */
    data class Plan(val trainSpan: TrainSegments.Span?, val steps: List<Step>)

    fun build(segments: List<TrainSegment>, me: String): Plan {
        val ordered = segments.sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.id }))
        val span = if (ordered.isEmpty()) {
            null
        } else {
            TrainSegments.Span(ordered.minOf { it.startMs }, ordered.maxOf { it.endMs })
        }
        return Plan(
            trainSpan = span,
            steps = ordered.filter { it.isOutstanding(me) }.map { segment ->
                val rider = segment.riderPubkey
                if (segment.isMine(me) || rider == null) {
                    Step.Own(segment)
                } else {
                    Step.Offer(segment, rider)
                }
            },
        )
    }

    /**
     * Whether this segment still has work owed to it.
     *
     * The test is what the segment *produced*, not what its state says: a save
     * that died between uploading the blob and writing the row would leave a
     * segment marked OFFERED with no offer id, and the rider's Retry has to
     * mean something. An own segment is finished when it has a claim; a
     * friend's when the offer has an id, or when they have already answered.
     */
    private fun TrainSegment.isOutstanding(me: String): Boolean = when {
        isMine(me) -> claimId == null
        state == TrainSegmentState.ACCEPTED || state == TrainSegmentState.DECLINED -> false
        else -> offerId == null
    }
}

/**
 * What the filmer does when a kind 30584 comes back (decisions-v0.2 §15).
 *
 * Two decisions, both worth having in one readable place: which of my segments
 * this answers, and whether it earns the automatic witnessed-in-person vouch.
 */
object TrainAcceptance {

    /** The segment whose offer [offerId] answers, or null if it answers none of mine. */
    fun match(segments: List<TrainSegment>, offerId: String): TrainSegment? =
        segments.firstOrNull { it.offerId == offerId }

    /** Whether the claim the rider made is the one the offer described. */
    enum class Match {
        /** Hash for hash, what was filmed. The automatic vouch is earned. */
        AS_OFFERED,

        /** The rider re-tagged before accepting. Honest, and not the filmer's to sign. */
        CHANGED,

        /** No hash was recorded when the offer went out, so nothing can be compared. */
        UNKNOWN,
    }

    /**
     * Whether an acceptance is the claim the offer predicted.
     *
     * The offer's own [dev.forgesworn.skative.protocol.ClipOffer.contentHash]
     * is stored on the segment when it goes out; the acceptance carries the
     * hash of what the rider actually claimed. Equal means the filmer is
     * vouching for the trick they filmed. Different means the rider re-tagged,
     * which they are entitled to do -- it just makes the vouch theirs to give
     * by hand. Missing means this device never recorded it, which is not
     * evidence either way and so is not permission.
     */
    fun match(acceptance: OfferAccepted, segment: TrainSegment?): Match {
        val offered = segment?.offerContentHash ?: return Match.UNKNOWN
        return if (acceptance.claimContentHash.equals(offered, ignoreCase = true)) {
            Match.AS_OFFERED
        } else {
            Match.CHANGED
        }
    }

    /**
     * Whether §15's automatic witnessed-in-person vouch goes out for this
     * acceptance.
     *
     * Only on [Match.AS_OFFERED]. §15 gives this vouch away without a tap
     * because the filmer was holding the camera -- so it can only cover the
     * trick they were holding it for. Anything else is the filmer signing a
     * statement about a trick they did not see, which is worse than no vouch.
     */
    fun autoVouches(acceptance: OfferAccepted, segment: TrainSegment?): Boolean =
        match(acceptance, segment) == Match.AS_OFFERED

    /**
     * Whether to issue [dev.forgesworn.skative.protocol.FilmerVouch] for this
     * acceptance.
     *
     * Once, and only for a segment that was actually offered and is still
     * waiting on an answer. A relay re-delivering the same gift wrap -- which
     * it will, from every relay it reached -- must not send the rider a second
     * vouch, and the segment already being ACCEPTED is what says so.
     */
    fun shouldVouch(segment: TrainSegment?): Boolean =
        segment != null && segment.state == TrainSegmentState.OFFERED

    /**
     * Whether an acceptance arriving off a relay is one this device should act
     * on.
     *
     * Everything here is a guard against somebody else's event, and each one
     * answers a different way this could be abused:
     *
     * - the **sender must be the rider the claim names**. The coordinate says
     *   whose claim it is; a wrap from anybody else answering on their behalf
     *   is not that person accepting anything;
     * - the acceptance must be **addressed to this device's own key**. Anyone
     *   may address a gift wrap to anyone, and a filmer vouch issued for
     *   somebody else's train would be this app putting words in the rider's
     *   mouth about a clip it never shot;
     * - the segment it names must be one **offered to that same rider**,
     *   because an offer id is only meaningful against the segment it was
     *   minted for;
     * - and it must still be **waiting on an answer** ([shouldVouch]), so that
     *   the same wrap arriving from five relays does not earn five vouches.
     */
    fun accepts(
        acceptance: OfferAccepted,
        sender: String,
        me: String,
        segment: TrainSegment?,
    ): Boolean {
        if (acceptance.riderPubkey?.equals(sender, ignoreCase = true) != true) return false
        if (!acceptance.filmerPubkey.equals(me, ignoreCase = true)) return false
        if (segment?.riderPubkey?.equals(sender, ignoreCase = true) != true) return false
        return shouldVouch(segment)
    }
}

/**
 * The human-readable name a shared train goes out under (§15).
 *
 * Its own object because it is a *privacy* decision wearing a formatting
 * decision's clothes. §15 already restricts the `p` tags of a Public train to
 * riders who accepted; the title is the same statement in words, and it is the
 * one a reader actually sees. "Cass · heelflip" in the title of a
 * world-readable event says Cass was at that spot and did that trick -- which
 * is exactly what Cass said no to when they declined the offer, and exactly
 * what a rider who has not answered yet has not said yes to.
 *
 * The Friends tier is deliberately different. That train is delivered inside a
 * NIP-59 wrap to named recipients and carries no `p` tags, so the filmer's own
 * record of their own run stays whole.
 */
object TrainTitle {

    /** What a train with nothing left to name is called. */
    const val FALLBACK: String = "Train"

    /**
     * The segments a train at this tier may name.
     *
     * Public: the filmer's own, and the riders who answered yes. An OFFERED
     * segment is a question nobody has answered, an EXPIRED one is a question
     * that ran out, and a DECLINED one is a no -- none of the three is
     * permission to put somebody's name on a public event.
     */
    fun nameable(segments: List<TrainSegment>, public: Boolean): List<TrainSegment> =
        if (!public) {
            segments
        } else {
            segments.filter { it.riderPubkey == null || it.state == TrainSegmentState.ACCEPTED }
        }

    /** "Me · ollie, Bo · kickflip": who did what, in timeline order. */
    fun build(
        segments: List<TrainSegment>,
        public: Boolean,
        name: (String?) -> String,
    ): String = nameable(segments, public)
        .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.id }))
        .joinToString(", ") { "${name(it.riderPubkey)} · ${it.trickId}" }
        .ifBlank { FALLBACK }
}

/**
 * A train offer sends the whole train (decisions-v0.2 §42), and these are the
 * decisions behind it that are not plumbing.
 *
 * A friend's segment used to go out as its own trimmed clip -- a second or two
 * of a fast train, too short to follow and too fast to see who is who. Now the
 * offer carries the same whole-train clip "Publish train" shares, with the
 * rider's part marked by `segment` and every rider's by a `chapter` tag.
 */
object TrainOffers {

    /**
     * The encrypted whole-train blob that is already on Blossom, if there is
     * one to reuse: the train's own (a Friends publish, or an earlier offer),
     * else any segment's offer that went out as this same clip.
     *
     * Every offer of one train and its Friends publish then share **one**
     * upload. [PublishGate.reusableBlob]'s rule decides each candidate, so a
     * re-cut train clip (its sha256 moved) is never offered the old blob, and
     * a pre-§42 segment-only offer -- whose recorded clip is the segment's --
     * never matches.
     */
    fun reusableBlob(
        train: dev.forgesworn.skative.data.db.TrainEntity,
        segments: List<TrainSegment>,
        clipSha256: String,
    ): PublishGate.ReusableBlob? =
        PublishGate.reusableBlob(
            contentKeyHex = train.contentKeyHex,
            blobSha256 = train.blobHash,
            blobUrl = train.blobUrl,
            stickerUrl = train.stickerUrl,
            publishedClipSha256 = train.publishedClipSha256,
            clipSha256 = clipSha256,
        ) ?: segments.firstNotNullOfOrNull { segment ->
            PublishGate.reusableBlob(
                contentKeyHex = segment.offerContentKeyHex,
                blobSha256 = segment.offerBlobHash,
                blobUrl = segment.offerBlobUrl,
                // A segment's sticker is its own frame, not the train's.
                stickerUrl = null,
                publishedClipSha256 = segment.offerClipSha256,
                clipSha256 = clipSha256,
            )
        }

    /**
     * Whether an offer may record its encrypted blob as the train's own.
     *
     * Not over a Public train's blob: that one is in the clear, and the row is
     * the only record a withdrawal has of what to ask Blossom to delete.
     */
    fun mayRecordOnTrain(train: dev.forgesworn.skative.data.db.TrainEntity): Boolean =
        train.contentKeyHex != null || train.blobHash == null

    /**
     * [segment]'s range in the whole-train clip, which was cut from the source
     * at [clipStartMs] and runs [clipDurationMs]. Null when nothing of the
     * segment is inside the clip.
     */
    fun rangeInClip(segment: TrainSegment, clipStartMs: Long, clipDurationMs: Long): TrainSegments.Span? {
        val start = (segment.startMs - clipStartMs).coerceIn(0, clipDurationMs)
        val end = (segment.endMs - clipStartMs).coerceIn(0, clipDurationMs)
        return if (end > start) TrainSegments.Span(start, end) else null
    }

    /**
     * One chapter per segment, in the clip's own time, named by [name] --
     * the rider's pubkey, or null for the filmer's own.
     */
    fun chapters(
        segments: List<TrainSegment>,
        clipStartMs: Long,
        clipDurationMs: Long,
        name: (String?) -> String,
        /**
         * The segment an offer is about, whose chapter survives the cap
         * whatever else is dropped: it is the receiver's own banner, and a
         * whole-train offer whose rider has no chapter reads as someone
         * else's run.
         */
        keep: TrainSegment? = null,
    ): List<dev.forgesworn.skative.protocol.TrainChapter> {
        val max = dev.forgesworn.skative.protocol.TrainChapters.MAX_CHAPTERS
        val inClip = segments
            .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.id }))
            .mapNotNull { segment -> rangeInClip(segment, clipStartMs, clipDurationMs)?.let { segment to it } }
        val capped = if (inClip.size <= max) {
            inClip
        } else {
            val kept = inClip.firstOrNull { it.first.id == keep?.id }
            if (kept == null) inClip.take(max) else (inClip.filter { it !== kept }.take(max - 1) + kept)
        }
        return capped
            .map { (segment, span) ->
                dev.forgesworn.skative.protocol.TrainChapter(
                    startMs = span.startMs,
                    endMs = span.endMs,
                    name = name(segment.riderPubkey),
                    trick = segment.trickId,
                )
            }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }))
    }

    /**
     * The name a chapter gives a friend: what they said they are called, and
     * never a local rename (§35 session 3) or a key. §42 is explicit that no
     * pubkey rides in a chapter, so the short npub [Friend.wireName] falls
     * back to is not used either.
     */
    fun chapterName(friend: Friend?): String =
        friend?.name?.let(::usableName)
            ?: friend?.nip05?.let(::usableName)
            ?: FRIEND_FALLBACK

    /**
     * [raw] as a chapter will carry it, or null when nothing is left: a name
     * of only zero-width or bidi characters would otherwise become an empty
     * chapter, which the receiver drops -- and an offer with no chapters is
     * read as a segment-only one, though its blob is the whole train.
     */
    fun usableName(raw: String): String? =
        dev.forgesworn.skative.protocol.TrainChapters.cleanName(raw).takeIf { it.isNotEmpty() }

    const val FRIEND_FALLBACK: String = "A friend"
    const val FILMER_FALLBACK: String = "The filmer"
}
