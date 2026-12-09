package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.ClaimPublication

/**
 * Keeps the outbox and a claim's tier from disagreeing.
 *
 * The tier changes the instant the rider taps it; the upload that makes it so
 * happens minutes later, when there is signal. Between the two the rider can
 * change their mind, and a queue that does not notice will publish a clip the
 * collection has already been showing as private.
 *
 * Two rules, and both are needed. [superseded] clears the queued work when the
 * tier changes, which handles the ordinary case. [shouldPublish] is the check
 * at execution time, which handles the case [superseded] cannot: a job that was
 * already running when the rider tapped Private.
 */
object PublishGate {

    /**
     * The ids of queued publishes for [claimId] that a tier change makes wrong.
     *
     * FAILED jobs are included: leaving one behind means the Retry button on
     * the clip screen can resurrect a publish of a tier the rider abandoned.
     * RUNNING jobs are not -- there is nothing to cancel mid-upload, which is
     * exactly what [shouldPublish] is for.
     */
    fun superseded(jobs: List<OutboxJob>, claimId: String): List<String> = jobs
        .filter { it.type == OutboxJobType.PUBLISH_CLAIM }
        .filter { it.claimId == claimId }
        .filter { it.state == OutboxState.PENDING || it.state == OutboxState.FAILED }
        .map { it.id }

    /**
     * Whether a publish of [claimId] is in flight right now.
     *
     * The one case where "nothing has been published yet" is not the same as
     * "there is nothing to withdraw". A running job may have signed and sent
     * the 30580 a moment ago and not yet written the row, so a rider tapping
     * Private -- or Delete -- on a claim whose row still says `nostrEventId`
     * is null can still be tapping it on something that is already on three
     * relays. [shouldPublish] closes most of that window at the far end; this
     * covers the sliver it cannot, by queueing the withdrawal anyway. It costs
     * one kind 5 naming an address that may hold nothing, which relays are
     * entitled to ignore and which says nothing a deletion request does not.
     */
    fun hasRunningPublish(jobs: List<OutboxJob>, claimId: String): Boolean = jobs.any {
        it.type == OutboxJobType.PUBLISH_CLAIM && it.claimId == claimId && it.state == OutboxState.RUNNING
    }

    /**
     * The job types a rider may cancel while they are still waiting to be sent.
     *
     * Only publishing something new. **Never a withdrawal or a deletion**
     * (`UNPUBLISH_*`, `DELETE_GAME`): a cancelled one would leave the thing
     * live on every relay the rider asked to be rid of it, with nothing on the
     * phone left to remember to try again. Anything else is left out until it
     * has a screen that can show the cancel honestly -- cancelling the others
     * would also leave a local row (a game move, an offer) saying something
     * went out that did not.
     */
    val CANCELLABLE_BEFORE_SENDING: Set<OutboxJobType> = setOf(OutboxJobType.PUBLISH_CLAIM)

    /**
     * Whether the row names a plaintext blob: uploaded in the clear, with no
     * key beside it.
     *
     * A Friends blob is ciphertext and always carries its key; a Public one
     * is the rider's face at a named spot, readable by anyone with the url.
     * The Public publish writes it down the moment the upload returns (before
     * anything is signed), so this is what says "something went up and nothing
     * ever named it" to a Private tap, a delete or a cancel.
     */
    fun hasClearBlob(publication: ClaimPublication?): Boolean =
        publication != null && publication.contentKeyHex == null &&
            (publication.blobSha256 != null || publication.blobUrl != null || publication.stickerUrl != null)

    /**
     * Whether the claim is published as far as the rider should be told: an
     * event id **and** an acknowledgement. The Public publish records the
     * signed event's id *before* it sends it, so an id on its own is "sent,
     * unconfirmed" -- worth withdrawing, not worth a "Published" badge.
     */
    fun isLive(publication: ClaimPublication?): Boolean =
        publication?.nostrEventId != null && publication.publishedAt != null

    /**
     * Whether anything of this claim may be on the network that only a
     * withdrawal can take back: a signed event, a video, or a clear blob.
     */
    fun leftTrace(publication: ClaimPublication?): Boolean =
        publication != null &&
            (publication.nostrEventId != null || publication.videoEventId != null || publication.contentKeyHex != null || publication.noteEventId != null || hasClearBlob(publication))

    /**
     * Whether the rider can cancel [job] now.
     *
     * Waiting (not running, not failed -- a failed one has Retry, and a tier
     * change clears it), a cancellable type, and **never published**: no
     * acknowledged publish, no video, and no Friends key (wraps may have gone
     * out). A claim that has been published is taken down by changing its tier;
     * cancelling its re-publish would leave the old one standing under a label
     * that no longer describes it.
     *
     * An attempt that failed part-way **can** be cancelled even though it left
     * a trace (a clear blob, an unacknowledged event): the cancel then queues
     * the withdrawal ([leftTrace]) rather than going quietly Private with the
     * trace still out there.
     */
    fun canCancelQueued(job: OutboxJob, publication: ClaimPublication?, jobs: List<OutboxJob>): Boolean {
        if (job.type !in CANCELLABLE_BEFORE_SENDING || job.state != OutboxState.PENDING) return false
        val claimId = job.claimId ?: return false
        if (publication == null) return false
        if (publication.contentKeyHex != null) return false
        if (publication.publishedAt != null || publication.videoEventId != null) return false
        return !hasRunningPublish(jobs, claimId)
    }

    /**
     * Whether a publish should still go ahead, given the claim's tier as the
     * database holds it **now**.
     *
     * A job that fails this completes as a no-op rather than an error: nothing
     * went wrong, the rider simply changed their mind, and a red Retry button
     * offering to publish something they made private would be worse than
     * useless. A claim that has been deleted outright reads as null and is
     * likewise not published.
     */
    fun shouldPublish(visibilityNow: Visibility?): Boolean =
        visibilityNow != null && visibilityNow != Visibility.PRIVATE

    /**
     * Whether moving to [wanted] has to withdraw what is already out there
     * first (§9, §14).
     *
     * Only one direction needs it: away from Public. A Public claim is two
     * signed events anybody can read and two blobs anybody can fetch, and the
     * Friends publish that replaces it takes none of them down -- it writes a
     * new row over the one that named them, so a minute later nothing on the
     * phone knows the video's id at all. Narrowing an audience has to mean the
     * wider one loses what it was given.
     *
     * Widening does not: a Friends claim went out as gift wraps, so there is
     * no public copy to retract, and going Public is the rider choosing to
     * show more rather than less. Republishing at the tier it is already at is
     * a re-tag, not a change of audience.
     */
    fun needsWithdrawal(published: ClaimPublication?, wanted: Visibility): Boolean {
        val was = published?.visibility?.let { name -> Visibility.entries.firstOrNull { it.name == name } }
        return was == Visibility.PUBLIC && wanted != Visibility.PUBLIC &&
            leftTrace(published)
    }

    /**
     * Whether a vouch for a claim has to be gift-wrapped (§4).
     *
     * "A vouch is never more visible than the claim it references" was decided
     * in two view models, by an equality test on the wrong side of the rule:
     * `claim.visibility == FRIENDS`, so anything that was not exactly
     * `friends` got a public kind 31000. `SkativeClaim.parse` maps an absent
     * or unrecognised `visibility` tag to PRIVATE, and that value is stored
     * verbatim -- so a friend's gift-wrapped claim from a client that does not
     * write the tag, or writes one a later spec adds, was vouched for in the
     * clear. A public vouch names the claim's address, the claimant's pubkey
     * and its content hash, which is the existence of a non-public clip
     * published to everyone.
     *
     * So the question is asked the right way round and in one place: wrap
     * unless the claim is *known* to be Public. A claim this device has no row
     * for at all -- the in-person QR path, whose claim may be Private -- reads
     * as null and is wrapped, which is the safe direction and the direction
     * the callers all chose by hand anyway.
     *
     * [contentKeyHex] settles it regardless: a claim whose key this device
     * holds arrived inside a gift wrap, whatever its tag says.
     */
    fun wrapVouch(claimVisibilityTag: String?, contentKeyHex: String?): Boolean {
        if (contentKeyHex != null) return true
        return !claimVisibilityTag.equals(dev.forgesworn.skative.protocol.Visibility.PUBLIC.tagValue, true)
    }

    /** A Friends blob that is still good, with the key that opens it. */
    data class ReusableBlob(
        val contentKeyHex: String,
        val blobSha256: String,
        val blobUrl: String,
        val stickerUrl: String?,
    )

    /**
     * The blob a re-publish should reuse, or null if it has to make a new one.
     *
     * A vouch binds itself to the claim's content hash, and that hash covers
     * the `x` tag -- the sha256 of the uploaded blob. A Friends blob is
     * encrypted with a fresh nonce every time, so re-encrypting the very same
     * clip produces a different hash and silently orphans every vouch already
     * given for it. Re-tagging a claim, or adding a friend and re-sharing, is
     * exactly when that happens.
     *
     * So an unchanged clip keeps the blob it already has. Only a clip whose
     * file has actually changed -- a re-trim, which moves its sha256 -- draws a
     * fresh key, and then the vouches were orphaned by the edit anyway, which
     * is the intended behaviour.
     */
    fun reusableBlob(publication: ClaimPublication?, clipSha256: String): ReusableBlob? = reusableBlob(
        contentKeyHex = publication?.contentKeyHex,
        blobSha256 = publication?.blobSha256,
        blobUrl = publication?.blobUrl,
        stickerUrl = publication?.stickerUrl,
        publishedClipSha256 = publication?.publishedClipSha256,
        clipSha256 = clipSha256,
    )

    /**
     * The same rule over loose values, for a train segment's clip offer (§15).
     *
     * A segment carries its own uploaded blob rather than a
     * [ClaimPublication], because an offer is not a claim -- it is the
     * filmer's message about somebody else's trick. The reasoning is
     * identical, and one more reason applies: an offer's blob is a clip of a
     * *friend*, so re-uploading it on every retry leaves a second encrypted
     * copy of somebody else's riding on a public blob store, and does it over
     * exactly the signal that failed the first attempt.
     */
    fun reusableBlob(
        contentKeyHex: String?,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        publishedClipSha256: String?,
        clipSha256: String,
    ): ReusableBlob? {
        val key = contentKeyHex ?: return null
        val hash = blobSha256 ?: return null
        val url = blobUrl ?: return null
        if (publishedClipSha256 != clipSha256) return null
        return ReusableBlob(key, hash, url, stickerUrl)
    }
}
