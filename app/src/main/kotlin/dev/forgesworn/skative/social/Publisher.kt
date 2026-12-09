package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.GameBagEntity
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.MyReportEntity
import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlobPresence
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.BlossomHeadFailed
import dev.forgesworn.skative.net.BlossomRefused
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.ClipOffer
import dev.forgesworn.skative.protocol.CoachAttestations
import dev.forgesworn.skative.protocol.CoachedBy
import dev.forgesworn.skative.protocol.CoachesAt
import dev.forgesworn.skative.protocol.EventCancellation
import dev.forgesworn.skative.protocol.FilmerVouch
import dev.forgesworn.skative.protocol.TrainSegments
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.OfferAccepted
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.data.nextCreatedAt
import dev.forgesworn.skative.core.RsvpAnswer
import dev.forgesworn.skative.protocol.RidesForClaim
import dev.forgesworn.skative.protocol.AngleRequest
import dev.forgesworn.skative.protocol.GameBag
import dev.forgesworn.skative.protocol.GameLeft
import dev.forgesworn.skative.protocol.SkateGame
import dev.forgesworn.skative.protocol.SuggestionLanded
import dev.forgesworn.skative.protocol.TrickSuggestion
import dev.forgesworn.skative.protocol.TutorialLink
import dev.forgesworn.skative.protocol.TutorialVideo
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.SkateGameMode
import dev.forgesworn.skative.protocol.SkatePickRule
import dev.forgesworn.skative.protocol.SkateMove
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.SponsorAttestation
import dev.forgesworn.skative.protocol.SponsorRequest
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.OwnershipClaim
import dev.forgesworn.skative.protocol.SkativeSpot
import dev.forgesworn.skative.protocol.SpotFlagReply
import dev.forgesworn.skative.protocol.SpotFlag
import dev.forgesworn.skative.protocol.SpotFlagReason
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.VouchMethod
import dev.forgesworn.skative.protocol.hexToBytes
import dev.forgesworn.skative.protocol.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Everything that puts a claim or a vouch on the network.
 *
 * The three visibility tiers of decisions v0.2 section 2 are three quite
 * different jobs:
 *
 * - **Private** never gets here at all. Nothing leaves the device.
 * - **Public** uploads the clip and its sticker to Blossom in the clear, then
 *   publishes one kind 30580 that anyone can read.
 * - **Friends** encrypts the clip with a fresh per-clip key, uploads the
 *   *ciphertext*, and delivers the key to each friend inside their own NIP-59
 *   gift wrap. One wrap per friend, plus one to self so a second device could
 *   recover the clip: a single wrap several people could open would tell each
 *   of them who else can see it.
 *
 * Nothing here is called from the UI thread or waited on by it -- the work is
 * queued in the outbox and run by [OutboxProcessor].
 */
class Publisher(
    private val db: SkativeDatabase,
    private val scrapbook: ScrapbookRepository,
    private val friends: FriendsRepository,
    private val signers: SignerProvider,
    private val pool: RelayPool,
    private val blossom: BlossomClient,
    private val media: MediaStorage,
    private val settings: NetworkSettings,
    private val cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val partPublisher: () -> PartPublisher? = { null },
    /**
     * Where a brand owner's freshly signed attestation is filed on the way out
     * (§17).
     *
     * A supplier rather than the repository itself, for [FeedSync]'s reason:
     * the repository is built after the publisher in the container, and a hard
     * edge between them would be a cycle. Read when a job runs, which is long
     * after everything is constructed. The default is a publisher that
     * publishes and files nothing, which is what a test of publishing wants.
     */
    private val sponsorships: () -> dev.forgesworn.skative.data.SponsorshipRepository? = { null },
    /**
     * Where a freshly signed §21d attestation is filed on the way out, so the
     * coach's listing shows it without waiting for a relay to echo it back.
     *
     * A supplier for [sponsorships]'s reason: the repository is built after
     * the publisher in the container.
     */
    private val coaches: () -> dev.forgesworn.skative.data.CoachesRepository? = { null },
    /**
     * The newest kind 0 seen for each rider, which a profile edit merges onto
     * when the relays that answered hold nothing newer. The app's is kept on
     * disk; the default, for tests, in memory.
     */
    private val ownProfiles: dev.forgesworn.skative.identity.OwnProfileCache =
        dev.forgesworn.skative.identity.OwnProfileCache.inMemory(),
    /**
     * Whether this identity may publish at the Public tier (§4).
     *
     * [dev.forgesworn.skative.data.FeedGateway.publicSharing] is where the rule
     * lives; a flow rather than a value because a guardian can change the
     * stage while the app is open, and read at the tap rather than held
     * because the answer that matters is the one at the moment the rider asks.
     *
     * The default is "yes", which is what a local identity is: §4's rule is
     * about a Signet-derived identity, and a test of publishing wants none of
     * it.
     */
    private val publicSharing: kotlinx.coroutines.flow.Flow<Boolean> =
        kotlinx.coroutines.flow.flowOf(true),
    /**
     * Whether an RSVP may go to the relays (§21c).
     *
     * `EventsRepository.rsvp` asks this at the tap, which is where the row is
     * written and where the screen is told what happened. This is the same
     * question asked again when the job actually runs, closing the window in
     * which an identity becomes a dependant between the tap and the send --
     * "a child's RSVP is never published" is about what leaves the phone, and
     * the moment it leaves is here.
     */
    private val rsvpPublishing: kotlinx.coroutines.flow.Flow<Boolean> =
        kotlinx.coroutines.flow.flowOf(true),
    /**
     * The rider's own display name, for the one place the publisher writes it
     * into an event: a train's title names the filmer's own segments (§15).
     * Read when a job runs. Null where there is no profile, which is what a
     * test of publishing has.
     */
    private val ownName: () -> String? = { null },
    /**
     * Cuts `startMs..endMs` out of a local video into `output` (§42): the
     * container's is Media3's [dev.forgesworn.skative.media.ClipTrimmer].
     *
     * Only a claim whose file is a whole train with the claim a range inside
     * it needs one, and without one such a claim refuses to share rather than
     * let the whole train out. A seam, like `TrainSaver`'s, because
     * Transformer needs a real device.
     */
    private val cutRange: (suspend (input: File, startMs: Long, endMs: Long, output: File) -> File)? = null,
    /**
     * Whether the reporter is a dependant right now (report abuse v1a,
     * decision 3): a child's report is never published, it goes privately to
     * the author. Read at the tap. The container's reads the cached stage with
     * [dev.forgesworn.skative.protocol.SignetDependantStatus.isDependant]; a
     * test of publishing is an adult.
     */
    private val reporterIsDependant: suspend () -> Boolean = { false },
    /**
     * Whether My Signet's word on this device has been asked for since this sign-in (report abuse v1a, Q1). A
     * fresh install's null stage reads as an adult, so a **public** report job waits (it fails and is retried)
     * until this is true. The container's tries a status read if none has finished. A test of publishing has
     * nothing to wait for.
     */
    private val reporterStageKnown: suspend () -> Boolean = { true },
    /** The send times of this phone's new reports, for [DAILY_REPORT_LIMIT]; see [ReportQuota]. */
    private val reportQuota: ReportQuota = InMemoryReportQuota(),
) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The file a claim's clip leaves the device as (§42).
     *
     * For almost every clip that is the clip's own file. For an accepted
     * whole-train offer the file is the whole train and the claim is the
     * rider's segment of it; the train goes no further than the filmer sent
     * it, so the segment is cut out and the cut is what gets shared. Returns
     * the file and whether it is a temporary cut the caller deletes.
     */
    private suspend fun shareableClipFile(clip: dev.forgesworn.skative.core.Clip, name: String): Pair<File, Boolean> {
        val file = File(clip.filePath)
        if (!file.exists()) throw IOException("the clip file is missing")
        if (clip.fileStartMs == null) return file to false
        val cut = cutRange ?: throw IOException("this clip is part of a friend's train and cannot be cut here")
        val output = File(cacheDir, "$name-cut.mp4").apply { parentFile?.mkdirs() }
        return cut(file, clip.rangeStartInFileMs, clip.rangeEndInFileMs, output) to true
    }

    // ---- queueing --------------------------------------------------------

    /**
     * Marks a claim's visibility locally and queues the work to make it so.
     *
     * The local change lands immediately because that is what the rider asked
     * for and what the collection should show; the network catches up.
     *
     * **Narrowing the audience withdraws what the wider one was given, first.**
     * Public → Friends used to be one publish: the 30580 was replaced with a
     * gift-wrapped one, the NIP-71 video and the clear blobs stayed exactly
     * where they were, and the row that named them was overwritten -- so a
     * rider who then went Private could no longer ask a relay to drop the
     * video, because nothing on the phone knew its id any more. So the
     * unpublish is queued *before* the new publish, with everything it needs
     * captured into its payload, and the outbox runs them in that order.
     */
    suspend fun share(claimId: String, visibility: Visibility): String? {
        // Logged out is refused before anything moves, the same as below:
        // the queue behind the tier change needs somebody to queue as.
        requireLoggedIn()
        // §4: a Signet-derived identity is private-by-default with Public
        // disabled until the guardian turns it on. Refused before anything is
        // written, so the claim stays at the tier it is at rather than being
        // marked Public and then quietly never published -- which would be the
        // worst of both, a bag that says Public and a network that never saw
        // it. The share sheet greys the option out and says why; this is the
        // choke point behind it, because a rule enforced only in a screen is a
        // rule the next screen forgets.
        //
        // Withdrawing is never gated, though (review A P3-5b): a rider who
        // switches "Post to my Nostr feed" off while Public is closed still
        // has the note taken down.
        if (visibility == Visibility.PUBLIC && !publicSharing.first()) queueNoteWithdrawalWhileClosed(claimId)
        requirePublicAllowed(visibility)

        return db.withTransaction {
            // Queued publishes go first, and before the new tier is written. A job
            // left in the queue would otherwise publish the tier the rider has
            // just abandoned, minutes after the collection stopped showing it.
            val queued = db.outboxDao().forClaim(claimId).map { it.toJob() }
            PublishGate.superseded(queued, claimId).forEach { db.outboxDao().delete(it) }
            val running = PublishGate.hasRunningPublish(queued, claimId)
            // What the running publish is putting out, from its own payload: the
            // row's tier says what was tapped last, not what is in flight (review
            // W P2-3). One putting out the tier just tapped is what the rider
            // asked for, and no withdrawal of it.
            val inFlight = runningTier(queued, claimId)?.takeIf { it != visibility }

            val published = db.claimPublicationDao().byId(claimId)
            val postNote = db.claimDao().byId(claimId)?.claim?.postToNostrFeed == true
            db.claimPublicationDao().setVisibility(claimId, visibility.name)
            when (visibility) {
                Visibility.PRIVATE ->
                    // A running publish is withdrawn too, even though the row
                    // names no event yet: it may have signed and sent one in the
                    // last second. A Public one is then named by its address.
                    if (PublishGate.leftTrace(published) || running) {
                        enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, unpublishPayload(claimId, published, queued, inFlight))
                    } else {
                        null
                    }
                Visibility.FRIENDS, Visibility.PUBLIC -> {
                    if (PublishGate.needsWithdrawal(published, visibility)) {
                        enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, unpublishPayload(claimId, published, queued, inFlight))
                    }
                    if (visibility == Visibility.PUBLIC) {
                        // Friends -> Public: the Public upload overwrites the row's
                        // blob and key, so the old ciphertext is dropped first,
                        // while the row still names it (review A P2-2, P3-3).
                        UnpublishPlan.retiredFriendsBlobs(claimId, published, protectedBlobs(claimId, published))
                            ?.let { enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, it) }
                    } else {
                        // Back to Friends before that drop ran: the ciphertext is
                        // the Friends blob again, and the re-share reuses it.
                        queued.filter {
                            it.type == OutboxJobType.UNPUBLISH_CLAIM && it.state != OutboxState.RUNNING &&
                                it.state != OutboxState.DONE && UnpublishPlan.isBlobsOnly(it.payload)
                        }.forEach { db.outboxDao().delete(it.id) }
                    }
                    enqueue(
                        OutboxJobType.PUBLISH_CLAIM,
                        claimId,
                        buildJsonObject {
                            put("visibility", visibility.name)
                            if (!postNote) {
                                published?.noteEventId?.let { put("withdrawNoteId", it) }
                            }
                        }.toString(),
                    )
                }
            }
        }
    }

    /**
     * Deletes a claim and asks the relays to drop what was published of it.
     *
     * Deleting a shared claim used to leave it on every relay that took it: the
     * rider saw it vanish from their bag and had no way to know it had not
     * vanished from anywhere else. The NIP-09 request carries what it needs in
     * its own payload, because by the time it runs the row it would have read
     * that from is gone.
     */
    suspend fun deleteClaim(claimId: String): String? {
        val published = db.claimPublicationDao().byId(claimId)
        // A publish that is running right now may already have signed and sent
        // the 30580, and the row it would have written that on is about to be
        // deleted. The payload is captured either way, so the request goes out
        // naming the claim's address whether or not anything reached a relay
        // -- which is the only handle left once the row is gone.
        val jobs = db.outboxDao().forClaim(claimId).map { it.toJob() }
        val running = PublishGate.hasRunningPublish(jobs, claimId)
        val inFlight = runningTier(jobs, claimId)
        // Captured before the delete, which unlinks the offers and moves a
        // borrowed blob is checked against.
        val payload = published?.takeIf { PublishGate.leftTrace(it) || running }
            ?.let { unpublishPayload(claimId, it, jobs, inFlight) }
            ?: unpublishPayload(claimId, null, inFlight = inFlight).takeIf { running }
        // Before the delete, not at the enqueue after it: a claim gone from
        // the bag with no request queued is one left on every relay. But only
        // a claim that has (or might have) reached one needs somebody logged
        // in to ask for it back -- a clip that was never published is purely
        // local, and deleting it needs no account (part C decisions).
        if (payload != null) requireLoggedIn()
        // The delete clears the rest of the queue for this claim, so the
        // unpublish is enqueued after it rather than before -- but in the
        // same transaction (review 0.5.2, M11).
        var jobId: String? = null
        scrapbook.deleteClaim(claimId) {
            jobId = payload?.let { enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, it) }
        }
        return jobId
    }

    /**
     * "Cancel" on a share that is still waiting to be sent: drops the queued
     * publish and puts the claim back to Private, so the Bag stops describing a
     * share that will not happen. False, and nothing touched, when it is not
     * safe -- see [PublishGate.canCancelQueued]: only [OutboxJobType.PUBLISH_CLAIM],
     * and only for a claim that was never published. A failed attempt that left a
     * trace (a clear blob, an unacknowledged event) queues its withdrawal as part
     * of the cancel. A withdrawal can never be cancelled here.
     */
    suspend fun cancelQueuedPublish(jobId: String): Boolean = db.withTransaction {
        val job = db.outboxDao().byId(jobId)?.toJob() ?: return@withTransaction false
        val claimId = job.claimId ?: return@withTransaction false
        val jobs = db.outboxDao().forClaim(claimId).map { it.toJob() }
        if (!PublishGate.canCancelQueued(job, db.claimPublicationDao().byId(claimId), jobs)) return@withTransaction false
        val published = db.claimPublicationDao().byId(claimId)
        db.outboxDao().delete(jobId)
        db.claimPublicationDao().setVisibility(claimId, Visibility.PRIVATE.name)
        // A failed attempt may have left a clear blob on Blossom or a signed
        // event on a relay that no relay acknowledged. Going Private quietly
        // would leave both there, so the same withdrawal a Private tap queues
        // goes out now.
        if (PublishGate.leftTrace(published)) {
            enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, unpublishPayload(claimId, published, jobs))
        }
        true
    }

    /**
     * What the deletion request needs, captured now.
     *
     * A Friends claim has no signed event -- it went out as gift wraps -- so
     * its stored "event id" is the addressable coordinate. Only a real 64-hex
     * event id belongs in an `e` tag.
     *
     * A blob a game move or an accepted offer still needs is left out (§40,
     * review A P2-4), and a key that came with one is no sign of a Friends
     * share unless a Friends publish of this claim has actually been tried:
     * running, or with an attempt spent ([jobs] is the claim's queue). Only
     * a Friends one: a Public attempt hands no friend a key.
     *
     * [inFlight] is the tier the publish running at the tap is putting out
     * ([runningTier]), when the withdrawal has to take that back too.
     */
    private suspend fun unpublishPayload(
        claimId: String,
        published: dev.forgesworn.skative.data.db.ClaimPublication?,
        jobs: List<OutboxJob> = emptyList(),
        inFlight: Visibility? = null,
    ): String {
        val kept = protectedBlobs(claimId, published)
        val tried = jobs.any {
            it.type == OutboxJobType.PUBLISH_CLAIM && it.claimId == claimId &&
                UnpublishPlan.publishTier(it.payload) == Visibility.FRIENDS &&
                (it.state == OutboxState.RUNNING || it.attempts > 0)
        }
        return UnpublishPlan.payload(
            claimId = claimId,
            published = published,
            keyBorrowed = kept.isNotEmpty() && !tried,
            protectedBlobs = kept,
            inFlight = inFlight,
        )
    }

    /**
     * The tier a running publish of [claimId] is putting out, read from the
     * job's own payload and never from the row (review W P2-3); Public when
     * any running one is. Null when none is running or none says.
     */
    private fun runningTier(jobs: List<OutboxJob>, claimId: String): Visibility? {
        val tiers = jobs.filter {
            it.type == OutboxJobType.PUBLISH_CLAIM && it.claimId == claimId && it.state == OutboxState.RUNNING
        }.mapNotNull { UnpublishPlan.publishTier(it.payload) }
        return if (Visibility.PUBLIC in tiers) Visibility.PUBLIC else tiers.firstOrNull()
    }

    /**
     * Saves a withdrawal's settled payload ([UnpublishPlan.settle]) on its
     * job, read afresh in a transaction so a job deleted meanwhile is not
     * brought back.
     */
    private suspend fun savePayload(jobId: String, payload: String) {
        db.withTransaction {
            db.outboxDao().byId(jobId)?.let { db.outboxDao().upsert(it.copy(payload = payload)) }
        }
    }

    /**
     * The blobs on [published] a withdrawal must never delete (§40, review A
     * P2-4): an encrypted blob a game move of this claim still uses, which
     * [GamesRepository.delete] decides about after its own independence
     * check; or one an accepted offer brought, which the filmer uploaded and
     * is not this rider's to delete at all. Empty for a clear blob.
     */
    private suspend fun protectedBlobs(
        claimId: String,
        published: dev.forgesworn.skative.data.db.ClaimPublication?,
    ): Set<String> {
        if (published?.contentKeyHex == null) return emptySet()
        val hashes = UnpublishPlan.allBlobs(published).map { it.hash.lowercase() }.toSet()
        if (hashes.isEmpty()) return emptySet()
        val move = db.gameMoveDao().byClaim(claimId) != null
        val offer = db.clipOfferDao().byClaim(claimId).any { it.blobHash.lowercase() in hashes }
        return if (move || offer) hashes else emptySet()
    }

    /**
     * Queues the withdrawal of a Public claim's note while Public itself is
     * closed: the job withdraws the note and then finds the gate shut, so it
     * publishes nothing (review A P3-5b).
     */
    private suspend fun queueNoteWithdrawalWhileClosed(claimId: String) {
        val published = db.claimPublicationDao().byId(claimId) ?: return
        if (published.visibility != Visibility.PUBLIC.name) return
        val noteId = published.noteEventId?.takeIf { EVENT_ID.matches(it) } ?: return
        if (db.claimDao().byId(claimId)?.claim?.postToNostrFeed == true) return
        enqueue(
            OutboxJobType.PUBLISH_CLAIM,
            claimId,
            buildJsonObject {
                put("visibility", Visibility.PUBLIC.name)
                put("withdrawNoteId", noteId)
            }.toString(),
        )
    }

    /**
     * Queues a vouch for someone else's claim.
     *
     * [role] is §15's `role` tag, and the only value it ever takes is
     * `filmer`: the automatic witness a train's filmer owes a rider the moment
     * they accept a clip offer. It changes nothing about the vouch except that
     * one tag -- it is an ordinary witnessed-in-person vouch and counts for
     * exactly as much as any other -- but "filmed this" is worth saying, and
     * the tag is the only place it is said.
     *
     * **Whether it is wrapped is decided here** (§4), not by the caller. It
     * used to be an argument, and two view models computed it as
     * `claim.visibility == FRIENDS` -- so a claim whose stored tier was
     * anything else, including the PRIVATE that `SkativeClaim.parse` gives an
     * absent or unrecognised `visibility` tag, was vouched for in the clear.
     * See [PublishGate.wrapVouch].
     */
    suspend fun vouch(
        claimAddress: String,
        claimantPubkey: String,
        claimContentHash: String,
        method: VouchMethod,
        clean: Boolean,
        comment: String = "",
        role: String? = null,
    ): String {
        val claim = db.remoteClaimDao().byAddress(claimAddress)
        val wrapped = PublishGate.wrapVouch(claim?.visibility, claim?.contentKeyHex)
        return enqueue(
            OutboxJobType.PUBLISH_VOUCH,
            null,
            buildJsonObject {
                put("address", claimAddress)
                put("claimant", claimantPubkey)
                put("hash", claimContentHash)
                put("method", method.tagValue)
                put("clean", clean)
                put("comment", comment)
                put("wrapped", wrapped)
                role?.let { put("role", it) }
            }.toString(),
        )
    }

    /**
     * Queues the kind 30581 for a spot the rider added or edited (§12).
     *
     * A spot record has no visibility tier to choose: a park is a public place
     * and the record exists so a stranger can find it. The only thing that is
     * held back is the rider's location, which never enters a spot record --
     * the geohash in one is the *park's*, not theirs.
     */
    suspend fun publishSpot(spotId: String): String = enqueue(
        OutboxJobType.PUBLISH_SPOT,
        null,
        buildJsonObject { put("spotId", spotId) }.toString(),
    )

    suspend fun publishSpotFlag(flagId: String): String = enqueue(
        OutboxJobType.PUBLISH_SPOT_FLAG,
        null,
        buildJsonObject { put("flagId", flagId) }.toString(),
    )

    /**
     * Asks the relays to drop the rider's own record for a spot.
     *
     * NIP-09 against the addressable coordinate, so every version of it goes,
     * not just the newest. The rider's local copy of the spot stays: they are
     * withdrawing what they told everyone else, not forgetting the place.
     */
    suspend fun withdrawSpot(spotId: String): String = enqueue(
        OutboxJobType.UNPUBLISH_SPOT,
        null,
        buildJsonObject { put("spotId", spotId) }.toString(),
    )

    /** The same for a flag: a rider who no longer stands behind one can take it back. */
    suspend fun withdrawSpotFlag(flagId: String, eventId: String?): String = enqueue(
        OutboxJobType.UNPUBLISH_SPOT_FLAG,
        null,
        buildJsonObject {
            put("flagId", flagId)
            eventId?.takeIf { EVENT_ID.matches(it) }?.let { put("eventId", it) }
        }.toString(),
    )

    /**
     * Queues the kind 31000 that says this spot is the rider's (§12).
     *
     * Queued rather than published inline for the same reason every other
     * event is: the verification that got here happened over the rider's
     * connection, and the publish should not fail because the relay socket had
     * not finished opening.
     */
    suspend fun publishSpotOwnership(spotId: String, domain: String): String = enqueue(
        OutboxJobType.PUBLISH_SPOT_OWNERSHIP,
        null,
        buildJsonObject {
            put("spotId", spotId)
            put("domain", domain)
        }.toString(),
    )

    /** An owner's answer to a flag. */
    suspend fun publishSpotFlagReply(replyId: String): String = enqueue(
        OutboxJobType.PUBLISH_SPOT_FLAG_REPLY,
        null,
        buildJsonObject { put("replyId", replyId) }.toString(),
    )

    // ---- events (decisions v0.2 section 13) -------------------------------

    /**
     * Queues the NIP-52 event the rider has just announced.
     *
     * No visibility tier, for the same reason a spot record has none: an event
     * nobody can read is not an event. What it never carries is where the
     * *rider* is -- the geohash on it is the spot's.
     */
    suspend fun publishEvent(address: String): String = enqueue(
        OutboxJobType.PUBLISH_EVENT,
        null,
        buildJsonObject { put("address", address) }.toString(),
    )

    /** Whether the rider is coming: kind 31925, one answer per rider per event. */
    suspend fun publishRsvp(address: String): String = enqueue(
        OutboxJobType.PUBLISH_RSVP,
        null,
        buildJsonObject { put("address", address) }.toString(),
    )

    /**
     * Calls an event off.
     *
     * The `a` tag reaches every version of an addressable event rather than
     * only the one whose id happens to be to hand, and the `e` tag goes too
     * when there is one, because a relay may honour one and not the other. As
     * with everything NIP-09, the wording is "asked", not "deleted".
     */
    suspend fun withdrawEvent(address: String, kind: Int, eventId: String?): String = enqueue(
        OutboxJobType.UNPUBLISH_EVENT,
        null,
        buildJsonObject {
            put("address", address)
            put("kind", kind)
            eventId?.takeIf { EVENT_ID.matches(it) }?.let { put("eventId", it) }
        }.toString(),
    )

    /**
     * Takes back an RSVP.
     *
     * By event id rather than by coordinate: a rider's answers to different
     * events share nothing addressable, so the `a` tag that would reach every
     * version of one would name the *event* and not the answer.
     */
    suspend fun withdrawRsvp(address: String, eventId: String): String = enqueue(
        OutboxJobType.UNPUBLISH_RSVP,
        null,
        buildJsonObject {
            put("address", address)
            put("eventId", eventId)
        }.toString(),
    )

    /**
     * Queues a verified owner's "this event is off": kind 31000, `type` =
     * `dev.skative:cancelled` (decisions v0.2 §18i.2).
     *
     * For *somebody else's* listing only -- the crawler's copy of the venue's
     * own session, or a rider's event at the venue's park. A host calling
     * their own event off republishes it with `status` = `cancelled`, which is
     * [publishEvent].
     *
     * [ownerPubkey] is pinned at the moment the owner tapped it, for the
     * reason [publishSponsorAttestation] pins its own: the job is signed later
     * by whatever signer is active then, §5 lets a rider change identity in
     * between, and a cancellation signed by an unrelated key is one no other
     * device would ever believe -- while the venue would be left thinking
     * their jam had been called off.
     *
     * [revoked] is the owner's un-cancel (§35 review): the same `d` tag
     * slot, republished with `status` = `revoked`, which is how NIP-VA takes
     * a statement back -- see [dev.forgesworn.skative.protocol.EventCancellation.revoked].
     */
    suspend fun publishEventCancellation(
        address: String,
        reason: String,
        ownerPubkey: String,
        revoked: Boolean = false,
    ): String = enqueue(
        OutboxJobType.PUBLISH_EVENT_CANCELLATION,
        null,
        buildJsonObject {
            put("address", address)
            put("reason", reason)
            put("owner", ownerPubkey.lowercase())
            put("revoked", revoked)
        }.toString(),
    )

    /**
     * One of §21d's two attestations about a coach.
     *
     * [authorPubkey] is carried for [publishEventCancellation]'s reason: the
     * job may run minutes later under whatever signer is active then, §5 lets
     * a rider change identity in between, and an attestation signed by an
     * unrelated key is one no other device would ever believe -- while the
     * venue would be left thinking they had vouched for their coach.
     */
    suspend fun publishCoachAttestation(
        type: String,
        coachPubkey: String,
        spotId: String,
        note: String,
        authorPubkey: String,
    ): String = enqueue(
        OutboxJobType.PUBLISH_COACH_ATTESTATION,
        null,
        buildJsonObject {
            put("type", type)
            put("coach", coachPubkey.lowercase())
            put("spot", spotId)
            put("note", note)
            put("author", authorPubkey.lowercase())
        }.toString(),
    )

    /** An event's picture, in the clear: a jam is a public thing (§13). */
    suspend fun uploadEventImage(address: String, path: String): String = enqueue(
        OutboxJobType.UPLOAD_EVENT_IMAGE,
        null,
        buildJsonObject {
            put("address", address)
            put("path", path)
        }.toString(),
    )

    suspend fun uploadSpotPhoto(spotId: String, path: String): String = enqueue(
        OutboxJobType.UPLOAD_SPOT_PHOTO,
        null,
        buildJsonObject {
            put("spotId", spotId)
            put("path", path)
        }.toString(),
    )

    // ---- the open feed's own moderation (decisions v0.2 section 14) --------

    /**
     * Queues the NIP-51 replacement that mutes or unmutes somebody.
     *
     * Queued rather than published inline because a mute must take effect on
     * the tap: the local mirror is written by [MuteRepository] immediately, and
     * the round trip to read and rewrite kind 10000 happens whenever there is
     * signal.
     */
    suspend fun publishMute(pubkey: String, muted: Boolean): String = enqueue(
        OutboxJobType.PUBLISH_MUTE,
        null,
        buildJsonObject {
            put("pubkey", pubkey.lowercase())
            put("muted", muted)
        }.toString(),
    )

    /**
     * Queues a report of an item (report abuse v1a, decisions 3, 4, 8).
     *
     * The item is named by its claim address when it has one and by event id
     * otherwise, always with the author. It goes out as a **public NIP-56 kind
     * 1984** only when the item is public (a cached public-feed row, or a
     * remote claim that arrived as a signed public 30580) **and** the reporter
     * is not a dependant. Anything else is a private report, gift-wrapped to
     * the author alone. A report with no item at all (an account report) can
     * only be public, so a dependant cannot make one ([ReportResult.NeedsItem]).
     *
     * One report per reporter per item: a second one **edits** the first row
     * (same report id), and the edit is not subject to the daily limit. A new
     * report past [DAILY_REPORT_LIMIT] in 24 hours from this phone, across every
     * rider on it, is refused with [ReportResult.DailyLimit].
     *
     * The row goes in first, so "Your reports" shows it at once and a
     * withdrawal has something to delete, and the rider's own `reports_seen`
     * row is written with it, so the report hides the item for them at once.
     */
    suspend fun publishReport(
        target: ReportTarget,
        type: dev.forgesworn.skative.protocol.ReportType,
        note: String,
        expectedPreview: ReportPreview? = null,
    ): ReportResult {
        val me = signers.requirePubkey().lowercase()
        val author = target.authorPubkey.lowercase()
        require(PUBKEY.matches(author)) { "a report names a pubkey" }
        require(author != me) { "a rider cannot report themselves" }
        val cut = note.let {
            if (it.codePointCount(0, it.length) <= dev.forgesworn.skative.protocol.PrivateReport.MAX_NOTE) it
            else it.substring(0, it.offsetByCodePoints(0, dev.forgesworn.skative.protocol.PrivateReport.MAX_NOTE))
        }
        return db.withTransaction {
            // This captured audience is also the one used below to queue the report.
            // Reject stale consent before quota, report rows, retractions or outbox writes.
            val item = resolveReportItem(target)
            val isPrivate = isPrivateReport(item)
            val currentPreview = ReportPreview(isPrivate = isPrivate, needsItem = isPrivate && item.key == null)
            if (expectedPreview != null && expectedPreview != currentPreview) {
                return@withTransaction ReportResult.AudienceChanged
            }
            if (currentPreview.needsItem) return@withTransaction ReportResult.NeedsItem
            val existing = if (item.key != null) db.myReportDao().byItem(me, item.key) else db.myReportDao().byAccount(me, author)
            if (existing == null && reportQuota.count(now() - DAY_MS) >= DAILY_REPORT_LIMIT) {
                return@withTransaction ReportResult.DailyLimit(DAILY_REPORT_LIMIT)
            }
            val reportId = existing?.id ?: UUID.randomUUID().toString()
            // Only a new report spends the day's quota, and withdrawing it does not give it back.
            if (existing == null) reportQuota.record(now())
            // An edit is a new rumor or event, so it needs a later second than the one it replaces.
            val at = maxOf(now(), (existing?.createdAt ?: 0L) + 1_000L)
            if (existing != null) retractBeforeEdit(existing, nowPrivate = isPrivate)
            db.myReportDao().upsert(
                MyReportEntity(
                    id = reportId,
                    authorPubkey = me,
                    targetPubkey = author,
                    targetEventId = item.eventId,
                    type = type.tagValue,
                    note = cut,
                    createdAt = at,
                    eventId = null,
                    targetAddress = item.address,
                    skativeType = type.label,
                    isPrivate = isPrivate,
                    secondLookAt = null,
                ),
            )
            db.reportSeenDao().upsert(
                dev.forgesworn.skative.data.db.ReportSeenEntity(
                    id = "$me:$reportId",
                    owner = me,
                    reporterPubkey = me,
                    authorPubkey = author,
                    itemKey = item.key,
                    nipType = type.nipValue,
                    skativeType = type.label,
                    isPrivate = isPrivate,
                    withdrawn = false,
                    note = cut,
                    createdAt = at / 1000,
                    receivedAt = now(),
                ),
            )
            val jobId = if (isPrivate) {
                enqueue(
                    OutboxJobType.PUBLISH_PRIVATE_REPORT,
                    null,
                    privateReportPayload(reportId, author, item.address, item.eventId, type, cut, withdrawn = false, atSeconds = at / 1000),
                )
            } else {
                enqueue(
                    OutboxJobType.PUBLISH_REPORT,
                    null,
                    buildJsonObject {
                        put("reportId", reportId)
                        put("pubkey", author)
                        item.eventId?.let { put("eventId", it) }
                        item.address?.let { put("address", it) }
                        put("type", type.tagValue)
                        put("note", cut)
                        put("at", (at / 1000).toString())
                    }.toString(),
                )
            }
            ReportResult.Queued(reportId = reportId, jobId = jobId, isPrivate = isPrivate, edited = existing != null)
        }
    }

    /**
     * What an edit has to take back: a public report already sent is taken
     * down by a kind 5 (the edit sends a new event), and a private one the
     * edit turns public is withdrawn from the author (a private-to-private
     * edit simply supersedes itself, same `d`).
     */
    private suspend fun retractBeforeEdit(existing: MyReportEntity, nowPrivate: Boolean) {
        if (!existing.isPrivate) {
            existing.eventId?.let { withdrawReport(existing.id, it) }
        } else if (!nowPrivate) {
            publishPrivateReportWithdrawal(existing)
        }
    }

    /** Where a target lands: its address, event id and key, and whether it is a public item. */
    private data class ReportItem(val address: String?, val eventId: String?, val key: String?, val isPublic: Boolean)

    /** Decision 3, in one place: private unless the item is public and the reporter is not a dependant. */
    private suspend fun isPrivateReport(item: ReportItem): Boolean = reporterIsDependant() || !item.isPublic

    /**
     * What [publishReport] would do with a report about [target], without doing
     * it, so the report sheet can say "Only <author> is told" or "Reports are
     * public and signed by you" before the rider taps Report.
     */
    suspend fun previewReport(target: ReportTarget): ReportPreview {
        val item = resolveReportItem(target)
        val isPrivate = isPrivateReport(item)
        return ReportPreview(isPrivate = isPrivate, needsItem = isPrivate && item.key == null)
    }

    private suspend fun resolveReportItem(target: ReportTarget): ReportItem {
        val author = target.authorPubkey.lowercase()
        // An address whose pubkey is not the author's names someone else's item: treated as absent.
        val address = target.address?.let { SkativeClaim.normaliseAddress(it) }
            ?.takeIf { SkativeClaim.parseAddress(it)?.second.equals(author, ignoreCase = true) }
        val eventId = target.eventId?.takeIf { EVENT_ID.matches(it) }?.lowercase()
        if (address == null && eventId == null) return ReportItem(null, null, null, isPublic = true)
        // A public-feed row proves the item public only if the author is the one the report names: a stranger's
        // NIP-71 can carry any address, and a row by someone else says nothing about the author's own item.
        val feed = (address?.let { db.publicFeedDao().byClaimAddress(it, author) } ?: eventId?.let { db.publicFeedDao().byId(it) })
            ?.takeIf { it.authorPubkey.equals(author, ignoreCase = true) }
        val remote = address?.let { db.remoteClaimDao().byAddress(it) }
        val resolvedAddress = address ?: feed?.claimAddress?.let { SkativeClaim.normaliseAddress(it) }
            ?.takeIf { SkativeClaim.parseAddress(it)?.second.equals(author, ignoreCase = true) }
        val publicRemote = remote?.takeIf { it.arrivedPublic }
        val publicPart = address?.let { db.remotePartDao().byAddress(it) }
            ?.takeIf { it.arrivedPublic && it.authorPubkey.equals(author, ignoreCase = true) }
        val resolvedEvent = eventId ?: feed?.id ?: publicRemote?.eventId?.takeIf { EVENT_ID.matches(it) }
            ?: publicPart?.eventId?.takeIf { EVENT_ID.matches(it) }
        return ReportItem(
            address = resolvedAddress,
            eventId = resolvedEvent,
            key = resolvedAddress ?: resolvedEvent,
            isPublic = feed != null || publicRemote != null || publicPart != null,
        )
    }

    private fun privateReportPayload(
        reportId: String,
        to: String,
        address: String?,
        eventId: String?,
        type: dev.forgesworn.skative.protocol.ReportType,
        note: String,
        withdrawn: Boolean,
        atSeconds: Long,
    ): String = buildJsonObject {
        put("reportId", reportId)
        put("to", to)
        // Exactly one names the item on the wire: the address if there is one.
        if (address != null) put("address", address) else eventId?.let { put("eventId", it) }
        put("type", type.tagValue)
        put("note", note)
        put("withdrawn", withdrawn.toString())
        put("at", atSeconds.toString())
    }.toString()

    /**
     * Queues the withdrawal of a private report: the same `d` with status
     * `withdrawn`, gift-wrapped to the author again (not a kind 5). Works from
     * the row alone, which may already be deleted.
     */
    suspend fun publishPrivateReportWithdrawal(row: MyReportEntity): String = enqueue(
        OutboxJobType.PUBLISH_PRIVATE_REPORT,
        null,
        privateReportPayload(
            reportId = row.id,
            to = row.targetPubkey,
            address = row.targetAddress,
            eventId = row.targetEventId,
            type = dev.forgesworn.skative.protocol.ReportType.fromTag(row.type) ?: dev.forgesworn.skative.protocol.ReportType.OTHER,
            note = "",
            withdrawn = true,
            atSeconds = maxOf(now() / 1000, row.createdAt / 1000 + 1),
        ),
    )

    /** Asks the relays to drop a report that was sent: a kind 5 naming [eventId]. */
    suspend fun withdrawReport(reportId: String, eventId: String): String = enqueue(
        OutboxJobType.UNPUBLISH_REPORT,
        null,
        buildJsonObject {
            put("reportId", reportId)
            put("eventId", eventId)
        }.toString(),
    )

    /**
     * Queues "Ask for a second look": the kind 30595 rumor, gift-wrapped to the
     * reporter alone. [reportId] is the reporter's report id when known (a
     * private report's `d`), else the item key; [itemKey] is the item's address
     * or event id. Everything travels in the payload, with the time chosen now,
     * so a retry is the same rumor.
     */
    suspend fun publishSecondLook(reporterPubkey: String, reportId: String, itemKey: String, message: String): String = enqueue(
        OutboxJobType.PUBLISH_SECOND_LOOK,
        null,
        buildJsonObject {
            put("to", reporterPubkey.lowercase())
            put("id", reportId)
            if (ReportItems.isAddress(itemKey)) put("address", itemKey) else put("eventId", itemKey)
            put("message", message)
            put("at", (now() / 1000).toString())
        }.toString(),
    )

    // ---- trains (decisions v0.2 section 15) -------------------------------

    /**
     * Queues the clip offer for one friend's segment of a train.
     *
     * The offer id is minted by the caller and written on the segment in the
     * same breath, rather than here: the segment has to be able to say "an
     * offer with this id is on its way" the moment the rider taps Save, or a
     * Retry a second later would cut and encrypt the same segment twice.
     *
     * The label and the date ride in the payload because they are the two
     * things this class cannot work out for itself -- rendering a label needs
     * the catalogue, and the date is the source video's capture time, which
     * lives on the import screen.
     */
    suspend fun offerClip(
        segmentId: String,
        offerId: String,
        riderPubkey: String,
        label: String,
        performed: String?,
    ): String = enqueue(
        OutboxJobType.OFFER_CLIP,
        // The segment id, not a claim id: see OutboxEntity.claimId. The train
        // view reads this job's progress and failures off exactly this column.
        segmentId,
        buildJsonObject {
            put("segmentId", segmentId)
            put("offerId", offerId)
            put("rider", riderPubkey.lowercase())
            put("label", label)
            performed?.let { put("performed", it) }
        }.toString(),
    )

    /**
     * Queues the rider's answer to a clip offer they took (§15).
     *
     * The hash is worked out when the job runs, from the offer row and the
     * claim it became, so a queue that waits overnight for signal still sends
     * the hash of what the rider actually has.
     */
    suspend fun acceptOffer(offerId: String, claimId: String, filmerPubkey: String): String = enqueue(
        OutboxJobType.PUBLISH_OFFER_ACCEPTED,
        claimId,
        buildJsonObject {
            put("offerId", offerId)
            put("claimId", claimId)
            put("filmer", filmerPubkey.lowercase())
        }.toString(),
    )

    /**
     * [tapped] is the tier the rider just chose, or null for a delete: a
     * PUBLISH_TRAIN running at the tap that puts out anything else is taken
     * back by this withdrawal too ([TrainUnpublishPlan.settle]).
     */
    private suspend fun trainUnpublishPayload(
        trainId: String,
        row: dev.forgesworn.skative.data.db.TrainEntity?,
        tapped: Visibility?,
    ): String {
        // Older Friends rows did not record the rumor kind. Recover it from the same media mapping.
        val clip = row?.clipId?.let { db.clipDao().byId(it)?.toDomain() }
        val source = clip?.sourceVideoId?.let { db.sourceVideoDao().byId(it)?.toDomain() }
        val kind = if (row != null && clip != null) trainVideo(
            train = row.toDomain(), title = TrainTitle.FALLBACK, clip = clip, source = source,
            videoUrl = row.blobUrl.orEmpty(), blobSha256 = row.blobHash, imageUrl = row.stickerUrl,
            participants = emptyList(),
        ).kind else row?.videoKind
        val jobs = trainPublishJobs(trainId)
        return TrainUnpublishPlan.payload(
            trainId = trainId,
            train = row,
            withdrawalKind = kind,
            offerBlobs = offerBlobs(trainId),
            friendsTried = friendsTrainTried(jobs),
            inFlight = trainRunningTier(jobs)?.takeIf { it != tapped },
        )
    }

    /** This rider's waiting, running and failed PUBLISH_TRAIN jobs for [trainId]. */
    private suspend fun trainPublishJobs(trainId: String): List<OutboxJob> {
        val owner = signers.activePubkey.value?.lowercase() ?: return emptyList()
        return db.outboxDao().ofType(
            OutboxJobType.PUBLISH_TRAIN.name,
            owner,
            listOf(OutboxState.PENDING.name, OutboxState.RUNNING.name, OutboxState.FAILED.name),
        ).map { it.toJob() }.filter { TrainUnpublishPlan.trainId(it.payload) == trainId }
    }

    /** Whether a Friends publish of the train is running or has spent an attempt (review W P2-4). */
    private fun friendsTrainTried(jobs: List<OutboxJob>): Boolean = jobs.any {
        UnpublishPlan.publishTier(it.payload) == Visibility.FRIENDS &&
            (it.state == OutboxState.RUNNING || it.attempts > 0)
    }

    /** The tier a running PUBLISH_TRAIN is putting out, from its own payload; [runningTier] for a train. */
    private fun trainRunningTier(jobs: List<OutboxJob>): Visibility? {
        val tiers = jobs.filter { it.state == OutboxState.RUNNING }.mapNotNull { UnpublishPlan.publishTier(it.payload) }
        return if (Visibility.PUBLIC in tiers) Visibility.PUBLIC else tiers.firstOrNull()
    }

    /** The blob hashes the train's segments offered (§42), lower case. */
    private suspend fun offerBlobs(trainId: String): Set<String> =
        db.trainDao().byId(trainId)?.segments.orEmpty().mapNotNull { it.offerBlobHash?.lowercase() }.toSet()

    suspend fun deleteTrain(trainId: String): String? = db.withTransaction {
        val train = db.trainDao().byId(trainId)?.train ?: return@withTransaction null
        val payload = trainUnpublishPayload(trainId, train, tapped = null)
        val needsWithdrawal = train.contentKeyHex != null || train.videoEventId != null || train.blobHash != null
        if (needsWithdrawal) requireLoggedIn()
        // Capture the outbox job before the cascade drops the rows.
        val job = if (needsWithdrawal) enqueue(OutboxJobType.UNPUBLISH_TRAIN, null, payload) else null
        // A publish still waiting for this train goes with it, rather than
        // failing five times on a train that is not there (review A P3-4). A
        // running one finds the row gone before it sends anything, or takes
        // back what it just sent.
        signers.activePubkey.value?.lowercase()?.let { owner ->
            db.outboxDao().ofType(
                OutboxJobType.PUBLISH_TRAIN.name,
                owner,
                listOf(OutboxState.PENDING.name, OutboxState.FAILED.name),
            ).filter { TrainUnpublishPlan.trainId(it.payload) == trainId }
                .forEach { db.outboxDao().delete(it.id) }
        }
        dev.forgesworn.skative.data.TrainsRepository(db).delete(trainId)
        job
    }

    /**
     * Queues the share of a whole train at [visibility] (§15).
     *
     * The riders are worked out when the job runs rather than now: an
     * acceptance can arrive between the tap and the upload, and the `p` tags
     * must name who has actually agreed by the time the event is signed.
     *
     * **The tier is written on the tap**, and narrowing withdraws what the
     * wider audience was given first, exactly as [share] does for a claim.
     * Neither used to happen: Private on a published train answered "Kept to
     * this phone." and left the video on every relay, the clip on Blossom in
     * the clear, and the train view still saying Public. Returns null when
     * there is genuinely nothing to queue -- a train going Private that was
     * never published.
     */
    suspend fun publishTrain(trainId: String, visibility: Visibility): String? {
        // §4, the same as [share]: a train is several people's riding, and a
        // managed identity publishing one in the clear is the last thing the
        // rule is meant to allow.
        requirePublicAllowed(visibility)
        requireLoggedIn()
        return db.withTransaction {
            val train = db.trainDao().byId(trainId)?.train
            // Read before the tier moves: whether the key is an offer's that no
            // Friends publish has used (review W P2-4).
            val offers = offerBlobs(trainId)
            val jobs = trainPublishJobs(trainId)
            val tried = friendsTrainTried(jobs)
            db.trainDao().setVisibility(trainId, visibility.name)
            // Friends -> Public withdraws the Friends copy too (review A P2-2):
            // the Public publish overwrites the blob and key that name it, and
            // a later Delete would then reach no friend at all.
            val withdrawal = if (
                TrainUnpublishPlan.needsWithdrawal(train, visibility, offers, tried) ||
                TrainUnpublishPlan.leavesFriends(train, visibility, offers, tried) ||
                trainRunningTier(jobs)?.let { it != visibility } == true
            ) {
                enqueue(OutboxJobType.UNPUBLISH_TRAIN, null, trainUnpublishPayload(trainId, train, visibility))
            } else {
                null
            }
            if (visibility == Visibility.PRIVATE) return@withTransaction withdrawal
            enqueue(
                OutboxJobType.PUBLISH_TRAIN,
                null,
                buildJsonObject {
                    put("trainId", trainId)
                    put("visibility", visibility.name)
                }.toString(),
            )
        }
    }

    // ---- the game of SKATE by post (decisions v0.2 §19) -------------------

    /**
     * Queues the challenge that opens a game (§19).
     *
     * The terms are read when the job runs rather than carried in the payload:
     * a challenge that waits overnight for signal goes out saying what the
     * games table says, and there is only ever one copy of it.
     */
    suspend fun publishGame(gameId: String): String = enqueue(
        OutboxJobType.PUBLISH_GAME,
        null,
        buildJsonObject { put("gameId", gameId) }.toString(),
    )

    /**
     * Queues one move: the rider's own claim, to the opponent alone (§19).
     *
     * The claim id is the job's `claimId` as well as a payload field, so the
     * clip sheet's progress line and its Retry button work on a move exactly
     * as they do on any other share.
     */
    suspend fun publishGameMove(gameId: String, claimId: String, moveIndex: Int): String = enqueue(
        OutboxJobType.PUBLISH_GAME_MOVE,
        claimId,
        buildJsonObject {
            put("gameId", gameId)
            put("claimId", claimId)
            put("move", moveIndex.toString())
        }.toString(),
    )

    /** Queues the rider's bag snapshot for a both-bags game, to the challenger alone (§19a). */
    suspend fun publishGameBag(gameId: String): String =
        enqueue(OutboxJobType.PUBLISH_GAME_BAG, null, GameBags.jobPayload(gameId))

    /** Queues "show me another angle" on one move of a game (§19). */
    suspend fun publishAngleRequest(gameId: String, moveIndex: Int, note: String): String = enqueue(
        OutboxJobType.PUBLISH_ANGLE_REQUEST,
        null,
        buildJsonObject {
            put("gameId", gameId)
            put("move", moveIndex.toString())
            put("note", note)
        }.toString(),
    )

    // ---- friends suggesting tricks (§36b) ----------------------------------

    /**
     * Queues a suggestion to a friend. The row in `trick_suggestions` is the
     * source: it is read when the job runs, so there is one copy of it.
     */
    suspend fun publishTrickSuggestion(suggestionId: String): String = enqueue(
        OutboxJobType.PUBLISH_TRICK_SUGGESTION,
        null,
        buildJsonObject { put("suggestionId", suggestionId) }.toString(),
    )

    /**
     * Queues "I landed it" to the friend who suggested the trick.
     *
     * Everything travels in the payload, with a fresh id and the time chosen
     * now: a retry after the row has changed must send the same rumor.
     */
    suspend fun publishSuggestionLanded(
        landedId: String,
        suggestionId: String,
        suggesterPubkey: String,
        sport: String,
        createdAt: Long,
        expectedOwner: String? = null,
    ): String = enqueue(
        OutboxJobType.PUBLISH_SUGGESTION_LANDED,
        null,
        buildJsonObject {
            put("landedId", landedId)
            put("suggestionId", suggestionId)
            put("to", suggesterPubkey)
            put("sport", sport)
            put("at", createdAt.toString())
        }.toString(),
        expectedOwner,
    )

    // ---- saved YouTube tutorial links (§32, §35 session 11) ------------------

    /**
     * Queues a saved link to the rider's Kin and Kith ([withdraw] false), or
     * its withdrawal ([withdraw] true). The `tutorial_links` row is read when a
     * share runs; a withdrawal works from [rowId] and [at] alone, because the
     * row may already be gone. [at] is the withdrawal rumor's time, in seconds:
     * strictly later than the share it takes back, which is what lets a friend
     * who gets the two in the wrong order tell which is which. Without it, now.
     */
    suspend fun publishTutorialLink(
        rowId: String,
        withdraw: Boolean,
        at: Long? = null,
        expectedOwner: String? = null,
    ): String = enqueue(
        OutboxJobType.PUBLISH_TUTORIAL_LINK,
        null,
        buildJsonObject {
            put("rowId", rowId)
            put("withdraw", withdraw.toString())
            if (at != null) put("at", at.toString())
        }.toString(),
        expectedOwner,
    )

    // ---- uploaded tutorial videos (§29a, §35 session 14) ----------------------

    /**
     * Queues an uploaded tutorial to the rider's Kin ([withdraw] false), or its
     * withdrawal and the deletion of its blob ([withdraw] true).
     * The `tutorial_videos` row is read when a share runs. A withdrawal works
     * from the payload, because a deleted row is gone by then: [at] is the
     * withdrawal rumor's time (strictly later than the share it takes back, as
     * for [publishTutorialLink]), [blobHash] the blob to delete and [server]
     * the server it was uploaded to. The job's `claimId` is [rowId], the
     * id space [OutboxEntity.claimId] already shares between claims and train
     * segments: the tutorial's screen watches it for progress and failures.
     */
    suspend fun publishTutorialVideo(
        rowId: String,
        withdraw: Boolean,
        at: Long? = null,
        blobHash: String? = null,
        server: String? = null,
        expectedOwner: String? = null,
    ): String = enqueue(
        OutboxJobType.PUBLISH_TUTORIAL_VIDEO,
        rowId,
        buildJsonObject {
            put("rowId", rowId)
            put("withdraw", withdraw.toString())
            if (at != null) put("at", at.toString())
            if (blobHash != null) put("blobHash", blobHash)
            if (server != null) put("server", server)
        }.toString(),
        expectedOwner,
    )

    /**
     * Queues the delete of blob [blobHash] at [server], one that tutorial
     * [rowId] stops naming because a share gave up on it: its server gave no
     * answer through the share's every attempt, so the video went up afresh.
     * It may still be up, under a key the Kin hold, so it is deleted, retried
     * as any job is, rather than forgotten. It sends nothing.
     */
    private suspend fun queueTutorialBlobDelete(rowId: String, blobHash: String, server: String, expectedOwner: String): String =
        enqueue(
            OutboxJobType.PUBLISH_TUTORIAL_VIDEO,
            rowId,
            buildJsonObject {
                put("rowId", rowId)
                put(DELETE_ONLY, "true")
                put("blobHash", blobHash)
                put("server", server)
            }.toString(),
            expectedOwner,
        )

    /**
     * Queues "it worked for me" on [authorPubkey]'s tutorial [tutorialId], or
     * taking it back ([withdraw]). [at] is the rumor's time: a later mark or
     * un-mark replaces an earlier one at the author's end. The payload names
     * the tutorial's address too, which is what keeps one rider's marks on
     * one tutorial in order if the queue reorders them.
     */
    suspend fun publishTutorialWorked(
        authorPubkey: String,
        tutorialId: String,
        withdraw: Boolean,
        at: Long,
        expectedOwner: String? = null,
    ): String = enqueue(
        OutboxJobType.PUBLISH_TUTORIAL_WORKED,
        null,
        buildJsonObject {
            put("tutorialId", tutorialId)
            put("fromPubkey", authorPubkey.lowercase())
            put("address", TutorialWorked.address(authorPubkey, tutorialId))
            put("withdraw", withdraw.toString())
            put("at", at.toString())
        }.toString(),
        expectedOwner,
    )

    /**
     * Queues "delete this game" (§40, §35 session 3): the "left the game"
     * forfeit -- when [opponentPubkey] is non-null, meaning the game was
     * still running -- and the BUD-02 delete of the rider's own move-video
     * blobs. Everything is captured now: [GamesRepository.delete] removes
     * the game's rows in the same breath this is queued.
     */
    suspend fun deleteGame(
        gameId: String,
        opponentPubkey: String?,
        blobs: List<UnpublishPlan.BlobTarget>,
    ): String = enqueue(
        OutboxJobType.DELETE_GAME,
        null,
        buildJsonObject {
            put("gameId", gameId)
            opponentPubkey?.let { put("opponent", it) }
            put(
                "blobs",
                buildJsonArray {
                    blobs.forEach { target ->
                        addJsonObject {
                            put("hash", target.hash)
                            target.server?.let { put("server", it) }
                        }
                    }
                },
            )
        }.toString(),
    )

    // ---- brands and sponsorship (decisions v0.2 §17) ----------------------

    /**
     * Queues the gift-wrapped kind 30586 that asks a brand to say the rider
     * rides for them (§17).
     *
     * Wrapped, and to exactly one person: the brand's verified owner. Asking
     * is a private question, and one asked in public that goes unanswered is
     * a public refusal.
     */
    suspend fun requestSponsorship(
        requestId: String,
        brandId: String,
        brandOwnerPubkey: String,
        note: String,
    ): String = enqueue(
        OutboxJobType.PUBLISH_SPONSOR_REQUEST,
        null,
        buildJsonObject {
            put("requestId", requestId)
            put("brandId", brandId)
            put("owner", brandOwnerPubkey.lowercase())
            put("note", note)
        }.toString(),
    )

    /**
     * Queues the rider's own kind 31000 "I ride for X" (§17).
     *
     * Published so *other* clients can look for the matching proof, and for
     * no other reason: Skative does not take it as an input to
     * [dev.forgesworn.skative.protocol.SponsorshipResolver] and will not show
     * it, on this rider's phone or on anybody else's.
     */
    suspend fun publishRidesFor(brandId: String, note: String = ""): String = enqueue(
        OutboxJobType.PUBLISH_RIDES_FOR,
        null,
        buildJsonObject {
            put("brandId", brandId)
            put("note", note)
        }.toString(),
    )

    /**
     * Queues a brand owner's kind 31000 saying a rider rides for them (§17).
     *
     * [revoked] republishes the same slot with `status` = `revoked`, which is
     * how NIP-VA takes a statement back -- the `d` tag is the same, so the
     * revocation replaces what it revokes rather than sitting beside it.
     */
    suspend fun publishSponsorAttestation(
        brandId: String,
        riderPubkey: String,
        level: String?,
        /**
         * The brand owner this is being published *as*, pinned at the moment
         * the owner said yes.
         *
         * The job is signed later by whatever signer is active then, and §5
         * lets a rider change identity in between. Without this, an approval
         * made as a brand's owner could go out signed by an unrelated key --
         * an event naming a stranger as somebody's team rider that no other
         * device would ever resolve, and that the owner would be left waiting
         * on with nothing to show for it.
         */
        ownerPubkey: String,
        since: String? = null,
        revoked: Boolean = false,
    ): String = enqueue(
        OutboxJobType.PUBLISH_SPONSOR_ATTESTATION,
        null,
        buildJsonObject {
            put("brandId", brandId)
            put("rider", riderPubkey.lowercase())
            put("owner", ownerPubkey.lowercase())
            level?.let { put("level", it) }
            since?.let { put("since", it) }
            put("revoked", revoked)
        }.toString(),
    )

    /**
     * Throws [dev.forgesworn.skative.identity.NotLoggedIn] when nobody is
     * logged in.
     *
     * For a caller that writes something locally and then queues: asked
     * first, so a logged-out tap changes nothing rather than half of it.
     * [enqueue] throws the same, but by then the local half is done.
     */
    fun requireLoggedIn() {
        signers.requirePubkey()
    }

    /**
     * Queues one job as the rider logged in now.
     *
     * Throws [dev.forgesworn.skative.identity.NotLoggedIn] when nobody is:
     * a job nobody queued could only ever go out as whoever logs in next.
     */
    private suspend fun enqueue(type: OutboxJobType, claimId: String?, payload: String, expectedOwner: String? = null): String {
        val id = UUID.randomUUID().toString()
        val pubkey = signers.requirePubkey().lowercase()
        if (expectedOwner != null && pubkey != expectedOwner.lowercase()) throw NotLoggedIn()
        db.outboxDao().upsert(
            OutboxEntity(
                id = id,
                type = type.name,
                claimId = claimId,
                payload = payload,
                state = OutboxState.PENDING.name,
                attempts = 0,
                lastError = null,
                progress = 0,
                createdAt = now(),
                updatedAt = now(),
                pubkey = pubkey,
            ),
        )
        return id
    }

    /**
     * Queue only the fields the rider edited. The latest whole profile is read before signing.
     *
     * Kind 0 is replaceable, so a newer edit supersedes every older one not
     * yet sent -- waiting, part way through a run, or FAILED and waiting for
     * Retry: their fields are folded in underneath this edit's, oldest first
     * by the queue's own insertion order (this edit wins where both set a
     * field; a null, which removes the field, is kept), and the older jobs
     * are dropped. So at most one profile job per rider is ever unfinished,
     * and no older edit can go out after a newer one, whatever the clock does.
     */
    suspend fun publishProfile(content: String, expectedOwner: String = signers.requirePubkey()): String {
        val edit = json.parseToJsonElement(content) as? JsonObject ?: throw IOException("bad profile edit")
        val owner = signers.requirePubkey().lowercase()
        if (owner != expectedOwner.lowercase()) throw NotLoggedIn()
        return db.withTransaction {
            val older = db.outboxDao().ofType(OutboxJobType.PUBLISH_PROFILE.name, owner, UNFINISHED_STATES)
            val folded = older.fold(emptyMap<String, kotlinx.serialization.json.JsonElement>()) { acc, job ->
                acc + (profileChangesOf(job.toJob()) ?: JsonObject(emptyMap()))
            }
            val changes = JsonObject(folded + edit)
            val id = enqueue(OutboxJobType.PUBLISH_PROFILE, null,
                buildJsonObject { put("changes", changes) }.toString(), expectedOwner)
            older.forEach { db.outboxDao().delete(it.id) }
            id
        }
    }

    /** The line a waiting profile edit shows: what it is waiting for, so the rider can fix it. */
    internal fun profileWaitReason(clockBehind: Boolean, waitingOn: List<String>): String = when {
        clockBehind -> "Waiting for your phone's clock"
        waitingOn.isNotEmpty() -> "Waiting to check your existing profile on " +
            waitingOn.joinToString(", ") { url -> runCatching { java.net.URI(url).host }.getOrNull() ?: url }
        else -> "Waiting for a relay to answer"
    }

    /** The fields a profile job edits, from either payload shape; null when it carries none. */
    private fun profileChangesOf(job: OutboxJob): JsonObject? {
        val payload = runCatching { json.parseToJsonElement(job.payload) as? JsonObject }.getOrNull() ?: return null
        return payload["changes"] as? JsonObject
            ?: payload["content"]?.jsonPrimitive?.content?.let {
                val legacy = runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() ?: return null
                // Previous debug builds stored a copied whole profile for a name/address edit.
                JsonObject(legacy.filterKeys { field -> field in setOf("name", "display_name", "nip05") })
            }
    }

    suspend fun publishSkateHandle(handle: String, expectedOwner: String = signers.requirePubkey()): String =
        publishProfile(dev.forgesworn.skative.identity.skateHandleChanges(handle).toString(), expectedOwner)

    // ---- running ---------------------------------------------------------

    /** The [OutboxProcessor] runner. One job, start to finish, or an exception. */
    suspend fun run(job: OutboxJob, progress: suspend (Int) -> Unit) {
        when (job.type) {
            OutboxJobType.PUBLISH_PART, OutboxJobType.UNPUBLISH_PART ->
                requireNotNull(partPublisher()) { "Part publisher is unavailable" }.run(job, progress)
            OutboxJobType.PUBLISH_CLAIM -> publishClaim(job, progress)
            OutboxJobType.UNPUBLISH_CLAIM -> unpublishClaim(job)
            OutboxJobType.PUBLISH_VOUCH -> publishVouch(job)
            OutboxJobType.PUBLISH_SPOT -> publishSpotRecord(spotIdOf(job))
            OutboxJobType.PUBLISH_SPOT_FLAG -> publishSpotFlagEvent(job)
            OutboxJobType.UPLOAD_SPOT_PHOTO -> uploadSpotPhotoBlob(job, progress)
            OutboxJobType.UNPUBLISH_SPOT -> withdrawSpotRecord(spotIdOf(job))
            OutboxJobType.UNPUBLISH_SPOT_FLAG -> withdrawSpotFlagEvent(job)
            OutboxJobType.PUBLISH_SPOT_OWNERSHIP -> publishSpotOwnershipEvent(job)
            OutboxJobType.PUBLISH_SPOT_FLAG_REPLY -> publishSpotFlagReplyEvent(job)
            OutboxJobType.PUBLISH_EVENT -> publishCalendarEvent(addressOf(job))
            OutboxJobType.PUBLISH_RSVP -> publishRsvpEvent(addressOf(job))
            OutboxJobType.UNPUBLISH_EVENT -> withdrawCalendarEvent(job)
            OutboxJobType.UNPUBLISH_RSVP -> withdrawRsvpEvent(job)
            OutboxJobType.UPLOAD_EVENT_IMAGE -> uploadEventImageBlob(job, progress)
            OutboxJobType.PUBLISH_MUTE -> publishMuteList(job)
            OutboxJobType.PUBLISH_REPORT -> publishReportEvent(job)
            OutboxJobType.UNPUBLISH_REPORT -> withdrawReportEvent(job)
            OutboxJobType.PUBLISH_PRIVATE_REPORT -> publishPrivateReportRumor(job)
            OutboxJobType.PUBLISH_SECOND_LOOK -> publishSecondLookRumor(job)
            OutboxJobType.OFFER_CLIP -> publishClipOffer(job, progress)
            OutboxJobType.PUBLISH_TRAIN -> publishTrainClip(job, progress)
            OutboxJobType.UNPUBLISH_TRAIN -> unpublishTrain(job)
            OutboxJobType.PUBLISH_OFFER_ACCEPTED -> publishOfferAccepted(job)
            OutboxJobType.PUBLISH_SPONSOR_REQUEST -> publishSponsorRequest(job)
            OutboxJobType.PUBLISH_RIDES_FOR -> publishRidesForClaim(job)
            OutboxJobType.PUBLISH_SPONSOR_ATTESTATION -> publishSponsorAttestationEvent(job)
            OutboxJobType.PUBLISH_EVENT_CANCELLATION -> publishEventCancellationEvent(job)
            OutboxJobType.PUBLISH_COACH_ATTESTATION -> publishCoachAttestationEvent(job)
            OutboxJobType.PUBLISH_GAME -> publishGameChallenge(job)
            OutboxJobType.PUBLISH_GAME_MOVE -> publishGameMoveClaim(job, progress)
            OutboxJobType.PUBLISH_ANGLE_REQUEST -> publishAngleRequestRumor(job)
            OutboxJobType.PUBLISH_GAME_BAG -> publishGameBagRumor(job)
            OutboxJobType.PUBLISH_TRICK_SUGGESTION -> publishTrickSuggestionRumor(job)
            OutboxJobType.PUBLISH_SUGGESTION_LANDED -> publishSuggestionLandedRumor(job)
            OutboxJobType.PUBLISH_TUTORIAL_LINK -> publishTutorialLinkRumor(job)
            OutboxJobType.PUBLISH_TUTORIAL_VIDEO -> publishTutorialVideoJob(job, progress)
            OutboxJobType.PUBLISH_TUTORIAL_WORKED -> publishTutorialWorkedRumor(job)
            OutboxJobType.DELETE_GAME -> deleteGameJob(job)
            OutboxJobType.PUBLISH_PROFILE -> publishProfileEvent(job)
            // The processor never runs one; a direct call is refused rather than guessed at.
            OutboxJobType.UNKNOWN -> throw IOException("this version of Skative does not know that job")
        }
    }

    // ---- trains (decisions v0.2 section 15) -------------------------------

    /**
     * Encrypts one segment of a train, uploads it, and gift-wraps the offer to
     * the rider it is of.
     *
     * The tier is not a choice here. A clip of somebody else is theirs before
     * it is anybody's, so an offer is encrypted with a fresh content key and
     * delivered to exactly one person -- the Friends-tier machinery, with an
     * audience of one. The sticker is encrypted with the same key rather than
     * uploaded in the clear, because a sticker is a frame of the clip: shipping
     * it plainly would publish the rider's face at a spot on a date to anyone
     * who reads the blob store, which is precisely what the encryption is for.
     *
     * The segment row is written only once a relay has taken the wrap. A job
     * that fails is retried by the outbox with the same offer id, so a second
     * attempt replaces the first rather than sending the rider two of them.
     */
    private suspend fun publishClipOffer(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad offer job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val segmentId = field("segmentId") ?: throw IOException("that job names no segment")
        val offerId = field("offerId") ?: throw IOException("that job names no offer")
        val rider = field("rider")?.takeIf { EVENT_ID.matches(it) }
            ?: throw IOException("that job names no rider")

        val segment = db.trainSegmentDao().byId(segmentId)?.toDomain() ?: return
        val train = db.trainDao().byId(segment.trainId)?.train?.toDomain()
            ?: throw IOException("that train is gone")
        // §42: the whole train, whenever there is a whole-train clip to send.
        // A train whose clip was never cut falls back to the segment alone,
        // which is what every offer was before -- the rider still gets it.
        // And only when the segment is inside that clip at all: one cut
        // outside it has no range in the train to name, and would fail this
        // job on every retry for ever. It goes as its own segment instead.
        val trainClip = train.clipId?.let { db.clipDao().byId(it) }
            ?.takeIf { File(it.filePath).exists() }
            ?.toDomain()
            ?.takeIf { TrainOffers.rangeInClip(segment, it.trimStartMs, it.durationMs) != null }
        if (trainClip != null) {
            publishWholeTrainOffer(segment, trainClip, offerId, rider, field("label"), field("performed"), progress)
            return
        }
        val clipId = segment.clipId ?: throw IOException("that segment has not been trimmed yet")
        val clipFile = db.clipDao().byId(clipId)?.let { File(it.filePath) }
            ?: throw IOException("that segment's clip is gone")
        if (!clipFile.exists()) throw IOException("that segment's clip file is missing")
        val stickerFile = media.stickerFile(clipId).takeIf { it.exists() }

        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()
        val clipSha256 = db.clipDao().byId(clipId)?.sha256

        // A retry must not re-encrypt. The encryption draws a fresh nonce
        // every time, so a second attempt at the same segment produces a
        // different sha256 -- another encrypted copy of a friend's riding left
        // on a public blob store, uploaded again over exactly the signal that
        // failed a moment ago. The stored blob is reused unless the filmer has
        // re-trimmed the clip since, which moves its own hash.
        val reuse = clipSha256?.let {
            PublishGate.reusableBlob(
                contentKeyHex = segment.offerContentKeyHex,
                blobSha256 = segment.offerBlobHash,
                blobUrl = segment.offerBlobUrl,
                stickerUrl = segment.offerStickerUrl,
                publishedClipSha256 = segment.offerClipSha256,
                clipSha256 = it,
            )
        }
        val key = reuse?.let { keyBytes(it.contentKeyHex) } ?: ClipCrypto.randomKey()

        progress(5)
        val clipBlobHash: String
        val clipBlobUrl: String
        val stickerUrl: String?
        val stickerHash: String?
        if (reuse != null) {
            clipBlobHash = reuse.blobSha256
            clipBlobUrl = reuse.blobUrl
            stickerUrl = reuse.stickerUrl
            stickerHash = segment.offerStickerHash
            progress(75)
        } else {
            val encryptedClip = encryptToCache(clipFile, key, "$offerId-clip.skcl")
            progress(15)
            val clipBlob = blossom.upload(encryptedClip, "video/mp4", signer, server, "Offer an encrypted Skative clip")
            runCatching { encryptedClip.delete() }
            progress(60)
            val stickerBlob = stickerFile?.let { sticker ->
                val encrypted = encryptToCache(sticker, key, "$offerId-sticker.skcl")
                blossom.upload(encrypted, "image/jpeg", signer, server, "Offer an encrypted Skative sticker")
                    .also { runCatching { encrypted.delete() } }
            }
            clipBlobHash = clipBlob.sha256
            clipBlobUrl = clipBlob.url
            stickerUrl = stickerBlob?.url
            stickerHash = stickerBlob?.sha256
            // Written before the wrap goes out, which is the whole point: the
            // attempt that fails at the relay is the one whose upload must not
            // be repeated.
            db.trainSegmentDao().upsert(
                segment.copy(
                    offerBlobUrl = clipBlobUrl,
                    offerBlobHash = clipBlobHash,
                    offerStickerUrl = stickerUrl,
                    offerStickerHash = stickerHash,
                    offerContentKeyHex = keyHex(key),
                    offerClipSha256 = clipSha256,
                ).toEntity(),
            )
            progress(75)
        }

        val offer = ClipOffer(
            id = offerId,
            sport = train.sport.id,
            trick = segment.trickId,
            context = segment.contextId.takeIf { it.isNotBlank() },
            modifiers = segment.modifierIds,
            label = field("label"),
            performed = field("performed"),
            urls = listOf(clipBlobUrl),
            image = stickerUrl,
            // So the rider's phone can tell the picture it fetches is the
            // picture that was sent, and not whatever that host serves today.
            imageHash = stickerHash,
            // The exact spot goes out for the same reason it does on a Friends
            // claim: this reaches one named friend, gift-wrapped, and the tier
            // is the opt-in (decisions v0.2 section 4).
            spot = train.spotId,
            train = train.id,
            segment = TrainSegments.Span(segment.startMs, segment.endMs),
            filmerPubkey = signer.pubkeyHex,
            // How the filmer tagged this segment (§20a). Without it the offer
            // said nothing and the rider's accept had to guess landed.
            outcome = ClaimMapping.wireOutcome(segment.outcome),
            clipKey = ClipCrypto.ClipKey(
                blobHash = clipBlobHash,
                keyHex = keyHex(key),
                chunkSize = ClipCrypto.CHUNK_SIZE,
            ),
        )
        val wrap = Nip59.wrap(offer.toUnsigned(now() / 1000), signer, rider, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        progress(95)

        db.trainSegmentDao().upsert(
            segment.copy(
                state = TrainSegmentState.OFFERED,
                offerId = offerId,
                // What the filmer is offering to vouch for. When the
                // acceptance comes back with a different hash, the rider
                // re-tagged, and §15's automatic vouch is not this device's
                // to give -- see TrainAcceptance.autoVouches.
                offerContentHash = offer.contentHash(),
                // Carried explicitly, because `segment` is the row as it was
                // read before the upload and copying from it would erase what
                // the upload just recorded.
                offerBlobUrl = clipBlobUrl,
                offerBlobHash = clipBlobHash,
                offerStickerUrl = stickerUrl,
                offerStickerHash = stickerHash,
                offerContentKeyHex = keyHex(key),
                offerClipSha256 = clipSha256,
                lastError = null,
            ).toEntity(),
        )
        progress(100)
    }


    /**
     * A friend's segment offered as the whole train (decisions v0.2 §42).
     *
     * The blob is the encrypted whole-train clip [encryptedTrainBlob] keeps --
     * the one every other offer of this train and its Friends publish use, so
     * the train goes up once. The rider's part is the `segment` tag, measured
     * in that clip; every rider's is a `chapter` tag. The sticker is still the
     * rider's own segment's frame, encrypted under the same key, because the
     * inbox row is about them.
     */
    private suspend fun publishWholeTrainOffer(
        segment: dev.forgesworn.skative.core.TrainSegment,
        trainClip: dev.forgesworn.skative.core.Clip,
        offerId: String,
        rider: String,
        label: String?,
        performed: String?,
        progress: suspend (Int) -> Unit,
    ) {
        val rows = db.trainDao().byId(segment.trainId) ?: throw IOException("that train is gone")
        val train = rows.train.toDomain()
        val segments = rows.segments.map { it.toDomain() }
        val range = TrainOffers.rangeInClip(segment, trainClip.trimStartMs, trainClip.durationMs)
            ?: throw IOException("that segment is not inside the train's clip")
        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()

        progress(5)
        val blob = encryptedTrainBlob(
            trainId = train.id,
            clipFile = File(trainClip.filePath),
            clipSha256 = trainClip.sha256,
            trainSticker = null,
            signer = signer,
            server = server,
            forFriendsPublish = false,
        ) ?: return
        progress(70)

        // The rider's own frame, under the train's key. Reused while the key
        // has not moved, for the reason the blob is.
        val segmentSticker = segment.clipId?.let { media.stickerFile(it) }?.takeIf { it.exists() }
        val (stickerUrl, stickerHash) = if (
            segment.offerStickerUrl != null && segment.offerContentKeyHex == blob.keyHex
        ) {
            segment.offerStickerUrl to segment.offerStickerHash
        } else {
            segmentSticker?.let { sticker ->
                val encrypted = encryptToCache(sticker, keyBytes(blob.keyHex), "$offerId-sticker.skcl")
                blossom.upload(encrypted, "image/jpeg", signer, server, "Offer an encrypted Skative sticker")
                    .also { runCatching { encrypted.delete() } }
                    .let { it.url to it.sha256 }
            } ?: (null to null)
        }
        progress(80)

        val offer = ClipOffer(
            id = offerId,
            sport = train.sport.id,
            trick = segment.trickId,
            context = segment.contextId.takeIf { it.isNotBlank() },
            modifiers = segment.modifierIds,
            label = label,
            performed = performed,
            urls = listOf(blob.blobUrl),
            image = stickerUrl,
            imageHash = stickerHash,
            spot = train.spotId,
            train = train.id,
            segment = range,
            chapters = TrainOffers.chapters(
                segments,
                trainClip.trimStartMs,
                trainClip.durationMs,
                chapterNamer(),
                keep = segment,
            ),
            filmerPubkey = signer.pubkeyHex,
            outcome = ClaimMapping.wireOutcome(segment.outcome),
            clipKey = ClipCrypto.ClipKey(blobHash = blob.blobHash, keyHex = blob.keyHex, chunkSize = ClipCrypto.CHUNK_SIZE),
        )
        val wrap = Nip59.wrap(offer.toUnsigned(now() / 1000), signer, rider, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        progress(95)

        val current = db.trainSegmentDao().byId(segment.id)?.toDomain() ?: segment
        db.trainSegmentDao().upsert(
            current.copy(
                state = TrainSegmentState.OFFERED,
                offerId = offerId,
                offerContentHash = offer.contentHash(),
                offerBlobUrl = blob.blobUrl,
                offerBlobHash = blob.blobHash,
                offerStickerUrl = stickerUrl,
                offerStickerHash = stickerHash,
                offerContentKeyHex = blob.keyHex,
                // The *train* clip's hash: what makes this blob reusable by the
                // next offer and by a Friends publish of the same train.
                offerClipSha256 = trainClip.sha256,
                lastError = null,
            ).toEntity(),
        )
        progress(100)
    }

    /** The whole-train clip's encrypted blob on Blossom (§42), uploaded at most once. */
    private data class TrainBlob(
        val keyHex: String,
        val blobHash: String,
        val blobUrl: String,
        val stickerUrl: String?,
        val stickerHash: String?,
        /** Where each was uploaded (review 0.5.2, M8); null when a reused blob's server was never recorded. */
        val blobServer: String? = null,
        val stickerServer: String? = null,
    )

    /**
     * The encrypted whole-train blob: reused if any offer or Friends publish of
     * this train already put one up for this very clip
     * ([TrainOffers.reusableBlob]), uploaded otherwise.
     *
     * A retry re-encrypting would draw a fresh nonce and leave another copy of
     * several people's riding on a public blob store; so would each offer of
     * one train uploading its own. The blob is written on the train row before
     * anything is delivered -- by a Friends publish always, as it always was,
     * and by an offer unless the row is holding a Public train's clear blob
     * ([TrainOffers.mayRecordOnTrain]). [trainSticker] is the train's own
     * frame, which only a Friends publish needs.
     */
    private suspend fun encryptedTrainBlob(
        trainId: String,
        clipFile: File,
        clipSha256: String,
        trainSticker: File?,
        signer: dev.forgesworn.skative.protocol.Signer,
        server: String,
        forFriendsPublish: Boolean,
    ): TrainBlob? {
        if (!clipFile.exists()) throw IOException("the train's clip file is missing")
        val rows = db.trainDao().byId(trainId) ?: throw IOException("that train is gone")
        val slot = rows.train
        val reuse = TrainOffers.reusableBlob(slot, rows.segments.map { it.toDomain() }, clipSha256)
        suspend fun remember(blob: TrainBlob): Boolean = db.withTransaction {
            val current = db.trainDao().byId(trainId)?.train ?: return@withTransaction false
            if (forFriendsPublish && current.visibility != Visibility.FRIENDS.name) return@withTransaction false
            if (forFriendsPublish || TrainOffers.mayRecordOnTrain(current)) {
                db.trainDao().setBlob(
                    trainId, blob.blobUrl, blob.blobHash, blob.keyHex, blob.stickerUrl, blob.stickerHash, clipSha256,
                    blobServer = blob.blobServer,
                    stickerServer = blob.stickerServer,
                )
            }
            true
        }

        suspend fun upload(file: File, key: ByteArray, suffix: String, mime: String, reason: String): dev.forgesworn.skative.net.BlobDescriptor {
            val encrypted = encryptToCache(file, key, "$trainId-$suffix.skcl")
            return try {
                blossom.upload(encrypted, mime, signer, server, reason)
            } finally {
                encrypted.delete()
            }
        }

        val clipBlob = if (reuse == null) {
            val key = ClipCrypto.randomKey()
            val uploaded = upload(clipFile, key, "train", "video/mp4", "Publish an encrypted Skative train")
            TrainBlob(keyHex(key), uploaded.sha256, uploaded.url, null, null, blobServer = server)
        } else {
            val sameBlob = slot.contentKeyHex == reuse.contentKeyHex && slot.blobHash == reuse.blobSha256
            TrainBlob(
                reuse.contentKeyHex, reuse.blobSha256, reuse.blobUrl, slot.stickerUrl.takeIf { sameBlob }, slot.stickerHash.takeIf { sameBlob },
                blobServer = slot.blobServer.takeIf { sameBlob },
                stickerServer = slot.stickerServer.takeIf { sameBlob },
            )
        }

        // Record each upload separately. A delete during the sticker upload
        // can then withdraw the clip, even if the sticker upload fails.
        if (!remember(clipBlob)) {
            if (reuse == null) deleteClearBlobs(listOf(UnpublishPlan.BlobTarget(clipBlob.blobHash, server)))
            return null
        }
        if (clipBlob.stickerUrl != null || trainSticker == null) return clipBlob
        val sticker = upload(trainSticker, keyBytes(clipBlob.keyHex), "train-sticker", "image/jpeg", "Publish an encrypted Skative train sticker")
        val complete = clipBlob.copy(stickerUrl = sticker.url, stickerHash = sticker.sha256, stickerServer = server)
        if (!remember(complete)) {
            deleteClearBlobs(listOf(UnpublishPlan.BlobTarget(sticker.sha256, server)))
            return null
        }
        return complete
    }

    /**
     * How a chapter names each rider (§42): the filmer by their own profile
     * name, a friend by [TrainOffers.chapterName] -- never a local rename,
     * never a key.
     */
    private suspend fun chapterNamer(): (String?) -> String {
        val filmer = ownName()?.let(TrainOffers::usableName) ?: TrainOffers.FILMER_FALLBACK
        val known = friends.friends().associateBy { it.pubkey.lowercase() }
        return { pubkey -> pubkey?.let { TrainOffers.chapterName(known[it.lowercase()]) } ?: filmer }
    }

    /**
     * Shares the whole-train clip (decisions v0.2 section 15's "Publish
     * train").
     *
     * Public uploads the clip and its sticker in the clear and publishes one
     * NIP-71 video: `t` = `train` alongside `skative` and the sport, and `p`
     * tags naming **only** the riders whose segments were accepted. That
     * restriction is the point. A `p` tag is a public statement that somebody
     * is in a video; a rider who has not answered, or who declined -- which
     * sends nothing at all -- has made no such statement, and publishing one
     * on their behalf would be the app saying something they did not.
     *
     * Friends encrypts with a fresh content key and gift-wraps the video rumor
     * with the key material as its content, exactly as a Friends claim does,
     * one wrap per friend so none of them learns who else can see it. Nobody
     * is named in a Friends train: the wrap already says who it is for, and a
     * `p` tag inside it would tell each recipient who else is in the run.
     */
    private suspend fun publishTrainClip(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad train job")
        val trainId = payload["trainId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no train")
        val visibility = payload["visibility"]?.jsonPrimitive?.content
            ?.let { name -> Visibility.entries.firstOrNull { it.name == name } }
            ?: throw IOException("that job names no tier")
        if (visibility == Visibility.PRIVATE) {
            progress(100)
            return
        }
        // §4 at run time, as a claim's job does (review D P1-1): the guardian
        // may have narrowed the stage since the tap. A stage not read yet is
        // a wait, not a "no" (review D P2-1).
        if (visibility == Visibility.PUBLIC && !publicGateOpen()) {
            progress(100)
            return
        }

        // Deleted, or moved to another tier, since the tap: not a failure,
        // the rider changed their mind (review A P3-4). The tier the rider
        // moved it to has its own job.
        val rows = db.trainDao().byId(trainId)
        if (rows == null || !trainStillWanted(trainId, visibility)) {
            progress(100)
            return
        }
        val train = rows.train.toDomain()
        val clipId = train.clipId ?: throw IOException("that train has no clip to share")
        val clipRow = db.clipDao().byId(clipId) ?: throw IOException("that train's clip is gone")
        val clipFile = File(clipRow.filePath)
        if (!clipFile.exists()) throw IOException("the train's clip file is missing")
        val stickerFile = media.stickerFile(clipId).takeIf { it.exists() }
        val source = db.sourceVideoDao().byId(clipRow.sourceVideoId)?.toDomain()

        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()
        val segments = rows.segments.map { it.toDomain() }
        // The label is the riders and their tricks, which is what a train is
        // -- but a Public train may only name the riders who said yes (§15),
        // and the title is as public a statement as the `p` tags are.
        val title = trainTitle(segments, public = visibility == Visibility.PUBLIC)

        progress(5)
        when (visibility) {
            Visibility.PUBLIC -> {
                val clipBlob = blossom.upload(clipFile, "video/mp4", signer, server, "Publish a Skative train")
                progress(55)
                val stickerBlob = stickerFile?.let {
                    blossom.upload(it, "image/jpeg", signer, server, "Publish a Skative sticker")
                }
                progress(70)
                val clearBlobs = listOfNotNull(
                    UnpublishPlan.BlobTarget(clipBlob.sha256, server),
                    stickerBlob?.let { UnpublishPlan.BlobTarget(it.sha256, server) },
                )
                // Written down the moment the upload returns, before anything
                // is signed, as a Public claim's are (review 0.5.2, M7): a
                // relay whose OK is lost, or a job that dies here, must not
                // leave clear blobs that nothing on the phone can name to a
                // later Private, which folds the row's blobs into its job.
                db.trainDao().setBlob(
                    id = trainId,
                    blobUrl = clipBlob.url,
                    blobHash = clipBlob.sha256,
                    contentKeyHex = null,
                    stickerUrl = stickerBlob?.url,
                    stickerHash = stickerBlob?.sha256,
                    publishedClipSha256 = clipRow.toDomain().sha256,
                    blobServer = server,
                    stickerServer = stickerBlob?.let { server },
                )
                // The gate and the tier again, after minutes of upload and
                // before anything is signed, as a claim's publish does
                // (review D P1-1). The blobs that went up in the clear come
                // straight back down: nothing will ever name them.
                if (!trainStillWanted(trainId, Visibility.PUBLIC) || !publicSharing.first()) {
                    deleteClearBlobs(clearBlobs)
                    progress(100)
                    return
                }
                val accepted = segments
                    .filter { it.state == TrainSegmentState.ACCEPTED }
                    .mapNotNull { it.riderPubkey }
                    .distinct()
                val names = brandNames(train.brandIds)
                fun videoAt(createdAt: Long) = trainVideo(
                    train = train,
                    title = title,
                    clip = clipRow.toDomain(),
                    source = source,
                    videoUrl = clipBlob.url,
                    blobSha256 = clipBlob.sha256,
                    imageUrl = stickerBlob?.url,
                    participants = accepted,
                    brandNames = names,
                    createdAt = createdAt,
                )
                val video = videoAt(now() / 1000)
                // The video an earlier attempt signed, when this is still the
                // same video (review 0.5.2, M7): its OK may have been lost on
                // a relay that holds it, and a second signature would be a
                // second video nothing on the phone names.
                val kept = db.trainDao().byId(trainId)?.train
                val event = signedOnce(kept?.videoEventJson, kept?.videoEventId, signer) { at -> videoAt(at).toUnsigned(at) }
                // My Signet's approval can take a while: the last look before
                // the video can reach a relay.
                if (!trainStillWanted(trainId, Visibility.PUBLIC) || !publicSharing.first()) {
                    deleteClearBlobs(clearBlobs)
                    progress(100)
                    return
                }
                // Written down before it can reach a relay, not after one
                // answers (review 0.5.2, M7): a video whose OK is lost is
                // still one a later Private or Delete has to name. A video
                // this one replaces -- an older publish, or an attempt signed
                // over content that has since changed -- is asked down by a
                // job of its own before its id is written over.
                db.withTransaction {
                    val older = db.trainDao().byId(trainId)?.train ?: return@withTransaction
                    older.videoEventId?.takeIf { it != event.id && EVENT_ID.matches(it) }?.let { id ->
                        enqueue(OutboxJobType.UNPUBLISH_CLAIM, null, UnpublishPlan.retiredVideo(trainId, id, older.videoKind), signer.pubkeyHex)
                    }
                    db.trainDao().setSentVideo(trainId, event.id, video.kind, event.toCompactJson())
                }
                val results = pool.publish(event)
                if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
                // The blobs that went up in the clear, written down so a later
                // Private can ask Blossom to drop them. Nothing recorded them
                // before, so a Public train's clip had no handle on the phone
                // at all -- the bytes were simply unreachable for ever.
                val publishedAt = now()
                db.withTransaction {
                    db.trainDao().setBlob(
                        id = trainId,
                        blobUrl = clipBlob.url,
                        blobHash = clipBlob.sha256,
                        contentKeyHex = null,
                        stickerUrl = stickerBlob?.url,
                        stickerHash = stickerBlob?.sha256,
                        publishedClipSha256 = clipRow.toDomain().sha256,
                        blobServer = server,
                        stickerServer = stickerBlob?.let { server },
                    )
                    db.trainDao().setPublication(
                        id = train.id,
                        // The row's tier, not this job's: a tap that landed while
                        // the video was on its way is the rider's answer.
                        visibility = db.trainDao().byId(trainId)?.train?.visibility ?: Visibility.PUBLIC.name,
                        publishedAt = publishedAt,
                        videoEventId = event.id,
                        videoKind = video.kind,
                    )
                }
                // Deleted, or narrowed, while the video was on its way: the
                // tap found nothing on the row to withdraw, and a deleted row
                // took the handles with it. Withdrawn now, by a job that
                // carries them itself (review A P3-4).
                if (!trainStillWanted(trainId, Visibility.PUBLIC)) {
                    val sent = rows.train.copy(
                        visibility = Visibility.PUBLIC.name,
                        publishedAt = publishedAt,
                        videoEventId = event.id,
                        videoKind = video.kind,
                        blobUrl = clipBlob.url,
                        blobHash = clipBlob.sha256,
                        contentKeyHex = null,
                        stickerUrl = stickerBlob?.url,
                        stickerHash = stickerBlob?.sha256,
                        blobServer = server,
                        stickerServer = stickerBlob?.let { server },
                    )
                    enqueue(OutboxJobType.UNPUBLISH_TRAIN, null, TrainUnpublishPlan.payload(trainId, sent, video.kind))
                }
            }

            Visibility.FRIENDS -> {
                val recipients = (friends.privateRecipients() + signer.pubkeyHex).distinct()
                if (recipients.size <= 1) {
                    throw IOException("Add someone to Kin in My Signet before sharing a private train.")
                }
                // One upload for the train, whoever asked first: an offer of
                // it (§42) or an earlier attempt at this publish. A retry that
                // re-encrypted would leave another copy of somebody else's run
                // on a public blob store, pushed over exactly the connection
                // that failed the attempt before.
                val blob = encryptedTrainBlob(
                    trainId = trainId,
                    clipFile = clipFile,
                    clipSha256 = clipRow.toDomain().sha256,
                    trainSticker = stickerFile,
                    signer = signer,
                    server = server,
                    forFriendsPublish = true,
                ) ?: return
                progress(60)
                val blobHash = blob.blobHash
                val blobUrl = blob.blobUrl
                val stickerUrl = blob.stickerUrl
                val key = keyBytes(blob.keyHex)
                val video = trainVideo(
                    train = train,
                    title = title,
                    clip = clipRow.toDomain(),
                    source = source,
                    videoUrl = blobUrl,
                    blobSha256 = blobHash,
                    imageUrl = stickerUrl,
                    // Nobody is named inside a wrap: it already says who it is
                    // for, and a `p` tag would tell each friend who else can
                    // see the run.
                    participants = emptyList(),
                    brandNames = brandNames(train.brandIds),
                )
                val trainClip = clipRow.toDomain()
                val chapters = TrainOffers.chapters(segments, trainClip.trimStartMs, trainClip.durationMs, chapterNamer())
                val rumor = UnsignedEvent(
                    kind = video.kind,
                    createdAt = now() / 1000,
                    // §42: who is on screen when, so a friend's player can say.
                    tags = video.toTags() + chapters.map { it.toTag() },
                    content = ClipCrypto.ClipKey(
                        blobHash = blobHash,
                        keyHex = keyHex(key),
                    ).toJson().toString(),
                )
                // The last look before a single wrap goes out: deleted or
                // moved off Friends during the upload, the job sends nothing
                // (review A P3-4). A tap during the delivery itself finds the
                // key on the row and queues the withdrawal.
                if (!trainStillWanted(trainId, Visibility.FRIENDS)) {
                    progress(100)
                    return
                }
                // Who this share goes to, as for a claim (review 0.5.2, M9).
                // The same blob as before means the same key, already held
                // by whoever the earlier share went to.
                val held = db.trainDao().byId(trainId)?.train
                val earlier = held?.sharedWith?.takeIf { held.blobHash.equals(blobHash, ignoreCase = true) }
                db.trainDao().setSharedWith(
                    trainId,
                    UnpublishPlan.joinRecipients(
                        UnpublishPlan.recipients(earlier) + recipients.filterNot { it.equals(signer.pubkeyHex, ignoreCase = true) },
                    ),
                )
                deliver(rumor, recipients, signer) { done ->
                    progress(60 + (35 * done / recipients.size))
                }
                db.withTransaction {
                    val published = db.trainDao().byId(trainId)?.train
                    db.trainDao().setPublication(
                        id = train.id,
                        // The row's tier, for the reason the Public branch keeps it.
                        visibility = published?.visibility ?: Visibility.FRIENDS.name,
                        publishedAt = now(),
                        // Carried through rather than left to the defaults. The
                        // video's id is the only handle a withdrawal has to name,
                        // and a Friends re-share that blanked it left a public
                        // video up that nothing could ever ask a relay to drop --
                        // `recordPublication` goes out of its way to avoid exactly
                        // this one table over.
                        videoEventId = published?.videoEventId,
                        videoKind = published?.videoKind ?: video.kind,
                    )
                }
            }

            Visibility.PRIVATE -> Unit
        }
        progress(100)
    }


    /**
     * Asks the relays to drop a train's video, and Blossom to drop the bytes
     * (§9, §14, §15).
     *
     * [unpublishClaim]'s shape, with one difference: a train's NIP-71 video is
     * a regular event, so there is no addressable coordinate to fall back on
     * and its id is the whole of what can be named. The id is therefore read
     * from the job's own payload first -- the row may have been rewritten by
     * the Friends publish queued behind this, or deleted outright.
     *
     * A request no relay took throws, so the job goes back in the queue with
     * the payload still naming everything it needs. The row is only cleared
     * once a relay has said yes, for [unpublishClaim]'s reason: clearing it on
     * a request that reached nobody destroys the handles a retry would need.
     */
    private suspend fun unpublishTrain(job: OutboxJob) {
        val trainId = TrainUnpublishPlan.trainId(job.payload) ?: throw IOException("that job names no train")
        val train = db.trainDao().byId(trainId)?.train
        val offers = offerBlobs(trainId)
        // On the first run, what the publish in flight at the tap wrote is
        // folded in and saved, before anything can fail (review W P2-1/P2-2).
        val payload = TrainUnpublishPlan.settle(job.payload, train, offers)
            ?.also { savePayload(job.id, it) } ?: job.payload
        // Overtaken by a newer publish -- a FAILED withdrawal retried after a
        // re-share went out: no wraps, and only this job's own ids and blobs.
        val stale = TrainUnpublishPlan.rewrittenSince(payload, train)
        val (videoEventId, videoKind) = if (stale) {
            TrainUnpublishPlan.staleTargets(payload, train)
        } else {
            TrainUnpublishPlan.targets(payload, train)
        }
        val signer = signers.requireSigner()
        val captured = UnpublishPlan.isCaptured(payload)
        val friendWithdrawal = if (stale) {
            null
        } else {
            TrainUnpublishPlan.friendWithdrawal(payload, train, now() / 1000, offers, friendsTrainTried(trainPublishJobs(trainId)))
        }
        val undelivered = friendWithdrawal?.let {
            withdrawFromFriends(job, it, TrainUnpublishPlan.sharedWith(payload, train), signer)
        }
        val tags = TrainUnpublishPlan.tags(videoEventId, videoKind)
        if (tags.isNotEmpty()) {
            val signer = signers.requireSigner()
            val request = signer.sign(
                UnsignedEvent(kind = 5, createdAt = now() / 1000, tags = tags, content = "Unpublished from Skative"),
            )
            val results = pool.publish(request)
            if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        }
        // A publish newer than this withdrawal may have rewritten the row
        // since it was queued (review A P2-1). Its blobs are not this job's
        // to delete, and the row it wrote is not this job's to blank.
        val live = db.trainDao().byId(trainId)?.train
        val liveHashes = if (stale) setOfNotNull(live?.blobHash?.lowercase(), live?.stickerHash?.lowercase()) else emptySet()
        val blobs = TrainUnpublishPlan.clearBlobs(payload, train)
            .filterNot { it.hash.lowercase() in liveHashes }
            // An older payload read the row: an offer's blob on a train that
            // never went to friends is the riders' as much as this one's
            // (review W P2-4).
            .filterNot { target ->
                target.hash.lowercase() in offers &&
                    (live?.visibility == Visibility.PUBLIC.name || (!captured && friendWithdrawal == null))
            }
        deleteClearBlobs(blobs)
        // A whole-train offer records the same blob on the segments it went
        // to (§42). Left there, a re-share or the next offer would reuse a
        // blob Blossom no longer has (review A P2-3).
        val deleted = blobs.map { it.hash.lowercase() }.toSet()
        if (deleted.isNotEmpty()) {
            db.trainSegmentDao().forTrain(trainId)
                .filter { segment -> segment.offerBlobHash?.lowercase()?.let { it in deleted } == true }
                .forEach { segment ->
                    db.trainSegmentDao().upsert(
                        segment.copy(
                            offerBlobHash = null,
                            offerBlobUrl = null,
                            offerContentKeyHex = null,
                            offerClipSha256 = null,
                        ),
                    )
                }
        }
        // Only when the train is still there, and its tier is left as it
        // stands rather than forced to Private: the rider already wrote it on
        // the tap, and a train moving Public to Friends queues this job
        // *before* the publish that replaces it.
        if (train != null && live != null) {
            if (stale) {
                // Only the video this request named, if the newer publish
                // carried it through.
                if (videoEventId != null && live.videoEventId == videoEventId) {
                    db.trainDao().setPublication(
                        id = trainId,
                        visibility = live.visibility,
                        publishedAt = live.publishedAt,
                        videoEventId = null,
                        videoKind = null,
                    )
                }
                return
            }
            db.trainDao().setPublication(
                id = trainId,
                visibility = live.visibility,
                publishedAt = null,
                videoEventId = null,
                videoKind = null,
            )
            db.trainDao().setSharedWith(trainId, null)
            // An offer's blob this job left alone stays named, with its key:
            // the offers and a later share still read it (review W P2-4).
            val keptOffer = live.blobHash?.lowercase()?.let { it in offers && it !in deleted } == true
            if (!keptOffer || live.stickerHash?.lowercase() in deleted) {
                // A whole-train offer keeps the clip and key on its segment. If the
                // train sticker was deleted, clear the train slot to avoid reusing it.
                db.trainDao().setBlob(
                    id = trainId,
                    blobUrl = null,
                    blobHash = null,
                    contentKeyHex = null,
                    stickerUrl = null,
                    stickerHash = null,
                    publishedClipSha256 = null,
                )
            }
        }
        // The last attempt took the blob down without every friend told; the
        // job still fails, so the rider sees who was missed and can Retry.
        undelivered?.let { throw it }
    }

    /**
     * Sends the kind 30584 that says the rider took the clip.
     *
     * The content hash is the one the offer itself predicted, recomputed here
     * from the stored offer rather than trusted from the job payload: it is
     * what the filmer's automatic vouch will bind to, and it must name the
     * claim as the rider actually holds it. Accepting records the offer's blob
     * on the claim (see [OffersRepository]), so the two agree by construction.
     */
    private suspend fun publishOfferAccepted(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad acceptance job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val offerId = field("offerId") ?: throw IOException("that job names no offer")
        val claimId = field("claimId") ?: throw IOException("that job names no claim")
        val filmer = field("filmer")?.takeIf { EVENT_ID.matches(it) }
            ?: throw IOException("that job names no filmer")

        val detail = scrapbook.claim(claimId) ?: throw IOException("that claim is gone")
        val published = db.claimPublicationDao().byId(claimId)
        val spot = detail.claim.spotId?.let { id -> scrapbook.spot(id) }
        val signer = signers.requireSigner()
        val wire = ClaimMapping.toWire(
            claim = detail.claim,
            clip = detail.clip,
            spot = spot,
            blobHash = published?.blobSha256,
            blobUrls = listOfNotNull(published?.blobUrl),
            stickerUrl = published?.stickerUrl,
            brandNames = brandNames(detail.claim.brandIds),
        )
        val acceptance = OfferAccepted(
            offerId = offerId,
            claimAddress = wire.address(signer.pubkeyHex),
            // §42: a whole-train claim is accepted as it was offered -- with
            // the train blob as its clip -- which is its source hash. Its own
            // blob is a cut made only when it is shared onwards.
            claimContentHash = wire.sourceContentHash() ?: wire.contentHash(),
            filmerPubkey = filmer,
        )
        val wrap = Nip59.wrap(acceptance.toUnsigned(now() / 1000), signer, filmer, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * "Ada · Ollie, Bo · Kickflip": who did what, in timeline order.
     *
     * [TrainTitle] decides who may appear; this only resolves the names, which
     * needs the friends table and so cannot be pure.
     */
    private suspend fun trainTitle(
        segments: List<dev.forgesworn.skative.core.TrainSegment>,
        public: Boolean,
    ): String {
        val names = TrainTitle.nameable(segments, public)
            .mapNotNull { it.riderPubkey }
            .distinct()
            // wireName, not displayName: this title is published and read on
            // the friend's own phone, so it must never carry the rider's
            // private local rename for them (§35 session 3).
            .associateWith { friends.friend(it)?.wireName ?: shortPubkey(it) }
        // The filmer's own segments are named, not "Me": the title is read on
        // somebody else's phone, where "Me" is the reader -- a friend handed
        // this run would see their own name put on the filmer's trick.
        val filmer = ownName()?.trim()?.takeIf { it.isNotEmpty() } ?: shortPubkey(signers.requireSigner().pubkeyHex)
        return TrainTitle.build(segments, public) { pubkey ->
            pubkey?.let { names[it] ?: shortPubkey(it) } ?: filmer
        }
    }

    /** A rider this device has no name for, as something short enough to read. */
    private fun shortPubkey(pubkey: String): String = pubkey.take(8)

    private fun trainVideo(
        train: dev.forgesworn.skative.core.Train,
        title: String,
        clip: dev.forgesworn.skative.core.Clip,
        source: dev.forgesworn.skative.core.SourceVideo?,
        videoUrl: String,
        blobSha256: String?,
        imageUrl: String?,
        participants: List<String>,
        /** The names for §17's brand tags, where this device knows them. */
        brandNames: Map<String, String> = emptyMap(),
        createdAt: Long = now() / 1000,
    ): dev.forgesworn.skative.protocol.Nip71Video {
        val exported = VideoMapping.exportedSize(
            clip,
            source,
            dev.forgesworn.skative.media.MediaGeometry.MAX_SHORT_SIDE,
        )
        val base = dev.forgesworn.skative.protocol.Nip71Video.fromClaim(
            sport = train.sport.id,
            label = title,
            videoUrl = videoUrl,
            sha256 = blobSha256,
            imageUrl = imageUrl,
            width = exported?.first,
            height = exported?.second,
            durationSeconds = clip.durationMs.takeIf { it > 0 }?.let { it / 1000.0 },
            // §17: whose boards were under the run. The filmer tagged them
            // once, for the train, so they are the train's and not each
            // rider's.
            brandIds = train.brandIds,
            brandNames = brandNames.filterKeys { it in train.brandIds },
            createdAt = createdAt,
        )
        return base.copy(
            // §15: a published train says so, so a reader can tell a run from
            // one rider's clip without reading the title.
            hashtags = base.hashtags + TRAIN_HASHTAG,
            participants = participants,
            // A train points at no claim: it is several riders' tricks, and no
            // single kind 30580 is the thing it is evidence for.
            claimAddress = null,
        )
    }

    // ---- the game of SKATE by post (decisions v0.2 §19) -------------------

    /**
     * Gift-wraps the kind 30587 that opens a game, to the opponent and to
     * nobody else.
     *
     * Not to self, unlike a Friends claim: a claim is wrapped to the rider as
     * well so a second device can recover the clip, and there is nothing here
     * to recover -- the terms are already in this device's games table, and a
     * wrap to self would only tell one more relay that these two are playing.
     */
    private suspend fun publishGameChallenge(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad game job")
        val gameId = payload["gameId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no game")
        val row = db.gameDao().byId(gameId) ?: throw IOException("that game is gone")

        val signer = signers.requireSigner()
        val pick = SkatePickRule.fromTag(row.pick)
        // The challenger's snapshot rides on a both-bags challenge (§19a),
        // exactly as the row keeps it.
        val bag = if (pick == SkatePickRule.BOTH_BAGS) {
            val mine = db.gameBagDao().forGame(row.id)
                .firstOrNull { it.ownerPubkey.equals(row.challengerPubkey, ignoreCase = true) }
                ?: throw IOException("that game's bag is gone")
            GameBags.decode(mine.variantsJson)
        } else {
            emptyList()
        }
        val challenge = SkateGame(
            id = row.id,
            opponentPubkey = row.opponentPubkey,
            sport = row.sport,
            letters = row.letters,
            tries = row.tries,
            mode = SkateGameMode.fromTag(row.mode),
            note = row.note,
            pick = pick,
            bag = bag,
        )
        val wrap = Nip59.wrap(challenge.toUnsigned(now() / 1000), signer, row.opponentPubkey, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Sends one move: the Friends-tier claim machinery with an audience of one
     * (§19).
     *
     * Everything about the encryption and the upload is [publishClaim]'s
     * FRIENDS branch, and deliberately so -- a move is an ordinary claim, and a
     * second way of encrypting one would be a second thing to get wrong. Two
     * differences, both of them the game's:
     *
     * - the rumor is **decorated** with §19's four tags on the way out, so the
     *   opponent's device can place it in the game. They are outside the
     *   content hash, so the vouch that comes back still binds to the claim as
     *   this rider's own bag holds it;
     * - the claim's tier is **not** changed. The blob is recorded so a later
     *   share reuses it rather than minting a second one and orphaning the
     *   opponent's vouch, but the claim stays where the rider left it: it has
     *   been sent to one person, which is not what "Friends" means on the clip
     *   screen, and the app must not say the rider shared something they did
     *   not.
     */
    private suspend fun publishGameMoveClaim(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad move job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val gameId = field("gameId") ?: throw IOException("that job names no game")
        val claimId = field("claimId") ?: throw IOException("that job names no claim")
        val moveIndex = field("move")?.toIntOrNull() ?: throw IOException("that job names no move")

        val row = db.gameDao().byId(gameId) ?: throw IOException("that game is gone")
        val signer = signers.requireSigner()
        val opponent = if (row.challengerPubkey.equals(signer.pubkeyHex, ignoreCase = true)) {
            row.opponentPubkey
        } else {
            row.challengerPubkey
        }
        // A claim id alone is not this move: the same claim can sit in this
        // game's own table twice, at two different indices (a re-send after
        // the index shifted underneath it, say), and picking the first match
        // would badge the rumor with the wrong row's role and mode. The job
        // named a move as well as a claim, so the lookup has to hold both.
        val stored = db.gameMoveDao().forGame(gameId)
            .firstOrNull { it.claimId == claimId && it.moveIndex == moveIndex }
            ?: throw IOException("that move is gone")

        val detail = scrapbook.claim(claimId) ?: throw IOException("that claim is gone")
        val clip = detail.clip ?: throw IOException("that move has no clip")
        if (!File(clip.filePath).exists()) throw IOException("the clip file is missing")
        val stickerFile = media.stickerFile(clip.id).takeIf { it.exists() }
        val server = settings.blossomServer.first()
        val spot = detail.claim.spotId?.let { id -> scrapbook.spot(id) }

        progress(5)
        // A retry must not re-encrypt: a fresh nonce is a fresh blob hash, a
        // fresh content hash, and the vouch the opponent already gave silently
        // orphaned.
        // Never an accepted §42 whole train's blob: the train goes no further
        // than the filmer sent it.
        // A Public claim's row names its clear blob, the only handle a later
        // Private or Delete has on the video anyone can fetch, so a move made
        // from one keeps its own encrypted blob on the move's row instead of
        // writing it over that (review 0.5.2, H2).
        val publication = db.claimPublicationDao().byId(claimId)
        val ownBlob = PublishGate.hasClearBlob(publication) || publication?.visibility == Visibility.PUBLIC.name
        val reuse = (
            if (ownBlob) {
                PublishGate.reusableBlob(
                    contentKeyHex = stored.contentKeyHex,
                    blobSha256 = stored.blobSha256,
                    blobUrl = stored.blobUrl,
                    stickerUrl = stored.stickerUrl,
                    publishedClipSha256 = stored.publishedClipSha256,
                    clipSha256 = clip.sha256,
                )
            } else {
                PublishGate.reusableBlob(publication, clip.sha256)
            }
            )?.takeIf { !it.blobSha256.equals(clip.sourceBlobSha256, ignoreCase = true) }
        val key = reuse?.let { keyBytes(it.contentKeyHex) } ?: ClipCrypto.randomKey()
        val blobHash: String
        val blobUrl: String
        val stickerUrl: String?
        if (reuse != null) {
            blobHash = reuse.blobSha256
            blobUrl = reuse.blobUrl
            stickerUrl = reuse.stickerUrl
            progress(60)
        } else {
            // The rider's own segment, cut, for a claim that came as a whole train.
            val (clipFile, isCut) = shareableClipFile(clip, "$claimId-move")
            val encryptedClip = try {
                encryptToCache(clipFile, key, "$claimId-move.skcl")
            } finally {
                if (isCut) runCatching { clipFile.delete() }
            }
            progress(20)
            val clipBlob = blossom.upload(encryptedClip, "video/mp4", signer, server, "Send a Skative move")
            progress(50)
            val stickerBlob = stickerFile?.let { sticker ->
                val encryptedSticker = encryptToCache(sticker, key, "$claimId-move-sticker.skcl")
                blossom.upload(encryptedSticker, "image/jpeg", signer, server, "Send a Skative sticker")
                    .also { runCatching { encryptedSticker.delete() } }
            }
            runCatching { encryptedClip.delete() }
            blobHash = clipBlob.sha256
            blobUrl = clipBlob.url
            stickerUrl = stickerBlob?.url
            progress(60)
            // Recorded before the wrap goes out, for a Friends claim's reason:
            // the attempt that fails at the relay is the one whose upload must
            // not be repeated.
            if (ownBlob) {
                db.gameMoveDao().setMoveBlob(
                    gameId = gameId,
                    claimAddress = stored.claimAddress,
                    blobSha256 = blobHash,
                    blobUrl = blobUrl,
                    stickerUrl = stickerUrl,
                    contentKeyHex = keyHex(key),
                    publishedClipSha256 = clip.sha256,
                    blobServer = server,
                    stickerServer = stickerUrl?.let { server },
                )
            } else {
                db.claimPublicationDao().setBlob(
                    id = claimId,
                    blobSha256 = blobHash,
                    blobUrl = blobUrl,
                    stickerUrl = stickerUrl,
                    contentKeyHex = keyHex(key),
                    publishedClipSha256 = clip.sha256,
                    blobServer = server,
                    stickerServer = stickerUrl?.let { server },
                )
            }
        }

        val wire = ClaimMapping.toWire(
            claim = detail.claim.copy(visibility = Visibility.FRIENDS),
            clip = clip,
            spot = spot,
            blobHash = blobHash,
            blobUrls = listOf(blobUrl),
            stickerUrl = stickerUrl,
            brandNames = brandNames(detail.claim.brandIds),
        )
        val rumor = SkateMove.decorate(
            ClipCrypto.wrapKeyForFriend(
                claim = wire,
                contentKey = key,
                blobHash = blobHash,
                createdAt = now() / 1000,
            ),
            SkateMove.Move(
                gameId = gameId,
                index = moveIndex,
                role = SkateMoveRole.fromTag(stored.role) ?: SkateMoveRole.SET,
                mode = SkateMoveMode.fromTag(stored.mode) ?: SkateMoveMode.COLLECTION,
            ),
        )
        // The seed for the pick after this move (§19a): the hash the
        // opponent reads off `x`, recorded before the wrap goes out so this
        // phone knows it no later than they do.
        db.gameMoveDao().setClipHash(gameId, stored.claimAddress, blobHash.lowercase())
        sendBagAheadOfMove(gameId, signer)
        deliver(rumor, listOf(opponent), signer)
        progress(100)
    }

    /**
     * Gift-wraps the rider's bag snapshot for a both-bags game to the
     * challenger, and nowhere else (§19a). The row's own time is the rumor's,
     * so a retry is the same rumor and the challenger's "before the first
     * move" reading does not depend on when the outbox got signal.
     */
    private suspend fun publishGameBagRumor(job: OutboxJob) {
        val gameId = GameBags.jobGameId(job.payload) ?: throw IOException("that job names no game")
        val row = db.gameDao().byId(gameId) ?: throw IOException("that game is gone")
        val signer = signers.requireSigner()
        val mine = db.gameBagDao().forGame(gameId)
            .firstOrNull { it.ownerPubkey.equals(signer.pubkeyHex, ignoreCase = true) }
            ?: throw IOException("that bag is gone")
        sendBag(row, mine, signer)
    }

    /**
     * The opponent's bag goes ahead of every move of theirs in a both-bags
     * game (§19a, review P2-1), so it reaches the challenger whenever any
     * move does, and a bag job that failed or never existed cannot leave the
     * two phones on different rules.
     *
     * The same rumor as the bag job's -- the row's content and time -- so
     * the same event id, and the challenger keeps one copy. Throws when no
     * relay takes it, so a move never goes out without its bag and the move
     * job retries. The bag job itself is left alone to retry as it does; a
     * failed bag job proves nothing (a relay's OK can be lost), so nothing
     * reads its state.
     */
    internal suspend fun sendBagAheadOfMove(gameId: String, signer: dev.forgesworn.skative.protocol.Signer) {
        val row = db.gameDao().byId(gameId) ?: return
        if (SkatePickRule.fromTag(row.pick) != SkatePickRule.BOTH_BAGS) return
        val me = signer.pubkeyHex.lowercase()
        if (!row.opponentPubkey.equals(me, ignoreCase = true)) return
        val mine = db.gameBagDao().forGame(gameId).firstOrNull { it.ownerPubkey.equals(me, ignoreCase = true) } ?: return
        sendBag(row, mine, signer)
    }

    /** Gift-wraps [mine] to the challenger with the row's own time (§19a), so every send is the same rumor. */
    private suspend fun sendBag(row: GameEntity, mine: GameBagEntity, signer: dev.forgesworn.skative.protocol.Signer) {
        val bag = GameBag(row.id, row.challengerPubkey, GameBags.decode(mine.variantsJson))
        val wrap = Nip59.wrap(bag.toUnsigned(mine.createdAt), signer, row.challengerPubkey, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /** Gift-wraps "show me another angle" to the opponent, and nowhere else (§19). */
    private suspend fun publishAngleRequestRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad angle job")
        val gameId = payload["gameId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no game")
        val moveIndex = payload["move"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: throw IOException("that job names no move")
        val note = payload["note"]?.jsonPrimitive?.content.orEmpty()

        val row = db.gameDao().byId(gameId) ?: throw IOException("that game is gone")
        val signer = signers.requireSigner()
        val opponent = if (row.challengerPubkey.equals(signer.pubkeyHex, ignoreCase = true)) {
            row.opponentPubkey
        } else {
            row.challengerPubkey
        }
        val ask = AngleRequest(gameId, moveIndex, note)
        val wrap = Nip59.wrap(ask.toUnsigned(now() / 1000), signer, opponent, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /** Gift-wraps a trick suggestion to the rider it is for, and nowhere else (§36b). */
    private suspend fun publishTrickSuggestionRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad suggestion job")
        val id = payload["suggestionId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no suggestion")
        // Gone means the rider took it back before it went: nothing to send.
        val row = db.trickSuggestionDao().byKey(job.pubkey ?: return, "OUT", id) ?: return

        val signer = signers.requireSigner()
        val suggestion = TrickSuggestion(
            id = row.id,
            riderPubkey = row.otherPubkey,
            sport = row.sport,
            trick = row.trickId,
            context = row.contextId.takeIf { it.isNotBlank() },
            modifiers = row.modifierIds.split(',').filter { it.isNotBlank() },
            note = row.note,
        )
        // The rumor's own time is the row's, so a retry is the same rumor.
        val wrap = Nip59.wrap(suggestion.toUnsigned(row.createdAt), signer, row.otherPubkey, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /** Gift-wraps "I landed it" to the friend who suggested the trick, and nowhere else (§36b). */
    private suspend fun publishSuggestionLandedRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad landed job")
        fun field(name: String): String = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no $name")
        val landed = SuggestionLanded(
            id = field("landedId"),
            suggestionId = field("suggestionId"),
            suggesterPubkey = field("to"),
            sport = field("sport"),
        )
        val at = field("at").toLongOrNull() ?: (now() / 1000)

        val signer = signers.requireSigner()
        val wrap = Nip59.wrap(landed.toUnsigned(at), signer, landed.suggesterPubkey, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Gift-wraps a saved tutorial link, or its withdrawal, to every Kin and
     * Kith friend and nobody else (§32, §35 session 11).
     *
     * The audience is read now, not when the rider tapped: a friend added since
     * gets it, and one removed since does not. A retry after a partial failure
     * re-sends to everybody ([deliver]); a friend's copy is keyed by (sender,
     * `d`) and an unchanged rumor is not news to it, so that costs a wrap each.
     */
    private suspend fun publishTutorialLinkRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad tutorial job")
        val rowId = payload["rowId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no tutorial link")
        val withdraw = payload["withdraw"]?.jsonPrimitive?.content == "true"
        val owner = job.pubkey ?: return

        val rumor = if (withdraw) {
            TutorialLink.withdrawal(rowId).toUnsigned(payload["at"]?.jsonPrimitive?.content?.toLongOrNull() ?: (now() / 1000))
        } else {
            // Gone, or no longer shared: the rider changed their mind before it went.
            val row = db.tutorialLinkDao().byKey(owner, "", rowId)?.takeIf { it.shared } ?: return
            TutorialLink(
                id = row.id,
                url = row.url,
                title = row.title,
                sport = row.sport,
                trick = row.trickId,
                context = row.contextId.takeIf { it.isNotBlank() },
                modifiers = row.modifierIds.split(',').filter { it.isNotBlank() },
            ).toUnsigned(row.updatedAt)
        }

        val signer = signers.requireSigner()
        val recipients = friends.friends().map { it.pubkey.lowercase() }
            .filter { it != signer.pubkeyHex.lowercase() }
            .distinct()
        if (recipients.isEmpty()) return
        deliver(rumor, recipients, signer)
    }

    /**
     * An uploaded tutorial video, or its withdrawal, to the rider's Kin and
     * nobody else (§29a, §35 session 14).
     *
     * **The audience** is a private clip's ([FriendsRepository.privateRecipients]):
     * an uploaded tutorial is usually footage of the rider, so it follows the
     * private clip rule, Kin only, from My Signet's directory refreshed now.
     * A directory that cannot be proven current (not loaded, stale, blocks
     * unreadable) throws [NoNetworkYet], and the job waits with its attempts
     * untouched: a cached list may still hold somebody blocked or demoted
     * since, and an unloaded one is not "nobody". A proven-empty list is
     * nobody.
     *
     * **Share or edit.** The audience is proven before the upload, so nobody
     * to send to uploads nothing. The video goes up once: encrypted with a
     * fresh key to the cache and uploaded, then the hash, url and key are
     * written to the row, and only those three columns, because the upload
     * takes minutes and the rider may have edited the title meanwhile. The
     * encrypted copy and its key are kept until then ([pendingTutorialUpload]),
     * so a retry sends the same bytes; a row deleted during the upload has its
     * blob's delete queued as a withdrawal, which retries until it is done. A row
     * that already has a blob reuses it and its key, so an edit costs wraps and
     * no upload, but only once Blossom says it still has it ([BlossomClient.has]),
     * asked at the server it was uploaded to: one it no longer has is
     * forgotten and the video uploaded afresh. One on a server the rider has
     * since left that gives no answer at all is given up on only on the job's
     * last attempt, minutes of silence and not one blip, and then its delete
     * is queued as a job of its own ([queueTutorialBlobDelete]) before the
     * row forgets it. Then a last look that the row is still shared, the
     * audience read again (minutes have passed), and one wrap each.
     *
     * **Withdraw.** The withdrawal goes to the audience first, and only then
     * is the blob deleted (BUD-02, where a 404 is done). An audience that
     * cannot be proven holds back the wraps and nothing else: the blob is
     * deleted at once and the job waits, so a lockdown that stops Skative's
     * contacts access never leaves the video fetchable by those who had it.
     * That early delete failing, or My Signet refusing to sign it, spends
     * nothing and is tried again on the next run; only a wait for My Signet
     * is passed on as one. A retry after a failure part way re-sends
     * the wraps, which a friend's copy ignores as not newer. If the rider has
     * shared it again before this job ran, the newer share is what the
     * friends should end up with and its job reuses this blob, so this job
     * leaves everything alone. Once the delete has succeeded, though, the
     * row forgets that blob whenever it still names it, whatever `shared`
     * says by then: a re-share tapped while the delete ran, or while an early
     * delete's wraps wait, must upload afresh under a new key, not send
     * friends a url that is now a 404. Its withdrawal then stands down.
     *
     * A Blossom refusal is a [BlossomRefused] out of [BlossomClient.upload]:
     * the [OutboxProcessor] counts the attempt and keeps the message as the
     * job's `lastError`, which the screen shows for the row's `claimId`. A 413
     * is final ([FinalFailure]): the same bytes would be refused again, so
     * the job fails at once and waits for the rider rather than uploading up
     * to 200 MB four more times.
     */
    private suspend fun publishTutorialVideoJob(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad tutorial job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val rowId = field("rowId") ?: throw IOException("that job names no tutorial video")
        val owner = job.pubkey ?: return
        val signer = signers.requireSigner()
        val dao = db.tutorialVideoDao()

        if (isTutorialBlobDelete(job)) {
            val hash = field("blobHash") ?: throw IOException("that job names no blob")
            val server = field("server") ?: throw IOException("that job names no server")
            // The row names it again (a restore, or a death between the delete's queueing and the row's clear):
            // the blob is the row's now, and the row's own withdrawal deletes it. A row that is gone, or names
            // another blob, leaves this one to be deleted.
            if (dao.byKey(owner, "", rowId)?.blobHash == hash) {
                progress(100)
                return
            }
            deleteAbandonedTutorialBlob(owner, rowId, hash, server, signer)
            progress(100)
            return
        }

        if (field("withdraw") == "true") {
            val row = dao.byKey(owner, "", rowId)
            if (row?.shared == true) {
                forgetWithdrawnDelete(rowId, field("blobHash"))
                progress(100)
                return
            }
            val hash = field("blobHash") ?: row?.blobHash
            val server = field("server")
                ?: row?.blobServer
                ?: row?.blobUrl?.let(BlossomAuth::serverFromUrl)
                ?: settings.blossomServer.first()
            // The wraps go to an audience proven current and to nobody else, but the delete needs no audience. A
            // directory that cannot be proven (a guardian's lockdown stopped Skative's contacts access, or it was
            // never paired) holds back the wraps alone: the blob goes now, not whenever the directory comes back.
            val recipients = try {
                tutorialRecipients(signer)
            } catch (unproven: NoNetworkYet) {
                try {
                    deleteWithdrawnTutorial(owner, rowId, hash, server, signer)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    // A wait for My Signet is passed on as one. Anything else (a refused signature, the rider's or a
                    // guardian policy's, a server that would not delete, a wait of the delete's own) spends no attempt
                    // while the wraps wait, and only their wait decides the job: nothing was recorded as deleted, so
                    // the next run deletes again, and so does the run that sends the wraps, where a failure counts.
                    if (failed.isSignerWait()) throw failed
                }
                throw unproven
            }
            if (recipients.isNotEmpty()) {
                val at = field("at")?.toLongOrNull() ?: (now() / 1000)
                deliver(TutorialVideo.withdrawal(rowId).toUnsigned(at), recipients, signer)
            }
            progress(60)
            // A retry after an early delete finds it recorded, or asks, and signs nothing for a blob that is gone.
            deleteWithdrawnTutorial(owner, rowId, hash, server, signer)
            forgetWithdrawnDelete(rowId, hash)
            progress(100)
            return
        }

        val row = dao.byKey(owner, "", rowId)?.takeIf { it.shared }
        if (row == null || tutorialRecipients(signer).isEmpty()) {
            // Gone, no longer shared, or nobody to send it to: nothing went wrong, nothing is owed.
            progress(100)
            return
        }
        progress(5)
        val recorded = row.blobHash?.takeIf { row.blobUrl != null && row.contentKey != null }
        val configured = settings.blossomServer.first()
        // Asked where it was uploaded, not at the url's host, which may be a CDN of the server's. A row recorded
        // before the server was kept on it has only the url's host to go by.
        val recordedServer = row.blobServer ?: row.blobUrl?.let(BlossomAuth::serverFromUrl)
        // Reused unless Blossom says it is gone: a restore, or a withdrawal whose delete went through just before
        // the process died, can leave a row naming a blob that is gone. A miss is forgotten and uploaded afresh.
        // A server that will not answer a HEAD (401, 403, 405) is not a miss: the blob is reused as recorded, and
        // one that cannot be asked throws, so the job retries, unless it is a server the rider has left that has
        // stayed silent until the job's last attempt.
        val verdict = recorded?.let {
            recordedBlob(it, recordedServer, configured, lastAttempt = job.attempts >= OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1)
        }
        val reuse = verdict == RecordedBlob.Reuse
        if (recorded != null && !reuse) {
            // Given up on, not known gone: it may still be up under the key the Kin hold, so its delete is queued
            // before the row forgets it. An enqueue that throws (another login) leaves the row as it was.
            // One transaction with it, so a process death between the two cannot leave the delete queued and the
            // row still naming the blob, which the share would then reuse and the delete take from under it.
            db.withTransaction {
                if (verdict == RecordedBlob.Abandoned) queueTutorialBlobDelete(rowId, recorded, recordedServer ?: configured, owner)
                dao.clearBlob(owner, rowId, recorded)
            }
        }
        if (!reuse) {
            val file = row.filePath?.let(::File)?.takeIf { it.isFile }
                ?: throw IOException("That tutorial's video is no longer on this phone.")
            val server = configured
            // A kept pair goes again only to the server it went to. Sent to another, the same bytes under the same
            // key would sit on two servers, the key would reach the Kin with one url, and a withdrawal would delete
            // only that one. The first server's copy goes instead, and a fresh pair is made.
            pendingTutorialServer(rowId)?.takeIf { !sameServer(it, server) }?.let {
                deletePendingTutorialOrphan(rowId, except = null, signer)
                discardPendingTutorial(rowId)
            }
            // The same bytes under the same key as the attempt before, if one was made: a 200 MB upload whose
            // answer was lost is sent again as itself, and the server keeps one copy, not two.
            val (encrypted, pendingKey) = pendingTutorialUpload(rowId, file, server)
            val blob = try {
                progress(20)
                // The upload fills 20 to 49 as its bytes go, which the OkHttp thread reports through a flow: a
                // blocking write there would park the upload, and `progress` suspends.
                coroutineScope {
                    val percent = MutableStateFlow(20)
                    // A progress row that fails to write is only a stale bar. It must never fail the upload, or
                    // stand in for the server's answer: a 413 swallowed that way would be retried to the end.
                    val reporter = launch {
                        percent.collect {
                            if (it > 20) {
                                try {
                                    progress(it)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    try {
                        // The blob is ciphertext announced with the plaintext's type, as a Friends clip's is.
                        blossom.upload(encrypted, "video/mp4", signer, server, "Publish an encrypted Skative tutorial") { sent, total ->
                            // OkHttp sends the body again after a recovered reset or a redirect, counting from
                            // nothing; the bar holds where it got to rather than going back.
                            if (total > 0) percent.update { at -> maxOf(at, 20 + (29 * sent.coerceIn(0, total) / total).toInt()) }
                        }
                    } finally {
                        reporter.cancel()
                    }
                }
            } catch (refused: BlossomRefused) {
                if (refused.code == BlossomRefused.TOO_LARGE) {
                    discardPendingTutorial(rowId)
                    throw FinalFailure(refused.message, refused)
                }
                throw refused
            }
            progress(50)
            val clipKey = ClipCrypto.ClipKey(blobHash = blob.sha256, keyHex = pendingKey)
            // Recorded before a single wrap goes out, and nothing else on the row is touched.
            val recordedNow = dao.setBlob(owner, rowId, blob.sha256, blob.url, server, clipKey.toJson().toString())
            if (recordedNow == 0) {
                // Deleted during the upload: the blob has no row left to name it. Its delete is queued as a
                // withdrawal, which is retried until Blossom confirms it, rather than tried once here. The pair
                // goes only once that is queued: if the login changed meanwhile the enqueue throws, and the kept
                // pair is how the row's own withdrawal still finds this blob.
                publishTutorialVideo(
                    rowId,
                    withdraw = true,
                    blobHash = blob.sha256,
                    server = server,
                    expectedOwner = owner,
                )
                discardPendingTutorial(rowId)
                progress(100)
                return
            }
            discardPendingTutorial(rowId)
        } else {
            // Recorded by an attempt that died before it tidied up.
            discardPendingTutorial(rowId)
        }
        progress(60)

        // The last look, and the row as it is now: encrypting and uploading is minutes.
        val fresh = dao.byKey(owner, "", rowId)?.takeIf { it.shared }
        if (fresh == null) {
            progress(100)
            return
        }
        // And the audience as it is now: somebody blocked or demoted in My Signet during the upload gets no key.
        val recipients = tutorialRecipients(signer)
        if (recipients.isEmpty()) {
            progress(100)
            return
        }
        val key = fresh.contentKey?.let(ClipCrypto.ClipKey::parse)
        val url = fresh.blobUrl
        if (key == null || url == null) throw IOException("That tutorial's upload was not recorded.")
        val rumor = TutorialVideo(
            id = fresh.id,
            title = fresh.title,
            sport = fresh.sport,
            trick = fresh.trickId,
            context = fresh.contextId?.takeIf { it.isNotBlank() },
            modifiers = fresh.modifierIds.split(',').filter { it.isNotBlank() },
            url = url,
            key = key,
            durationSeconds = ((fresh.durationMs + 999) / 1000).toInt().coerceIn(1, TutorialVideo.MAX_SECONDS),
            width = fresh.width,
            height = fresh.height,
            contentWarningU18 = fresh.notForU18,
        ).toUnsigned(fresh.updatedAt)
        deliver(rumor, recipients, signer) { sent -> progress(60 + 35 * sent / recipients.size) }
        progress(100)
    }

    /** What a share does with the blob its row names. */
    private enum class RecordedBlob {
        /** Present, or a server that will not say (401, 403, 405): sent again as recorded. */
        Reuse,

        /** The server it went to says it does not have it (404, 410): forgotten, and the video uploaded afresh. */
        Gone,

        /** Its server, one the rider has left, gave no answer to the job's last attempt: deleted by a job of its own. */
        Abandoned,
    }

    /**
     * What [recordedServer], the server it was uploaded to, says about a
     * tutorial's recorded blob [hash].
     *
     * A server the rider has since left ([recordedServer] is not [configured])
     * that gives no HTTP answer at all (no such host, refused, timed out)
     * while [configured] does answer is given up on, but only on the job's
     * [lastAttempt]: before that the silence throws and the job retries, so it
     * takes minutes of it and not one blip. Asking [configured] is what tells
     * a dead server from a phone that is offline, which throws as before and
     * is retried. Given up on is [RecordedBlob.Abandoned], not gone: the blob
     * may still be up under a key its Kin hold, and the caller queues its
     * delete. A 5xx is an answer ([BlossomHeadFailed]) and throws as before.
     */
    private suspend fun recordedBlob(hash: String, recordedServer: String?, configured: String, lastAttempt: Boolean): RecordedBlob {
        val server = recordedServer ?: configured
        val presence = try {
            blossom.has(hash, server)
        } catch (unanswered: IOException) {
            if (unanswered is BlossomHeadFailed || sameServer(server, configured) || !lastAttempt) throw unanswered
            try {
                blossom.has(hash, configured)
            } catch (offline: IOException) {
                if (offline !is BlossomHeadFailed) throw unanswered
            }
            return RecordedBlob.Abandoned
        }
        return if (presence == BlobPresence.Gone) RecordedBlob.Gone else RecordedBlob.Reuse
    }

    /**
     * The delete [queueTutorialBlobDelete] queued: blob [hash] at [server].
     * Asked first, so one that is gone costs no signature (a server may answer
     * a delete of a blob it does not have with 401 or 403), then deleted
     * (BUD-02, where a 404 is done). No answer, or a refusal, fails the
     * attempt and the job retries. Nothing else is touched: the row's current
     * blob and the pair a share keeps between attempts are not this job's.
     * The row may be gone by now (the rider deleted the tutorial): the blob
     * is deleted all the same.
     */
    private suspend fun deleteAbandonedTutorialBlob(
        owner: String,
        rowId: String,
        hash: String,
        server: String,
        signer: dev.forgesworn.skative.protocol.Signer,
    ) {
        if (blossom.has(hash, server) != BlobPresence.Gone) {
            blossom.delete(hash, server, signer, "Delete an old copy of a Skative tutorial")
        }
        // A compare-and-clear: no row may name a deleted blob, and a row naming another is left alone.
        db.tutorialVideoDao().clearBlob(owner, rowId, hash)
    }

    private fun sameServer(a: String, b: String): Boolean = a.trimEnd('/').equals(b.trimEnd('/'), ignoreCase = true)

    /**
     * A withdrawal's deletes: blob [hash] at [server] (BUD-02, where a 404 is
     * done), then the blob an unanswered upload attempt may have left, then
     * the bytes and key that attempt kept.
     *
     * A withdrawal whose wraps wait on the directory runs this on every poll,
     * so a delete Blossom confirmed is recorded beside the pair files
     * ([withdrawnDeleteFile]) and not signed again; without that record the
     * server is asked first and a blob it says is gone is not deleted again.
     * Either way My Signet is not asked to sign a delete every minute of a
     * lockdown, and a server that answers a delete of a blob it no longer has
     * with 401 or 403 does not fail the withdrawal once the wraps can go.
     */
    private suspend fun deleteWithdrawnTutorial(
        owner: String,
        rowId: String,
        hash: String?,
        server: String,
        signer: dev.forgesworn.skative.protocol.Signer,
    ) {
        if (hash != null) {
            if (!withdrawnDeleteDone(rowId, hash)) {
                if (presenceOrNull(hash, server) != BlobPresence.Gone) {
                    blossom.delete(hash, server, signer, "Withdraw a Skative tutorial")
                }
                keepWithdrawnDelete(rowId, hash)
            }
            // Gone from Blossom, so no row may keep naming it, shared again meanwhile or not.
            db.tutorialVideoDao().clearBlob(owner, rowId, hash)
        }
        // An upload attempt that never heard back may have landed all the same. Its bytes are still here, so
        // its hash is known: that blob goes too, and then the bytes and their key.
        deletePendingTutorialOrphan(rowId, except = hash, signer)
        discardPendingTutorial(rowId)
    }

    /**
     * Deletes the blob tutorial [rowId]'s kept upload attempt may have left,
     * at the server that attempt sent it to, unless it is [except], the
     * row's own blob, which the caller deletes and must see gone.
     *
     * Best effort, because the pair is about to go: its key never left this
     * phone (wraps go out only once an upload is recorded, and a recorded
     * upload drops its pair), so a copy a failed delete leaves behind is
     * sealed bytes nobody can open. And asked first: the usual pair is from
     * an upload that failed part way and never landed, and a server may
     * answer a DELETE for a blob it never got with 401 or 403, not 404.
     */
    private suspend fun deletePendingTutorialOrphan(
        rowId: String,
        except: String?,
        signer: dev.forgesworn.skative.protocol.Signer,
    ) {
        val orphan = pendingTutorialHash(rowId)?.takeIf { it != except } ?: return
        val server = pendingTutorialServer(rowId) ?: settings.blossomServer.first()
        try {
            if (blossom.has(orphan, server) != BlobPresence.Gone) {
                blossom.delete(orphan, server, signer, "Delete an unfinished Skative tutorial upload")
            }
        } catch (missed: IOException) {
            // My Signet not answering is a wait, not a miss.
            if (missed is SignerUnavailable) throw missed
        }
    }

    /**
     * The encrypted copy of tutorial [rowId]'s video an earlier upload attempt
     * left in the cache, and its key, or a fresh pair made from [source].
     *
     * Kept between attempts so a retry sends the very bytes the last one did:
     * a fresh key would mean fresh ciphertext, and an upload that reached the
     * server but lost its answer would leave that first blob on Blossom for
     * good. The key is written before the bytes it encrypts, and the bytes
     * take their name only when whole, so the pair is only ever both present
     * and matching, or not reused. The key stays on this phone, beside the
     * video it encrypts; it leaves it only in the share's wraps, as always.
     * [server], where the bytes are about to go, is kept beside them, so a
     * withdrawal deletes a copy that landed where it landed.
     */
    private suspend fun pendingTutorialUpload(rowId: String, source: File, server: String): Pair<File, String> =
        withContext(Dispatchers.IO) {
            val (encrypted, keyFile) = pendingTutorialFiles(rowId)
            val serverFile = pendingTutorialServerFile(rowId)
            val kept = runCatching { keyFile.readText().trim() }.getOrNull()
                ?.takeIf { it.length == ClipCrypto.KEY_BYTES * 2 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            if (kept != null && encrypted.isFile && encrypted.length() > 0) {
                if (!serverFile.isFile) keepTutorialServer(serverFile, server)
                return@withContext encrypted to kept
            }

            encrypted.delete()
            encrypted.parentFile?.mkdirs()
            keepTutorialServer(serverFile, server)
            val key = ClipCrypto.randomKey()
            val keyPart = File(keyFile.path + BlossomClient.PART_SUFFIX)
            keyPart.writeText(keyHex(key))
            if (!keyPart.renameTo(keyFile)) throw IOException("could not keep the tutorial's key between attempts")
            val part = File(encrypted.path + BlossomClient.PART_SUFFIX)
            try {
                source.inputStream().use { input -> part.outputStream().use { output -> ClipCrypto.encrypt(input, output, key) } }
                if (!part.renameTo(encrypted)) throw IOException("could not put the encrypted tutorial in place")
            } finally {
                part.delete()
            }
            encrypted to keyHex(key)
        }

    /** What [server] says about [hash], or null when it gives no answer that settles it; the caller then acts as before. */
    private suspend fun presenceOrNull(hash: String, server: String): BlobPresence? =
        try {
            blossom.has(hash, server)
        } catch (unanswered: IOException) {
            null
        }

    /** Whether a delete of [rowId]'s blob [hash] was confirmed by a run of the withdrawal before this one. */
    private suspend fun withdrawnDeleteDone(rowId: String, hash: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { withdrawnDeleteFile(rowId).readText().trim() }.getOrNull() == hash
    }

    /** Records that [rowId]'s blob [hash] is gone from Blossom. Best effort: without it the next run asks first. */
    private suspend fun keepWithdrawnDelete(rowId: String, hash: String) = withContext(Dispatchers.IO) {
        runCatching { withdrawnDeleteFile(rowId).writeText(hash) }
        Unit
    }

    /** Drops the record of [hash]'s delete once its withdrawal is done; one naming another blob is left alone. */
    private suspend fun forgetWithdrawnDelete(rowId: String, hash: String?) {
        if (hash != null && withdrawnDeleteDone(rowId, hash)) withdrawnDeleteFile(rowId).delete()
    }

    private fun withdrawnDeleteFile(rowId: String): File = File(cacheDir, "tutorial-$rowId.deleted")

    /** The hash of the encrypted copy an upload attempt left for [rowId], or null when none is whole. */
    private suspend fun pendingTutorialHash(rowId: String): String? = withContext(Dispatchers.IO) {
        val (encrypted, keyFile) = pendingTutorialFiles(rowId)
        if (!keyFile.isFile || !encrypted.isFile || encrypted.length() == 0L) return@withContext null
        encrypted.inputStream().use { BlossomAuth.sha256(it) }
    }

    /** The server [pendingTutorialUpload]'s pair for [rowId] was sent to, or null when none is known. */
    private suspend fun pendingTutorialServer(rowId: String): String? = withContext(Dispatchers.IO) {
        runCatching { pendingTutorialServerFile(rowId).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Written before the bytes are sent, so an attempt that dies part way still says where they went. */
    private fun keepTutorialServer(serverFile: File, server: String) {
        val part = File(serverFile.path + BlossomClient.PART_SUFFIX)
        part.writeText(server)
        if (!part.renameTo(serverFile)) throw IOException("could not keep the tutorial's server between attempts")
    }

    /** Forgets [pendingTutorialUpload]'s pair for [rowId]: its upload is recorded, refused for good, or withdrawn. */
    private fun discardPendingTutorial(rowId: String) {
        val (encrypted, keyFile) = pendingTutorialFiles(rowId)
        for (file in listOf(encrypted, keyFile, pendingTutorialServerFile(rowId))) {
            file.delete()
            File(file.path + BlossomClient.PART_SUFFIX).delete()
        }
    }

    private fun pendingTutorialFiles(rowId: String): Pair<File, File> =
        File(cacheDir, "tutorial-$rowId.skcl") to File(cacheDir, "tutorial-$rowId.key")

    private fun pendingTutorialServerFile(rowId: String): File = File(cacheDir, "tutorial-$rowId.server")

    /**
     * Who an uploaded tutorial, or its withdrawal, goes to: the rider's Kin,
     * proven current ([FriendsRepository.privateRecipients] throws
     * [NoNetworkYet] when it cannot be), never the rider.
     */
    private suspend fun tutorialRecipients(signer: dev.forgesworn.skative.protocol.Signer): List<String> {
        val me = signer.pubkeyHex.lowercase()
        return friends.privateRecipients().map { it.lowercase() }.filter { it != me }.distinct()
    }

    /**
     * "It worked for me", or taking it back, to the tutorial's author alone
     * (§29b, §35 session 14). The author is the audience, so the mark shows the
     * author's tutorial to nobody the author did not choose.
     */
    private suspend fun publishTutorialWorkedRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad tutorial mark job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val tutorialId = field("tutorialId") ?: throw IOException("that job names no tutorial")
        val author = field("fromPubkey")?.takeIf { PUBKEY.matches(it) } ?: throw IOException("that job names no author")
        val withdraw = field("withdraw") == "true"
        val at = field("at")?.toLongOrNull() ?: (now() / 1000)
        val signer = signers.requireSigner()
        deliver(TutorialWorked(author, tutorialId, deleted = withdraw).toUnsigned(at), listOf(author), signer)
    }

    /**
     * "Delete this game" (§40, §35 session 3): the rider's own move-video
     * blobs go first, best-effort and never fatal, exactly as an ordinary
     * unpublish's do; the "left the game" notice goes last, because it is the
     * one part of this job that can fail and be retried, and a retry after
     * the blobs are already gone must not re-attempt them.
     *
     * The game itself is gone from this device by the time this runs --
     * [GamesRepository.delete] removed its rows before queuing this -- so
     * both the opponent and the blob targets travel in the payload rather
     * than being read off a row.
     */
    private suspend fun deleteGameJob(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad delete-game job")
        val gameId = payload["gameId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no game")
        val opponent = payload["opponent"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val blobs = payload["blobs"]?.jsonArray.orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val hash = obj["hash"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val server = obj["server"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            UnpublishPlan.BlobTarget(hash, server)
        }

        deleteClearBlobs(blobs)

        if (opponent != null) {
            val signer = signers.requireSigner()
            val wrap = Nip59.wrap(GameLeft(gameId).toUnsigned(now() / 1000), signer, opponent, now() / 1000)
            val results = pool.publish(wrap)
            if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        }
    }

    // ---- the open feed's own moderation (decisions v0.2 section 14) --------

    /**
     * Reads the rider's kind 10000, edits it, publishes the whole list again.
     *
     * The read is not an optimisation, it is the correctness: NIP-51's mute
     * list is replaceable, so publishing one built from what this device
     * happens to remember would erase whatever the rider set in another
     * client. And a *failed* read is a failure, not an empty list -- throwing
     * makes the outbox retry when there is signal, where writing an empty list
     * would quietly unmute everybody.
     */
    private suspend fun publishMuteList(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad mute job")
        val pubkey = payload["pubkey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names nobody")
        val muted = payload["muted"]?.jsonPrimitive?.boolean ?: true
        val signer = signers.requireSigner()
        val me = signer.pubkeyHex.lowercase()
        pool.awaitReady(READY_TIMEOUT_MS)
        val answer = pool.queryResult(
            listOf(
                dev.forgesworn.skative.protocol.Filter(
                    kinds = listOf(dev.forgesworn.skative.protocol.Nip51MuteList.KIND),
                    authors = listOf(me),
                    limit = 5,
                ),
            ),
        )
        val existing = answer.events
        // Only the rider's own. This list is about to be republished under
        // their key, so a relay that answered the `authors` filter with
        // somebody else's kind 10000 would be handed the rider's signature on
        // it -- and every mute they had set would be gone.
        val newest = MuteRepository.newest(existing, me)
        // Nothing of the rider's own came back, and the two ways that happens
        // both end the same way. A relay that is merely slow must not cost the
        // rider every mute they have ever set; a relay that answered an
        // `authors` filter with somebody *else's* kind 10000 must not have it
        // republished under the rider's key. Neither is an empty list.
        //
        // A connected socket is not an answer (review 0.5.2, M10): "none" is
        // believed only when every relay finished saying what it holds, as a
        // profile edit requires, and a list is edited only once at least one
        // relay has finished -- otherwise a newer list still on its way in
        // would be overwritten by an older one.
        if (newest == null && (existing.isNotEmpty() || !answer.complete)) {
            throw IOException("No relay answered, so your mute list was not read. It will go out when you have signal.")
        }
        if (newest != null && !answer.answered) {
            throw IOException("No relay answered, so your mute list was not read. It will go out when you have signal.")
        }
        val list = newest?.let {
            dev.forgesworn.skative.protocol.Nip51MuteList.parse(it, signer, expectedAuthor = me)
        } ?: dev.forgesworn.skative.protocol.Nip51MuteList()
        val event = if (muted) {
            dev.forgesworn.skative.protocol.Nip51MuteList.mute(pubkey, list, signer, private = true, createdAt = now() / 1000)
        } else {
            dev.forgesworn.skative.protocol.Nip51MuteList.unmute(pubkey, list, signer, createdAt = now() / 1000)
        }
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Publishes a NIP-56 report.
     *
     * Nothing in Skative acts on one, and the NIP is explicit that relays
     * should not either. What it buys the rider is that people who trust them
     * can see they objected -- which is why it is signed under their own key
     * and not sent anonymously.
     */
    private suspend fun publishReportEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad report job")
        val pubkey = payload["pubkey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names nobody")
        // Queued by an older build, there is no row and nothing to withdraw by: publish as before.
        val reportId = payload["reportId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        // The rider withdrew it before it went. Nothing was published, so nothing needs taking back.
        val row = reportId?.let { db.myReportDao().byId(it) }
        if (reportId != null && row == null) return
        // An edit made while this job waited queued a newer one; this one is stale and sends nothing.
        val queuedAt = payload["at"]?.jsonPrimitive?.content?.toLongOrNull()
        if (row != null && queuedAt != null && row.createdAt / 1000 != queuedAt) return
        // Only a public report is held for the stage: a private one is safe to send whoever the rider is.
        // The stage is "known" once My Signet has been asked since this sign-in; an adult's answer is "no record".
        // NoNetworkYet, not a plain failure: the job goes back to PENDING with its attempts untouched and is tried on
        // the next outbox poll, rather than being FAILED after five polls in which no relay answered.
        if (!reporterStageKnown()) throw NoNetworkYet("waiting for My Signet's word on this device")
        // A dependant's report is never published, however it was queued (the stage can arrive after the tap):
        // it goes to the author privately instead, or, with no item, is dropped.
        if (reporterIsDependant()) {
            if (row != null) turnReportPrivate(row)
            return
        }
        val type = dev.forgesworn.skative.protocol.ReportType.fromTag(payload["type"]?.jsonPrimitive?.content)
            ?: dev.forgesworn.skative.protocol.ReportType.OTHER
        val report = dev.forgesworn.skative.protocol.Nip56Report(
            pubkey = pubkey,
            eventId = payload["eventId"]?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) },
            type = type,
            note = payload["note"]?.jsonPrimitive?.content.orEmpty(),
            address = payload["address"]?.jsonPrimitive?.content?.let { SkativeClaim.normaliseAddress(it) },
        )
        val signer = signers.requireSigner()
        // Signed at the row's own time, so a retry is the same event with the
        // same id: an attempt whose OK never came back may still be on a relay,
        // and a second id would leave that copy with nothing naming it.
        val event = signer.sign(report.toUnsigned(row?.let { it.createdAt / 1000 } ?: (now() / 1000)))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        if (reportId != null) recordReportSent(reportId, event.id, queuedAt)
    }

    /**
     * A public report that must not go out any more (its rider turned out to be a dependant): the row and its own
     * `reports_seen` row become private and the private wrap is queued from the row; an account-only report, which
     * has no private form, is deleted. Any public event the row had is taken down.
     */
    private suspend fun turnReportPrivate(row: MyReportEntity) {
        db.withTransaction {
            val current = db.myReportDao().byId(row.id) ?: return@withTransaction
            val seenId = "${current.authorPubkey}:${current.id}"
            current.eventId?.let { withdrawReport(current.id, it) }
            if (current.targetAddress == null && current.targetEventId == null) {
                db.myReportDao().delete(current.id)
                db.reportSeenDao().delete(current.authorPubkey, seenId)
                return@withTransaction
            }
            db.myReportDao().upsert(current.copy(isPrivate = true, eventId = null))
            db.reportSeenDao().byId(current.authorPubkey, seenId)?.let { db.reportSeenDao().upsert(it.copy(isPrivate = true)) }
            enqueue(
                OutboxJobType.PUBLISH_PRIVATE_REPORT,
                null,
                privateReportPayload(
                    reportId = current.id,
                    to = current.targetPubkey,
                    address = current.targetAddress,
                    eventId = current.targetEventId,
                    type = dev.forgesworn.skative.protocol.ReportType.fromTag(current.type) ?: dev.forgesworn.skative.protocol.ReportType.OTHER,
                    note = current.note,
                    withdrawn = false,
                    atSeconds = current.createdAt / 1000,
                ),
            )
        }
    }

    /**
     * Gift-wraps a private report, or its withdrawal, to the item's author and
     * nowhere else (report abuse v1a, decision 3). Everything is in the payload,
     * with the rumor's time chosen at queue time, so a retry is the same rumor.
     * An active report whose row is gone was withdrawn before it went: nothing
     * to send (the withdrawal job does its own).
     */
    private suspend fun publishPrivateReportRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad private report job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val reportId = field("reportId") ?: throw IOException("that job names no report")
        val to = field("to") ?: throw IOException("that job names no author")
        val withdrawn = field("withdrawn") == "true"
        if (!withdrawn) {
            val row = db.myReportDao().byId(reportId) ?: return
            // An edit since this was queued (a later time, or a turn to public) supersedes it: send nothing.
            val queuedAt = field("at")?.toLongOrNull()
            if (!row.isPrivate || (queuedAt != null && row.createdAt / 1000 != queuedAt)) return
        }
        val report = dev.forgesworn.skative.protocol.PrivateReport(
            id = reportId,
            authorPubkey = to,
            address = field("address"),
            eventId = if (field("address") == null) field("eventId") else null,
            type = dev.forgesworn.skative.protocol.ReportType.fromTag(field("type")) ?: dev.forgesworn.skative.protocol.ReportType.OTHER,
            withdrawn = withdrawn,
            note = payload["note"]?.jsonPrimitive?.content.orEmpty(),
        )
        val at = field("at")?.toLongOrNull() ?: (now() / 1000)
        val wrap = Nip59.wrap(report.toUnsigned(at), signers.requireSigner(), to, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /** Gift-wraps "ask for a second look" to the reporter, and nowhere else. */
    private suspend fun publishSecondLookRumor(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad second look job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val to = field("to") ?: throw IOException("that job names no reporter")
        val ask = dev.forgesworn.skative.protocol.SecondLook(
            id = field("id") ?: throw IOException("that job names no report"),
            address = field("address"),
            eventId = if (field("address") == null) field("eventId") else null,
            message = payload["message"]?.jsonPrimitive?.content.orEmpty(),
        )
        val at = field("at")?.toLongOrNull() ?: (now() / 1000)
        val wrap = Nip59.wrap(ask.toUnsigned(at), signers.requireSigner(), to, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Writes the id of the kind 1984 that went out onto its row.
     *
     * If the row is gone the rider withdrew it while it was going out: the row
     * is gone, but the event is not, so the kind 5 is queued here. A withdraw
     * that runs first sees no id and queues nothing, and this finds no row and
     * queues it; one that runs after sees the id and queues it itself. Either
     * order gives one deletion, never none.
     */
    internal suspend fun recordReportSent(reportId: String, eventId: String, queuedAt: Long? = null) {
        db.withTransaction {
            val row = db.myReportDao().byId(reportId)
            // Gone (withdrawn), turned private, or edited since this job was queued: the event just sent is not the
            // report's any more, and nothing else would take it down.
            val superseded = row == null || row.isPrivate || (queuedAt != null && row.createdAt / 1000 != queuedAt)
            if (superseded) withdrawReport(reportId, eventId) else db.myReportDao().setEventId(reportId, eventId)
        }
    }

    /** The NIP-09 for a withdrawn report (the [withdrawSpotFlagEvent] shape: the row is already gone). */
    private suspend fun withdrawReportEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad report job")
        val eventId = payload["eventId"]?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) } ?: return
        val request = signers.requireSigner().sign(
            UnsignedEvent(
                kind = 5,
                createdAt = now() / 1000,
                tags = listOf(
                    listOf("e", eventId),
                    listOf("k", dev.forgesworn.skative.protocol.Nip56Report.KIND.toString()),
                ),
                content = "Withdrawn from Skative",
            ),
        )
        val results = pool.publish(request)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    // ---- events (decisions v0.2 section 13) --------------------------------

    private fun addressOf(job: OutboxJob): String {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad event job")
        return payload["address"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that event job names no event")
    }

    /**
     * Signs and publishes the event as the database holds it now.
     *
     * Built from the row rather than from the job payload, exactly as a spot
     * record is, so a picture uploaded while the publish was queued is in the
     * event when it finally goes out rather than needing a second one.
     */
    private suspend fun publishCalendarEvent(address: String) {
        val row = db.eventDao().byAddress(address) ?: throw IOException("that event is gone")
        // §4/§21c at the send, as [publishRsvpEvent] does: the identity may
        // have become a dependant while this waited for signal. The row stays
        // the host's own; it is just no longer on its way anywhere.
        if (!publicSharing.first()) {
            db.eventDao().upsert(row.copy(pending = false))
            return
        }
        val domain = row.toDomain() ?: throw IOException("that event's dates will not read")
        val signer = signers.requireSigner()
        val record = EventWire.toRecord(domain)
        val event = signer.sign(record.toUnsigned(row.createdAt))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        // Only what this step owns, on the row as it is now: the network step
        // above can take as long as the relays do, and an edit may have been
        // saved in that time. The copy that went out is marked sent only if it
        // is still the row's own; a newer row is left entirely alone (its own
        // queued publish sends it) and a row that is gone stays gone.
        db.withTransaction {
            val current = db.eventDao().byAddress(address) ?: return@withTransaction
            if (current.createdAt == row.createdAt) {
                db.eventDao().upsert(
                    current.copy(eventId = event.id, eventJson = event.toCompactJson(), pending = false),
                )
            }
        }
    }

    private suspend fun publishRsvpEvent(address: String) {
        // §21c again, at the moment it would actually leave the phone.
        // `EventsRepository.rsvp` asks at the tap, which is where the row and
        // the screen's answer are decided; this closes the window in which an
        // identity becomes a dependant between the tap and the send -- the
        // queue can wait overnight for signal, and a guardian can pair a
        // device in that time. "A child's RSVP is never published" is a rule
        // about what leaves, so it is checked where things leave.
        if (!rsvpPublishing.first()) {
            db.rsvpDao().mine(address, signers.requireSigner().pubkeyHex.lowercase())
                ?.let { db.rsvpDao().upsert(it.copy(pending = false)) }
            return
        }
        val signer = signers.requireSigner()
        val me = signer.pubkeyHex.lowercase()
        val row = db.rsvpDao().mine(address, me) ?: return
        val answer = RsvpAnswer.fromTag(row.status) ?: throw IOException("unknown RSVP status")
        // The host is named so they can find the answers to their own event.
        // Taken from the event row where we have it, and simply omitted where
        // we do not: an `a` tag is enough for a head count.
        val host = db.eventDao().byAddress(address)?.authorPubkey
        val event = signer.sign(EventWire.toRsvp(address, answer, host, row.note).toUnsigned(row.createdAt))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        db.rsvpDao().upsert(row.copy(eventId = event.id, pending = false))
    }

    /**
     * Publishes a verified owner's word that an event at their spot is off
     * (§18i.2).
     *
     * In the clear and signed by the owner, which is what makes it worth
     * anything: another device checks the signer against the spot's verified
     * owners before it strikes a single line through anything.
     *
     * Nothing here deletes or edits the event it is about. §18i is explicit --
     * the cancellation ranks above the crawler's copy "without touching its
     * signature" -- and a kind 5 signed by us over somebody else's addressable
     * event would be a request a relay is entitled to ignore anyway.
     */
    private suspend fun publishEventCancellationEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad cancel job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val address = field("address") ?: throw IOException("that job names no event")
        if (!publicSharing.first()) return // §4/§21c at the send, as [publishRsvpEvent]
        val signer = signers.requireSigner()
        val owner = field("owner")
        if (owner != null && !signer.pubkeyHex.equals(owner, ignoreCase = true)) {
            throw IOException("that cancellation was made as another identity; switch back to publish it")
        }
        val revoked = payload["revoked"]?.jsonPrimitive?.boolean ?: false
        val record = EventCancellation(eventAddress = address, reason = field("reason"), revoked = revoked)
        val event = signer.sign(record.toUnsigned(now() / 1000))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * §21d's "coaches here" and "coached me", signed and sent.
     *
     * Two types, one handler, because the only difference between them is who
     * is entitled to sign -- and that is not decided here. It is checked
     * against the ownership table before the job is queued
     * (`CoachesRepository.attestCoachesAt`), and it is checked again by every
     * device that reads the result, because a signature is the only thing a
     * stranger can check. What this does enforce is that the identity that
     * asked is the identity that signs.
     */
    private suspend fun publishCoachAttestationEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad coach job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val type = field("type") ?: throw IOException("that job names no attestation type")
        val coach = field("coach") ?: throw IOException("that job names no coach")
        val spot = field("spot") ?: throw IOException("that job names no spot")
        val signer = signers.requireSigner()
        val author = field("author")
        if (author != null && !signer.pubkeyHex.equals(author, ignoreCase = true)) {
            throw IOException("that attestation was made as another identity; switch back to publish it")
        }
        val note = field("note").orEmpty()
        val unsigned = when (type) {
            CoachAttestations.TYPE_COACHES_AT ->
                CoachesAt(coachPubkey = coach, spotId = spot, note = note).toUnsigned(now() / 1000)

            CoachAttestations.TYPE_COACHED_BY ->
                CoachedBy(coachPubkey = coach, spotId = spot, note = note).toUnsigned(now() / 1000)

            // A qualification or a DBS comes from the verifier's laptop or it
            // does not exist (§21d), so a phone that finds one queued here is
            // a phone that has been asked to forge one.
            else -> throw IOException("a phone does not issue a $type")
        }
        val event = signer.sign(unsigned)
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        runCatching { coaches()?.ingest(event) }
    }

    private suspend fun withdrawCalendarEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad event job")
        val address = payload["address"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no event")
        val kind = payload["kind"]?.jsonPrimitive?.content?.toIntOrNull() ?: SkativeKinds.EVENT_DATE
        val eventId = payload["eventId"]?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) }
        val signer = signers.requireSigner()
        val request = signer.sign(
            UnsignedEvent(
                kind = SkativeKinds.DELETION,
                createdAt = now() / 1000,
                tags = buildList {
                    add(listOf("a", address))
                    eventId?.let { add(listOf("e", it)) }
                    add(listOf("k", kind.toString()))
                },
                content = "Called off",
            ),
        )
        val results = pool.publish(request)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    private suspend fun withdrawRsvpEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad rsvp job")
        val eventId = payload["eventId"]?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) }
            ?: throw IOException("that job names no answer")
        val signer = signers.requireSigner()
        val request = signer.sign(
            UnsignedEvent(
                kind = SkativeKinds.DELETION,
                createdAt = now() / 1000,
                tags = listOf(
                    listOf("e", eventId),
                    listOf("k", SkativeKinds.RSVP.toString()),
                ),
                content = "Withdrawn from Skative",
            ),
        )
        val results = pool.publish(request)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Uploads an event's picture in the clear and republishes the event.
     *
     * Nothing here is encrypted: a jam poster is a poster, and a key would
     * only mean nobody could see what is on.
     */
    private suspend fun uploadEventImageBlob(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad image job")
        val address = payload["address"]?.jsonPrimitive?.content ?: throw IOException("that job names no event")
        val file = File(payload["path"]?.jsonPrimitive?.content.orEmpty())
        val row = db.eventDao().byAddress(address) ?: throw IOException("that event is gone")
        // §4/§21c: nothing of a dependant's event goes up, its picture included.
        if (!publicSharing.first()) return
        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()
        progress(10)
        // The upload is skipped when the row already names this very file's
        // blob, and the cache copy is deleted only once the republish has
        // returned. It used to be the other way round: the file was deleted
        // between the upload and the publish, so relays that were unreachable
        // at that last step failed the job -- and every retry then died at
        // "that picture is no longer on the device", four more times, and then
        // FAILED. The blob was on Blossom and the url was on the row, and the
        // event on the relays never got its picture until the rider happened
        // to edit the event again for some unrelated reason.
        val hash = file.takeIf { it.exists() }?.inputStream()?.use { BlossomAuth.sha256(it) }
        val alreadyUp = row.image?.let { BlossomAuth.hashFromUrl(it) }
        var image: String? = null
        if (alreadyUp == null || alreadyUp != hash) {
            if (hash == null) throw IOException("that picture is no longer on the device")
            val blob = blossom.upload(file, "image/jpeg", signer, server, "Publish a picture of a skate event")
            image = blob.url
        }
        // The row is read again, because the upload can take minutes and the
        // rider may have edited, or withdrawn, the event in that time: the
        // picture goes onto the row as it is now, and nothing else on it
        // changes but the `created_at`. Strictly newer than the publish just
        // before this one -- both were signed at the row's `created_at`, so on
        // a relay they tie and the lower id wins, which can be the copy with no
        // picture.
        val stillThere = db.withTransaction {
            val current = db.eventDao().byAddress(address) ?: return@withTransaction false
            db.eventDao().upsert(
                current.copy(
                    image = image ?: current.image,
                    createdAt = nextCreatedAt(now(), current.createdAt),
                    pending = true,
                ),
            )
            true
        }
        if (!stillThere) {
            runCatching { file.delete() }
            return
        }
        progress(70)
        publishCalendarEvent(address)
        runCatching { file.delete() }
        progress(100)
    }

    // ---- spots (decisions v0.2 section 12) --------------------------------

    private fun spotIdOf(job: OutboxJob): String {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad spot job")
        return payload["spotId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that spot job names no spot")
    }

    /**
     * Signs and publishes the spot record as the database holds it now.
     *
     * Built from the row rather than from the job payload so that a photo
     * uploaded while the publish was queued is in the record when it finally
     * goes out, rather than needing a second one.
     */
    private suspend fun publishSpotRecord(spotId: String) {
        val row = db.spotDao().byId(spotId) ?: throw IOException("that spot is gone")
        // §4/§21c at the send, as [publishRsvpEvent]: `SpotsRepository` asks
        // at the tap, and this closes the window between the tap and the send.
        if (!publicSharing.first()) return
        val photos = db.spotPhotoDao().forSpot(spotId).map { it.url }
        val signer = signers.requireSigner()
        val record = SpotWire.toRecord(row.toDomain(photos))
        val event = signer.sign(record.toUnsigned(now() / 1000))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        db.spotRecordDao().upsert(
            dev.forgesworn.skative.data.db.SpotRecordEntity(
                spotId = spotId,
                authorPubkey = signer.pubkeyHex.lowercase(),
                eventId = event.id,
                eventJson = event.toCompactJson(),
                createdAt = event.createdAt,
                receivedAt = now(),
            ),
        )
    }

    /**
     * NIP-09 for the rider's own kind 30581.
     *
     * The `a` tag names the coordinate, which is how a deletion request
     * reaches every version of an addressable event rather than only the one
     * whose id happens to be to hand. As with a claim, a relay may keep it and
     * other clients may already have it -- the wording says "asked", not
     * "deleted".
     */
    private suspend fun withdrawSpotRecord(spotId: String) {
        val signer = signers.requireSigner()
        val address = "${SkativeSpot.KIND}:${signer.pubkeyHex}:$spotId"
        val request = signer.sign(
            UnsignedEvent(
                kind = 5,
                createdAt = now() / 1000,
                tags = listOf(
                    listOf("a", address),
                    listOf("k", SkativeSpot.KIND.toString()),
                ),
                content = "Withdrawn from Skative",
            ),
        )
        val results = pool.publish(request)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        // Belt and braces: `SpotsRepository.withdrawRecord` deletes the row as
        // it queues this, because leaving it until a relay answered let the
        // rider's own withdrawn record go on winning the merge. A job queued
        // by a build from before that still finds a row here.
        db.spotRecordDao().delete(spotId, signer.pubkeyHex.lowercase())
    }

    /**
     * Signs and publishes an ownership claim.
     *
     * Nothing here re-checks the domain: the check that matters happened on
     * the claim screen, against a website the spot already carried, and every
     * reader re-does it for themselves on receipt anyway. This job's only duty
     * is to get the signed statement onto a relay.
     */
    private suspend fun publishSpotOwnershipEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad ownership job")
        val spotId = payload["spotId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no spot")
        val domain = payload["domain"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no domain")
        if (!publicSharing.first()) return // §4/§21c at the send, as [publishRsvpEvent]
        val signer = signers.requireSigner()
        val event = signer.sign(OwnershipClaim(spotId = spotId, domain = domain).toUnsigned(now() / 1000))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    private suspend fun publishSpotFlagReplyEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad reply job")
        val replyId = payload["replyId"]?.jsonPrimitive?.content ?: throw IOException("that job names no reply")
        val row = db.spotFlagReplyDao().byId(replyId) ?: return
        if (!publicSharing.first()) return // §4/§21c at the send, as [publishRsvpEvent]
        val signer = signers.requireSigner()
        val reply = SpotFlagReply(
            flagEventId = row.flagEventId,
            spotAddress = "${SkativeSpot.KIND}:${signer.pubkeyHex}:${row.spotId}",
            note = row.note,
        )
        val event = signer.sign(reply.toUnsigned(row.createdAt))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        val published = row.copy(id = SpotFlagRows.rowId(row.id, event.id), eventId = event.id)
        if (published.id != row.id) db.spotFlagReplyDao().delete(row.id)
        db.spotFlagReplyDao().upsert(published)
    }

    private suspend fun withdrawSpotFlagEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad flag job")
        val flagId = payload["flagId"]?.jsonPrimitive?.content ?: throw IOException("that job names no flag")
        val eventId = payload["eventId"]?.jsonPrimitive?.content?.takeIf { EVENT_ID.matches(it) }
        if (eventId != null) {
            val signer = signers.requireSigner()
            val request = signer.sign(
                UnsignedEvent(
                    kind = 5,
                    createdAt = now() / 1000,
                    tags = listOf(
                        listOf("e", eventId),
                        listOf("k", SpotFlag.KIND.toString()),
                    ),
                    content = "Withdrawn from Skative",
                ),
            )
            val results = pool.publish(request)
            if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        }
        db.spotFlagDao().delete(flagId)
    }

    private suspend fun publishSpotFlagEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad flag job")
        val flagId = payload["flagId"]?.jsonPrimitive?.content ?: throw IOException("that job names no flag")
        val row = db.spotFlagDao().byId(flagId) ?: return
        if (!publicSharing.first()) return // §4/§21c at the send, as [publishRsvpEvent]
        val spot = db.spotDao().byId(row.spotId)
        val signer = signers.requireSigner()
        val flag = SpotFlag(
            // The address names the flagged spot under whoever's record the
            // rider was looking at; the rider's own pubkey is only the fallback
            // for a spot nobody has published yet.
            spotAddress = row.spotAddress,
            reason = SpotFlagReason.fromTag(row.reason) ?: throw IOException("unknown flag reason"),
            note = row.note,
            geohash = spot?.geohash,
        )
        val event = signer.sign(flag.toUnsigned(row.createdAt))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        // Re-keyed to the event id: the relay will deliver this same flag back
        // to us, and without this it would arrive as a second row.
        val published = row.copy(
            id = SpotFlagRows.rowId(row.id, event.id),
            eventId = event.id,
            eventJson = event.toCompactJson(),
        )
        if (published.id != row.id) db.spotFlagDao().delete(row.id)
        db.spotFlagDao().upsert(published)
    }

    /**
     * Uploads a photo of a spot in the clear and republishes the record.
     *
     * Nothing here is encrypted: a skatepark is a public place, the photo is
     * of the park and not of the rider, and a key would only mean the next
     * person to stand there could not see what they were looking for (§12).
     */
    private suspend fun uploadSpotPhotoBlob(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad photo job")
        val spotId = payload["spotId"]?.jsonPrimitive?.content ?: throw IOException("that job names no spot")
        val file = File(payload["path"]?.jsonPrimitive?.content.orEmpty())
        // §4/§21c: a dependant's spot record does not go out, so neither does its photo.
        if (!publicSharing.first()) return
        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()
        progress(10)
        // [uploadEventImageBlob]'s rule, for the same reason: the upload is
        // skipped on a retry that already has the blob, and the cache copy is
        // deleted only after the record naming it has actually gone out. It
        // used to be deleted in between, so a publish that failed at the
        // relays could never succeed on any retry -- each one died at "that
        // photo is no longer on the device" until the job FAILED, leaving the
        // photo on Blossom, the url on the row, and the spot record on the
        // relays with no picture in it.
        val hash = file.takeIf { it.exists() }?.inputStream()?.use { BlossomAuth.sha256(it) }
        val alreadyUp = hash != null && db.spotPhotoDao().forSpot(spotId).any { it.sha256 == hash }
        if (!alreadyUp) {
            if (hash == null) throw IOException("that photo is no longer on the device")
            val blob = blossom.upload(file, "image/jpeg", signer, server, "Publish a photo of a skate spot")
            db.spotPhotoDao().upsert(
                dev.forgesworn.skative.data.db.SpotPhotoEntity(
                    spotId = spotId,
                    url = blob.url,
                    sha256 = blob.sha256,
                    authorPubkey = signer.pubkeyHex.lowercase(),
                    addedAt = now(),
                ),
            )
        }
        progress(70)
        publishSpotRecord(spotId)
        runCatching { file.delete() }
        progress(100)
    }

    /**
     * Uploads a Friends claim's sticker under the key the clip already went
     * out with (§20b).
     *
     * The same key and not a fresh one: the friends holding the wrap were
     * given exactly one, and a picture encrypted under a second is a picture
     * none of them can open. Null when there is no sticker on the device,
     * which is a claim with no picture rather than a failure.
     */
    private suspend fun uploadFriendSticker(
        claimId: String,
        stickerFile: File?,
        key: ByteArray,
        server: String,
    ): String? {
        val sticker = stickerFile ?: return null
        val encrypted = encryptToCache(sticker, key, "$claimId-sticker.skcl")
        return blossom.upload(
            encrypted,
            "image/jpeg",
            signers.requireSigner(),
            server,
            "Publish an encrypted Skative sticker",
        ).also { runCatching { encrypted.delete() } }.url
    }

    /**
     * Refuses a Public share by an identity a guardian manages (§4).
     *
     * An exception rather than a silent no-op, and the message is the reason:
     * the caller shows it, so a rider who somehow reaches this is told what
     * happened and who can change it rather than watching a tap do nothing.
     */
    private suspend fun requirePublicAllowed(visibility: Visibility) {
        if (visibility != Visibility.PUBLIC) return
        if (publicSharing.first()) return
        throw IOException(PUBLIC_REFUSED)
    }

    /**
     * Whether a queued Public job may go ahead, asked when it runs (§4).
     *
     * A closed gate is only an answer once My Signet's word on this device
     * has been read since this sign-in (review A P2-6, D P2-1). Before that
     * the stage is closed simply because nothing has been read yet -- an
     * adult on a cold start -- and treating that as "no" completed the job
     * having published nothing, with the clip still saying Public. So an
     * unread stage is a wait: the job goes back in the queue, its attempts
     * untouched, the way a public report waits ([reporterStageKnown] is the
     * same read).
     */
    private suspend fun publicGateOpen(): Boolean {
        // The wait costs no attempt and is retried on the next pass, and the
        // job's line says why it is waiting (review W P3-2).
        if (!reporterStageKnown()) {
            throw NoNetworkYet(
                "waiting for My Signet's word on this device",
                reason = PUBLIC_STAGE_UNREAD,
            )
        }
        return publicSharing.first()
    }

    /** Whether the train is still there and still at [tier], read afresh; [stillWanted] for a train. */
    private suspend fun trainStillWanted(trainId: String, tier: Visibility): Boolean =
        db.trainDao().byId(trainId)?.train?.visibility == tier.name

    /** The claim's tier as the database holds it now, or null if it is gone. */
    private suspend fun storedTier(claimId: String): Visibility? =
        db.claimPublicationDao().byId(claimId)?.visibility
            ?.let { name -> Visibility.entries.firstOrNull { it.name == name } }

    /**
     * Whether a publish at [tier] is still the thing the rider wants, read
     * afresh.
     *
     * Called immediately before anything is signed rather than only at the top
     * of the job. [PublishGate.superseded] cannot help here -- a running job is
     * deliberately left alone, there being nothing to cancel mid-upload -- so
     * this is the whole of the protection for the minutes an upload takes.
     *
     * Stricter than [PublishGate.shouldPublish] on purpose: a rider who moved
     * a Public publish to Friends mid-upload gets a *new* job for the new tier,
     * and this one finishing anyway would put the clear copy out regardless.
     */
    private suspend fun stillWanted(claimId: String, tier: Visibility): Boolean {
        val now = storedTier(claimId)
        return PublishGate.shouldPublish(now) && now == tier
    }

    private suspend fun publishClaim(job: OutboxJob, progress: suspend (Int) -> Unit) {
        val claimId = job.claimId ?: throw IOException("this job has no claim")
        // The tier as the database holds it *now*, not as the job was queued
        // with: the rider may have tapped Private while this job was waiting
        // for signal, or while a previous attempt was mid-upload.
        val stored = storedTier(claimId)
        if (!PublishGate.shouldPublish(stored)) {
            // Not a failure: nothing went wrong, the rider changed their mind.
            progress(100)
            return
        }
        val visibility = stored ?: return
        // Queued for one tier, never a publish of another. A job that was
        // running at a tier change and failed comes back ahead of the
        // withdrawal that tap queued; reading only the row, it would publish
        // the new tier before that withdrawal ran (review W P2-1, P2-3). The
        // tier just tapped has a job of its own behind the withdrawal.
        val asked = UnpublishPlan.publishTier(job.payload)
        if (asked != null && asked != visibility) {
            progress(100)
            return
        }
        val detail = scrapbook.claim(claimId) ?: throw IOException("that claim is gone")
        if (visibility == Visibility.PUBLIC) {
            val captured = runCatching { json.parseToJsonElement(job.payload).jsonObject["withdrawNoteId"]?.jsonPrimitive?.content }.getOrNull()
            val liveNote = db.claimPublicationDao().byId(claimId)?.noteEventId
            // An earlier pass of this job may have withdrawn it already
            // (`withdrawNote` clears the column on success): not asked for
            // again on every pass while the job waits (review W P3-1).
            val noteId = if (captured != null) {
                captured.takeIf { it == liveNote }
            } else {
                liveNote?.takeIf { !detail.claim.postToNostrFeed }
            }
            if (noteId != null) withdrawNote(claimId, noteId)
            // After the note's withdrawal, which is never gated; before any upload.
            if (!publicGateOpen()) { progress(100); return }
        }
        val clip = detail.clip ?: throw IOException("that claim has no clip to publish")
        val stickerFile = media.stickerFile(clip.id).takeIf { it.exists() }
        val signer = signers.requireSigner()
        val server = settings.blossomServer.first()
        val spot = detail.claim.spotId?.let { id -> scrapbook.spot(id) }

        progress(5)
        // A Friends re-share of an unchanged clip reuses its blob and never
        // touches the file, so a §42 cut is only made when something will
        // actually go up.
        val friendsReuse = if (visibility == Visibility.FRIENDS) {
            PublishGate.reusableBlob(db.claimPublicationDao().byId(claimId), clip.sha256)
                ?.takeIf { !it.blobSha256.equals(clip.sourceBlobSha256, ignoreCase = true) }
        } else {
            null
        }
        val (clipFile, isCut) = if (friendsReuse != null) {
            File(clip.filePath) to false
        } else {
            shareableClipFile(clip, claimId)
        }
        try {
        when (visibility) {
            Visibility.PUBLIC -> {
                // The clear blobs a Public publish that still stands points
                // at, read before this attempt writes over the row. A
                // republish of an unchanged clip uploads the very same hash,
                // and abandoning it must not delete what the live events
                // still name (review 0.5.2, low): the rider's own withdrawal
                // takes those, if and when they ask for one.
                val standing = db.claimPublicationDao().byId(claimId)
                    ?.takeIf { it.publishedAt != null && it.contentKeyHex == null }
                    ?.let { published -> UnpublishPlan.allBlobs(published).map { it.hash.lowercase() }.toSet() }
                    .orEmpty()
                val clipBlob = blossom.upload(clipFile, "video/mp4", signer, server, "Publish a Skative clip")
                // Written down the moment the upload returns, before anything
                // else can fail: a plaintext clip on Blossom that no row names
                // is one no Private, Delete or Cancel can ever take back. No
                // key beside it, so it can never be mistaken for a Friends
                // ciphertext (`PublishGate.reusableBlob` needs one).
                recordClearBlob(claimId, clipBlob.sha256, clipBlob.url, null, clip.sha256, server)
                progress(55)
                val stickerBlob = stickerFile?.let {
                    blossom.upload(it, "image/jpeg", signer, server, "Publish a Skative sticker")
                }
                if (stickerBlob != null) recordClearBlob(claimId, clipBlob.sha256, clipBlob.url, stickerBlob.url, clip.sha256, server)
                progress(70)
                // The tier again, and this time it is the one that matters. A
                // 40 MB clip is minutes of upload, and the rider can tap
                // Private -- or Delete -- in the middle of it. The check
                // before the upload cannot see that; this one can, and it is
                // the last moment before anything is signed. The blobs that
                // went up in the clear go straight back down, because nothing
                // will ever name them again and a plaintext clip of a rider at
                // a named park is exactly what "private" has to mean.
                if (!stillWanted(claimId, Visibility.PUBLIC) || !publicSharing.first()) {
                    deleteClearBlobs(
                        listOfNotNull(
                            UnpublishPlan.BlobTarget(clipBlob.sha256, server),
                            stickerBlob?.let { UnpublishPlan.BlobTarget(it.sha256, server) },
                        ).filterNot { it.hash.lowercase() in standing },
                    )
                    // They are gone, so the row stops naming them -- unless a
                    // publish the rider has not withdrawn still stands on it.
                    if (db.claimPublicationDao().byId(claimId)?.publishedAt == null) {
                        db.claimPublicationDao().setBlob(claimId, null, null, null, null, null)
                    }
                    progress(100)
                    return
                }
                val wire = ClaimMapping.toWire(
                    claim = detail.claim.copy(visibility = Visibility.PUBLIC),
                    clip = clip,
                    spot = spot,
                    blobHash = clipBlob.sha256,
                    blobUrls = listOf(clipBlob.url),
                    stickerUrl = stickerBlob?.url,
                    brandNames = brandNames(detail.claim.brandIds),
                    // §3: naming somebody else's key in the open is theirs to
                    // agree to, so the credit goes out only once they have
                    // said themselves that they filmed it. Read here, at the
                    // last moment before signing, for the reason the tier is:
                    // the confirmation can arrive while the upload runs.
                    filmerConfirmed = filmerConfirmed(detail.claim, signer.pubkeyHex),
                )
                val event = signer.sign(wire.toUnsigned(now() / 1000))
                // Before it can reach a relay, not after one answers: an event
                // that went out and was never acknowledged is still one a
                // later Private or Cancel has to be able to name. `publishedAt`
                // stays as it was, so the row reads "sent, unconfirmed".
                if (!stillWanted(claimId, Visibility.PUBLIC) || !publicSharing.first()) { progress(100); return }
                db.claimPublicationDao().setSentEventId(claimId, event.id)
                val results = pool.publish(event)
                if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
                progress(90)
                recordPublication(
                    claimId,
                    Visibility.PUBLIC,
                    event,
                    clipBlob.sha256,
                    clipBlob.url,
                    stickerBlob?.url,
                    publishedClipSha256 = clip.sha256,
                    blobServer = server,
                    stickerServer = stickerBlob?.let { server },
                )
                // The second half of §14's "published twice": the same clip as
                // an ordinary Nostr video, so every other client shows it.
                // Recorded before the network answers, because an event that
                // reached one relay and not another is still an event the
                // rider must be able to withdraw.
                val sentVideo = publishVideo(
                    claimId = claimId,
                    claim = detail.claim,
                    clip = clip,
                    source = detail.source,
                    videoUrl = clipBlob.url,
                    blobSha256 = clipBlob.sha256,
                    imageUrl = stickerBlob?.url,
                )
                val sentNote = publishNote(claimId, detail.claim, clip, detail.source, clipBlob.url, clipBlob.sha256, stickerBlob?.url)
                // Deleted while this was on its way (review A P3-2): every id
                // written above went on a row that is no longer there, and the
                // delete's own withdrawal was captured before they existed.
                // Withdrawn now, by a job that carries them itself.
                if (db.claimPublicationDao().byId(claimId) == null) {
                    val sent = dev.forgesworn.skative.data.db.ClaimPublication(
                        id = claimId,
                        visibility = Visibility.PUBLIC.name,
                        publishedAt = null,
                        nostrEventJson = null,
                        nostrEventId = event.id,
                        blobSha256 = clipBlob.sha256,
                        blobUrl = clipBlob.url,
                        stickerUrl = stickerBlob?.url,
                        videoEventId = sentVideo?.first,
                        videoKind = sentVideo?.second,
                        noteEventId = sentNote,
                        blobServer = server,
                        stickerServer = stickerBlob?.let { server },
                    )
                    enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, UnpublishPlan.payload(claimId, sent))
                }
                progress(95)
            }

            Visibility.FRIENDS -> {
                val recipients = (friends.privateRecipients() + signer.pubkeyHex).distinct()
                if (recipients.size <= 1) {
                    throw IOException("Add someone to Kin in My Signet before sharing a private clip.")
                }
                // Re-sharing an unchanged clip -- after a re-tag, or after
                // adding a friend -- must reuse the blob it already has. A new
                // key means a new nonce, a new blob hash, a new content hash,
                // and every vouch already given silently orphaned.
                // Never the whole train an accepted §42 offer came as: that
                // blob and key are the filmer's to share, not this claim's.
                val reuse = friendsReuse
                val key = reuse?.let { keyBytes(it.contentKeyHex) } ?: ClipCrypto.randomKey()
                val blobHash: String
                val blobUrl: String
                val stickerUrl: String?
                val blobServer: String?
                val stickerServer: String?
                if (reuse != null) {
                    // Where the reused blobs went, as the row recorded it.
                    val reused = db.claimPublicationDao().byId(claimId)
                    blobServer = reused?.blobServer
                    blobHash = reuse.blobSha256
                    blobUrl = reuse.blobUrl
                    // The clip blob stands and the picture may not. Re-cutting
                    // a sticker does not move the clip's sha256, so the reuse
                    // above is right -- a fresh nonce would orphan every vouch
                    // -- but the row's `stickerUrl` was cleared by the re-cut
                    // (`ClipViewModel.saveSticker`) precisely so the old frame
                    // would not go back out. Republishing with *no* picture is
                    // not what that asked for: the new one goes up, encrypted
                    // under the key the friends already hold.
                    stickerUrl = reuse.stickerUrl ?: uploadFriendSticker(
                        claimId = claimId,
                        stickerFile = stickerFile,
                        key = key,
                        server = server,
                    )
                    stickerServer = if (stickerUrl == reuse.stickerUrl) reused?.stickerServer else stickerUrl?.let { server }
                    if (stickerUrl != reuse.stickerUrl) {
                        db.claimPublicationDao().setBlob(
                            id = claimId,
                            blobSha256 = blobHash,
                            blobUrl = blobUrl,
                            stickerUrl = stickerUrl,
                            contentKeyHex = keyHex(key),
                            publishedClipSha256 = clip.sha256,
                            blobServer = blobServer,
                            stickerServer = stickerServer,
                        )
                    }
                    progress(60)
                } else {
                    val encryptedClip = encryptToCache(clipFile, key, "$claimId-clip.skcl")
                    progress(20)
                    // The blob is ciphertext, but it is announced with the
                    // plaintext's media type: Blossom servers reject
                    // application/octet-stream (primal answers 415), and the
                    // type is only a transport hint -- the blob is addressed by
                    // hash and decrypted before anything tries to play it.
                    val clipBlob = blossom.upload(
                        encryptedClip,
                        "video/mp4",
                        signer,
                        server,
                        "Publish an encrypted Skative clip",
                    )
                    progress(50)
                    val stickerBlob = stickerFile?.let { sticker ->
                        val encryptedSticker = encryptToCache(sticker, key, "$claimId-sticker.skcl")
                        blossom.upload(
                            encryptedSticker,
                            "image/jpeg",
                            signer,
                            server,
                            "Publish an encrypted Skative sticker",
                        ).also { encryptedSticker.delete() }
                    }
                    encryptedClip.delete()
                    blobHash = clipBlob.sha256
                    blobUrl = clipBlob.url
                    stickerUrl = stickerBlob?.url
                    blobServer = server
                    stickerServer = stickerBlob?.let { server }
                    progress(60)
                    // Recorded before a single wrap goes out. Delivery is the
                    // half that fails, and an attempt that dies on the last
                    // friend must not throw away a clip it has already
                    // encrypted and uploaded.
                    db.claimPublicationDao().setBlob(
                        id = claimId,
                        blobSha256 = blobHash,
                        blobUrl = blobUrl,
                        stickerUrl = stickerUrl,
                        contentKeyHex = keyHex(key),
                        publishedClipSha256 = clip.sha256,
                        blobServer = blobServer,
                        stickerServer = stickerServer,
                    )
                }

                // The same last look as the Public branch, for the same
                // reason: encrypting and uploading a clip is minutes, and a
                // rider who tapped Private during them has said something the
                // job has to honour. The blob stays where it is -- it is
                // ciphertext addressed by a hash nobody has been given the key
                // to, and the row still names it for a re-share.
                if (!stillWanted(claimId, Visibility.FRIENDS)) {
                    progress(100)
                    return
                }
                val wire = ClaimMapping.toWire(
                    claim = detail.claim.copy(visibility = Visibility.FRIENDS),
                    clip = clip,
                    spot = spot,
                    blobHash = blobHash,
                    blobUrls = listOf(blobUrl),
                    stickerUrl = stickerUrl,
                    brandNames = brandNames(detail.claim.brandIds),
                )
                val rumor = ClipCrypto.wrapKeyForFriend(
                    claim = wire,
                    contentKey = key,
                    blobHash = blobHash,
                    createdAt = now() / 1000,
                )
                // Who this share goes to, written before a single wrap does
                // (review 0.5.2, M9): its withdrawal reaches every one of
                // them, whatever Kin looks like by then. A reused key is
                // already held by whoever the earlier share went to.
                val earlier = if (reuse != null) db.claimPublicationDao().byId(claimId)?.sharedWith else null
                db.claimPublicationDao().setSharedWith(
                    claimId,
                    UnpublishPlan.joinRecipients(
                        UnpublishPlan.recipients(earlier) + recipients.filterNot { it.equals(signer.pubkeyHex, ignoreCase = true) },
                    ),
                )
                deliver(rumor, recipients, signer) { done ->
                    progress(60 + (35 * done / recipients.size))
                }
                recordPublication(
                    claimId = claimId,
                    visibility = Visibility.FRIENDS,
                    event = null,
                    // The rumor's id under our own key: what a vouch's `a` tag
                    // will name, since a Friends claim has no signed event.
                    address = wire.address(signer.pubkeyHex),
                    eventJson = rumor.toRumorJson(signer.pubkeyHex).toString(),
                    blobSha256 = blobHash,
                    blobUrl = blobUrl,
                    stickerUrl = stickerUrl,
                    contentKeyHex = keyHex(key),
                    publishedClipSha256 = clip.sha256,
                    blobServer = blobServer,
                    stickerServer = stickerServer,
                )
            }

            Visibility.PRIVATE -> Unit
        }
        } finally {
            // A §42 cut is a temporary copy; the claim's own file stays.
            if (isCut) runCatching { clipFile.delete() }
        }
        progress(100)
    }

    /**
     * The event to send for [build]'s content: the signed copy an earlier
     * attempt kept, when it is still exactly this content
     * ([reusableSigned]), else a fresh signature. A retry after a lost OK
     * then re-sends what a relay may already hold instead of a second event
     * (review 0.5.2, M7); a genuine edit is new content and is signed anew.
     */
    private suspend fun signedOnce(
        kept: String?,
        keptId: String?,
        signer: dev.forgesworn.skative.protocol.Signer,
        build: (createdAt: Long) -> UnsignedEvent,
    ): NostrEvent = reusableSigned(kept, keptId, signer.pubkeyHex, build) ?: signer.sign(build(now() / 1000))

    /** The clear blobs a Public attempt has uploaded so far, written before anything is signed. */
    private suspend fun recordClearBlob(
        claimId: String,
        blobSha256: String,
        blobUrl: String,
        stickerUrl: String?,
        clipSha256: String,
        server: String,
    ) = db.claimPublicationDao().setBlob(
        id = claimId,
        blobSha256 = blobSha256,
        blobUrl = blobUrl,
        stickerUrl = stickerUrl,
        contentKeyHex = null,
        publishedClipSha256 = clipSha256,
        blobServer = server,
        stickerServer = stickerUrl?.let { server },
    )

    /** Retry the captured note withdrawal before a still-Public publish. */
    private suspend fun withdrawNote(claimId: String, noteId: String) {
        if (!EVENT_ID.matches(noteId)) return
        val signer = signers.requireSigner()
        val deletion = signer.sign(UnsignedEvent(
            kind = SkativeKinds.DELETION, createdAt = now() / 1000,
            tags = listOf(listOf("e", noteId), listOf("k", SkativeKinds.TEXT_NOTE.toString())),
            content = "Unpublished from Skative",
        ))
        val results = pool.publish(deletion)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        if (db.claimPublicationDao().byId(claimId)?.noteEventId == noteId) {
            db.claimPublicationDao().setNotePublication(claimId, null)
        }
    }

    /**
     * Whether the opt-in note is still to go out: none yet, or one signed and
     * kept because no relay has acknowledged it (review 0.5.2, M7).
     */
    private suspend fun noteWanted(claimId: String): Boolean =
        stillWanted(claimId, Visibility.PUBLIC) && publicSharing.first() &&
            db.claimDao().byId(claimId)?.claim?.postToNostrFeed == true &&
            db.claimPublicationDao().byId(claimId)?.let { it.noteEventId == null || it.noteEventJson != null } == true

    private suspend fun publishNote(
        claimId: String,
        claim: dev.forgesworn.skative.core.Claim,
        clip: dev.forgesworn.skative.core.Clip,
        source: dev.forgesworn.skative.core.SourceVideo?,
        videoUrl: String,
        blobSha256: String?,
        imageUrl: String?,
    ): String? {
        // The note's id once it has been written down to send, else null.
        return runCatching {
            if (!noteWanted(claimId)) return null
            val signer = signers.requireSigner()
            fun noteAt(createdAt: Long): UnsignedEvent {
                val video = VideoMapping.toVideo(claim, clip, source, videoUrl, blobSha256, imageUrl, signer.pubkeyHex, createdAt)
                return dev.forgesworn.skative.protocol.NostrNote.fromClaim(video, ClaimMapping.wireOutcome(claim.outcome), createdAt)
            }
            // The note an earlier attempt signed and no relay acknowledged,
            // when it still says the same thing (review 0.5.2, M7).
            val kept = db.claimPublicationDao().byId(claimId)
            val event = signedOnce(kept?.noteEventJson, kept?.noteEventId, signer, ::noteAt)
            // My Signet approval can take time: policy and the rider's choice must still be open at send time.
            if (!noteWanted(claimId)) return null
            // Written down before it can reach a relay, so a lost OK leaves a
            // note a later Private can name. A note signed over content that
            // has changed since is asked down before its id is written over.
            val recorded = db.withTransaction {
                val older = db.claimPublicationDao().byId(claimId) ?: return@withTransaction false
                if (older.noteEventJson == null && older.noteEventId != null) return@withTransaction false
                older.noteEventId?.takeIf { it != event.id && EVENT_ID.matches(it) }?.let { id ->
                    enqueue(OutboxJobType.UNPUBLISH_CLAIM, null, UnpublishPlan.retiredVideo(claimId, id, SkativeKinds.TEXT_NOTE), signer.pubkeyHex)
                }
                db.claimPublicationDao().setSentNote(claimId, event.id, event.toCompactJson())
                true
            }
            if (!recorded) return null
            if (pool.anyAccepted(pool.publish(event))) db.claimPublicationDao().confirmNote(claimId, event.id)
            event.id
        }.onFailure { android.util.Log.w("Publisher", "Could not post the opt-in Nostr note", it) }.getOrNull()
    }

    /**
     * The NIP-71 video that goes out beside a Public kind 30580 (§14).
     *
     * A failure here does **not** fail the job. The claim is already on the
     * relays and the rider has been told so; throwing would retry the whole
     * publish, re-upload the blob and put a second 30580 out to fix a missing
     * video. So the video is best-effort. Its id and signed copy are written
     * before it is sent (review 0.5.2, M7), so one whose OK is lost can still
     * be withdrawn, and the next publish of the claim re-sends that same event
     * rather than signing a second; the copy goes once a relay takes it.
     */
    private suspend fun publishVideo(
        claimId: String,
        claim: dev.forgesworn.skative.core.Claim,
        clip: dev.forgesworn.skative.core.Clip,
        source: dev.forgesworn.skative.core.SourceVideo?,
        videoUrl: String,
        blobSha256: String?,
        imageUrl: String?,
    ): Pair<String, Int?>? {
        // A claim deleted between the 30580 and this is a claim with no row
        // left to write the video's id on -- so an event published here would
        // be one nothing on the phone could ever ask a relay to drop. The
        // 30580 is still withdrawable by its address; a NIP-71 video is not.
        // Returns the video's id and kind once it is written down to send.
        if (!stillWanted(claimId, Visibility.PUBLIC) || !publicSharing.first()) return null
        val signer = signers.requireSigner()
        val names = brandNames(claim.brandIds)
        fun videoAt(createdAt: Long) = VideoMapping.toVideo(
            claim = claim,
            clip = clip,
            source = source,
            videoUrl = videoUrl,
            blobSha256 = blobSha256,
            imageUrl = imageUrl,
            authorPubkey = signer.pubkeyHex,
            createdAt = createdAt,
            brandNames = names,
        )
        val video = videoAt(now() / 1000)
        // The video an earlier attempt signed and no relay acknowledged, when
        // it is still the same video (review 0.5.2, M7): a relay may hold it
        // already, and a second signature would be a second video.
        val kept = db.claimPublicationDao().byId(claimId)
        val event = runCatching {
            signedOnce(kept?.videoEventJson, kept?.videoEventId, signer) { at -> videoAt(at).toUnsigned(at) }
        }.getOrNull() ?: return null
        if (!stillWanted(claimId, Visibility.PUBLIC) || !publicSharing.first()) return null
        // Written down before it can reach a relay, not after one answers
        // (review 0.5.2, M7): a video whose OK is lost is still one a later
        // Private or Delete has to name. §1.7: an edit's new video supersedes
        // the older one, whose id this row is the only record of. The request
        // to drop it is queued *before* the id is overwritten, as a job of its
        // own that a refusal or a silent My Signet only delays (review A
        // P2-5). No claim id on the job: deleting the claim clears its queue,
        // and this id would go with it.
        val recorded = db.withTransaction {
            val older = db.claimPublicationDao().byId(claimId)
            if (older == null) return@withTransaction false // The caller captures a deleted claim.
            if (older.visibility != Visibility.PUBLIC.name) return@withTransaction false
            older.videoEventId?.takeIf { it != event.id && EVENT_ID.matches(it) }?.let { id ->
                enqueue(OutboxJobType.UNPUBLISH_CLAIM, null, UnpublishPlan.retiredVideo(claimId, id, older.videoKind), signer.pubkeyHex)
            }
            db.claimPublicationDao().setSentVideo(claimId, event.id, video.kind, event.toCompactJson())
            true
        }
        if (!recorded) return null
        // A video no relay took keeps its signed copy on the row, and the
        // next publish of this claim sends it again; one a relay took drops it.
        val accepted = runCatching { pool.anyAccepted(pool.publish(event)) }.getOrDefault(false)
        if (accepted) db.claimPublicationDao().confirmVideo(claimId, event.id)
        return event.id to video.kind
    }

    /**
     * Asks the relays to drop what was published of a claim, and Blossom to
     * drop the blobs that went with it (§9, §14).
     *
     * Nothing is cleared until a relay has said yes. The row is the only place
     * the 30580's id, the video's id and the blob hashes are written down, so
     * clearing it on a request that reached nobody destroys the very handles a
     * retry would need to name -- and, because the job would have completed,
     * there would be no retry. So a request no relay took throws, exactly as
     * [withdrawCalendarEvent] does, and the job goes back in the queue with
     * everything it needs still on the row.
     */
    private suspend fun unpublishClaim(job: OutboxJob) {
        // An edited Public clip's superseded video: `e` and `k`, never the
        // claim's address, which would take the live claim down too.
        if (UnpublishPlan.isRetiredVideo(job.payload)) {
            withdrawRetiredVideo(job)
            return
        }
        val claimId = job.claimId ?: return
        val published = db.claimPublicationDao().byId(claimId)
        // Read again now, for a payload too old to have left them out.
        val kept = protectedBlobs(claimId, published)
        // On the first run, what the publish in flight at the tap wrote is
        // folded in and saved, before anything can fail (review W P2-1/P2-2).
        val payload = UnpublishPlan.settle(job.payload, published, kept)
            ?.also { savePayload(job.id, it) } ?: job.payload
        val signer = signers.requireSigner()
        if (UnpublishPlan.isBlobRetry(payload)) {
            // Never a blob the row names again now: a re-publish of the same
            // clear file uploads the very same hash.
            val live = UnpublishPlan.allBlobs(db.claimPublicationDao().byId(claimId)).map { it.hash.lowercase() }.toSet()
            val failed = deleteClearBlobs(
                UnpublishPlan.clearBlobs(payload, null).filterNot { it.hash.lowercase() in kept || it.hash.lowercase() in live },
            )
            if (failed.isNotEmpty()) throw IOException("Blossom did not delete ${failed.size} withdrawn blob(s); trying again later")
            return
        }
        if (UnpublishPlan.isBlobsOnly(payload)) {
            dropRetiredFriendsBlobs(claimId, payload, kept)
            return
        }
        // Overtaken by a newer publish: a withdrawal that FAILED, a re-share
        // that went out after it, and then the rider's Retry (review W P2-2).
        // The newer share is not this job's to take down: no wraps, no `a`
        // coordinate, none of the row's ids, none of its blobs, no wipe.
        val stale = UnpublishPlan.rewrittenSince(payload, published)
        // The payload wins over the row: this job also runs after a delete,
        // when there is no row left to read the event ids off. A Public claim
        // has two of them -- the 30580 and the NIP-71 video (§14) -- and both
        // go in one request.
        val targets = if (stale) UnpublishPlan.staleTargets(payload, published) else UnpublishPlan.targets(payload, published)
        val undelivered = if (!stale && UnpublishPlan.friends(payload, published, keyBorrowed = kept.isNotEmpty())) {
            withdrawFromFriends(job, SkativeClaim.withdrawal(claimId, now() / 1000), UnpublishPlan.sharedWith(payload, published), signer)
        } else {
            null
        }

        // NIP-09: a deletion request is a plea, not a command. Relays may keep
        // the event and other clients may already have it, which is why the UI
        // says "asked the relays to delete it" rather than "deleted".
        val tags = UnpublishPlan.tags(claimId, signer.pubkeyHex, targets, withAddress = !stale)
        if (tags.isNotEmpty()) {
            val request = signer.sign(
                UnsignedEvent(kind = 5, createdAt = now() / 1000, tags = tags, content = "Unpublished from Skative"),
            )
            val results = pool.publish(request)
            if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        }
        // A publish newer than this withdrawal may have rewritten the row
        // since it was queued (review A P2-1): its blobs are not this job's to
        // delete, and the row it wrote is not this job's to blank.
        val live = db.claimPublicationDao().byId(claimId)
        val liveHashes = if (stale) UnpublishPlan.allBlobs(live).map { it.hash.lowercase() }.toSet() else emptySet()
        val undeleted = deleteClearBlobs(
            UnpublishPlan.clearBlobs(payload, published)
                .filterNot { it.hash.lowercase() in kept || it.hash.lowercase() in liveHashes },
        )
        // The relays have the request, so this job is done; a blob Blossom
        // would not drop is tried again by a job of its own (review 0.5.2, M8)
        // rather than forgotten when the row below is blanked.
        if (undeleted.isNotEmpty()) enqueue(OutboxJobType.UNPUBLISH_CLAIM, claimId, UnpublishPlan.blobRetry(claimId, undeleted))
        // Only when the claim is still there: after a delete there is nothing
        // left to mark, and the UPDATE would be a no-op anyway.
        //
        // The tier is written back as it stands rather than forced to Private.
        // Whoever asked for this already wrote it -- [share] sets it on the tap
        // -- and a claim moving Public to Friends queues this job *before* its
        // new publish, so stamping Private here would make the publish that
        // follows read the row as "the rider changed their mind" and skip.
        if (live == null) {
            undelivered?.let { throw it }
            return
        }
        if (stale) {
            // Only the public ids this request named that the newer publish
            // carried through (`recordPublication` keeps the video and note).
            if (targets.videoEventId != null && live.videoEventId == targets.videoEventId) {
                db.claimPublicationDao().setVideoPublication(claimId, null, null)
            }
            if (targets.noteEventId != null && live.noteEventId == targets.noteEventId) {
                db.claimPublicationDao().setNotePublication(claimId, null)
            }
            return
        }
        // A blob a game move or an accepted offer still needs stays named,
        // with its key: the move, the offer's vouch and a later re-share all
        // still read it, and nothing here deleted it.
        val keepBlob = kept.isNotEmpty()
        db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = live.visibility,
            publishedAt = null,
            eventJson = null,
            eventId = null,
            blobSha256 = live.blobSha256.takeIf { keepBlob },
            blobUrl = live.blobUrl.takeIf { keepBlob },
            stickerUrl = live.stickerUrl.takeIf { keepBlob },
            contentKeyHex = live.contentKeyHex.takeIf { keepBlob },
            publishedClipSha256 = live.publishedClipSha256.takeIf { keepBlob },
            videoEventId = null,
            videoKind = null,
            blobServer = live.blobServer.takeIf { keepBlob },
            stickerServer = live.stickerServer.takeIf { keepBlob },
        )
        db.claimPublicationDao().setSharedWith(claimId, null)
        // The last attempt took the blob down without every friend told; the
        // job still fails, so the rider sees who was missed and can Retry.
        undelivered?.let { throw it }
    }

    /**
     * Sends a Friends withdrawal to everyone the share went to ([recorded])
     * and to the rider's own other devices (review 0.5.2, M9).
     *
     * The recorded list, not today's Kin: whoever has left Kin since already
     * holds the clip, so the notice tells them nothing new, and a withdrawal
     * must not wait on a fresh contact list or a live contacts grant. Only a
     * share recorded before this was kept falls back to the Kin of the day.
     *
     * A delivery that misses someone fails the attempt, so the job tries
     * again -- until its last attempt, when the failure is handed back
     * instead and the caller takes the blob down anyway, then fails the job
     * with it: a friend who never hears is still left with nothing to fetch.
     */
    private suspend fun withdrawFromFriends(
        job: OutboxJob,
        rumor: UnsignedEvent,
        recorded: List<String>,
        signer: dev.forgesworn.skative.protocol.Signer,
    ): FinalFailure? {
        val failure = try {
            val others = recorded.ifEmpty { kinOfTheDay() }
            deliver(rumor, (others + signer.pubkeyHex).map { it.lowercase() }.distinct(), signer)
            return null
        } catch (failure: IOException) {
            failure
        }
        val lastAttempt = job.attempts + 1 >= OutboxProcessor.DEFAULT_MAX_ATTEMPTS
        if (!lastAttempt || failure is NoNetworkYet || failure.isSignerWait()) throw failure
        return FinalFailure(failure.message, failure)
    }

    /**
     * Today's Kin, for a share recorded before its recipients were. A stale
     * contact list is no reason to hold a withdrawal: the Kin this phone last
     * saw are told instead.
     */
    private suspend fun kinOfTheDay(): List<String> = try {
        friends.privateRecipients()
    } catch (stale: NoNetworkYet) {
        friends.friends().filter { it.tier == "kin" }.map { it.pubkey }
    }

    /** The kind 5 for an edited Public clip's superseded NIP-71 video (§1.7, review A P2-5). */
    private suspend fun withdrawRetiredVideo(job: OutboxJob) {
        val (videoEventId, videoKind) = TrainUnpublishPlan.targets(job.payload, null)
        val tags = TrainUnpublishPlan.tags(videoEventId, videoKind)
        if (tags.isEmpty()) return
        val signer = signers.requireSigner()
        val request = signer.sign(
            UnsignedEvent(kind = 5, createdAt = now() / 1000, tags = tags, content = "Replaced in Skative"),
        )
        val results = pool.publish(request)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Drops a Friends claim's old ciphertext once it has moved to Public
     * (review A P2-2, P3-3). The row stops naming a blob that was dropped, so
     * [PublishGate.reusableBlob] can never hand it out again.
     */
    private suspend fun dropRetiredFriendsBlobs(claimId: String, payload: String, kept: Set<String>) {
        val targets = UnpublishPlan.clearBlobs(payload, null).filterNot { it.hash.lowercase() in kept }
        deleteClearBlobs(targets)
        val live = db.claimPublicationDao().byId(claimId) ?: return
        val named = live.blobSha256?.lowercase() ?: return
        if (targets.any { it.hash.lowercase() == named }) {
            db.claimPublicationDao().setBlob(claimId, null, null, null, null, null)
        }
    }

    /**
     * Best effort after withdrawal delivery; use captured blob hosts even if
     * Settings changed. Returns the targets whose delete failed, for a caller
     * that retries them (review 0.5.2, M8).
     */
    private suspend fun deleteClearBlobs(targets: List<UnpublishPlan.BlobTarget>): List<UnpublishPlan.BlobTarget> {
        if (targets.isEmpty()) return emptyList()
        val signer = signers.requireSigner()
        val configured = runCatching { settings.blossomServer.first() }.getOrNull()
        return targets.filter { target ->
            val server = target.server ?: configured ?: return@filter false
            val failure = runCatching { blossom.delete(target.hash, server, signer) }.exceptionOrNull() ?: return@filter false
            android.util.Log.w("Publisher", "Could not delete a withdrawn blob from $server", failure)
            // 401/403: this key may not delete it -- somebody else uploaded
            // it, as a blob a backup naming nobody brought in may be -- and
            // no retry will change that. Done with, not tried for ever.
            failure !is dev.forgesworn.skative.net.BlossomDeleteRefused
        }
    }

    // ---- brands and sponsorship (decisions v0.2 §17) ----------------------

    /**
     * Gift-wraps the kind 30586 to the brand's verified owner and sends it.
     *
     * One wrap, one recipient. Nothing is written locally on the way out: the
     * rider's own copy of "I asked" is the queued job, and the answer -- if
     * one comes -- arrives as the owner's attestation, which is the only thing
     * anybody's client will believe anyway.
     */
    private suspend fun publishSponsorRequest(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad request job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val requestId = field("requestId") ?: throw IOException("that job names no request")
        val brandId = field("brandId") ?: throw IOException("that job names no brand")
        val owner = field("owner")?.takeIf { EVENT_ID.matches(it) }
            ?: throw IOException("that job names no brand owner")
        val signer = signers.requireSigner()
        val request = SponsorRequest(
            id = requestId,
            brandId = brandId,
            brandOwnerPubkey = owner,
            note = field("note").orEmpty(),
        )
        val wrap = Nip59.wrap(request.toUnsigned(now() / 1000), signer, owner, now() / 1000)
        val results = pool.publish(wrap)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Merge an edit onto the newest profile known -- from the relays that
     * answered or from [ownProfiles] -- and publish it. Silence never
     * authorizes a blank replacement: with no profile known at all, the edit
     * starts from `{}` only once every reachable relay has said it has none.
     */
    private suspend fun publishProfileEvent(job: OutboxJob) {
        json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad profile job")
        val changes = profileChangesOf(job) ?: throw IOException("that job has no profile edit")
        val signer = signers.requireSigner()
        if (signer.pubkeyHex != job.pubkey) throw NotLoggedIn()
        val latest = dev.forgesworn.skative.identity.lookupPublicProfile(pool, signer.pubkeyHex, ownProfiles, now() / 1000)
        if (!latest.complete) throw NoNetworkYet(
            "Your profile is waiting to refresh before this edit can be shared.",
            reason = profileWaitReason(latest.clockBehind, latest.waitingOn),
        )
        if (signers.activePubkey.value != job.pubkey) throw NotLoggedIn()
        val content = dev.forgesworn.skative.identity.mergeProfileChanges(latest.event?.content ?: "{}", changes)
        val timestamp = dev.forgesworn.skative.identity.profileEditTimestamp(now() / 1000, latest.event?.createdAt)
            ?: throw NoNetworkYet(
                "Your profile is waiting to refresh before this edit can be shared.",
                reason = profileWaitReason(clockBehind = true, waitingOn = emptyList()),
            )
        val event = signer.sign(UnsignedEvent(kind = PROFILE_KIND, createdAt = timestamp, tags = emptyList(), content = content))
        if (signers.activePubkey.value != job.pubkey) throw NotLoggedIn()
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        // Ours, and out: the base for the next edit even if the one relay
        // that took it goes quiet and the others still hold an older copy.
        ownProfiles.offer(event, now() / 1000)
    }

    /**
     * Publishes the rider's own "I ride for X".
     *
     * In the clear, because its whole purpose is to be findable by clients
     * that are not this one. It changes nothing about what Skative shows.
     */
    private suspend fun publishRidesForClaim(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad claim job")
        val brandId = payload["brandId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: throw IOException("that job names no brand")
        val note = payload["note"]?.jsonPrimitive?.content.orEmpty()
        val signer = signers.requireSigner()
        val event = signer.sign(RidesForClaim(brandId = brandId, note = note).toUnsigned(now() / 1000))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
    }

    /**
     * Publishes a brand owner's word that a rider rides for them.
     *
     * In the clear and signed by the owner, which is exactly what makes it
     * worth anything: another device checks the signer against the brand's
     * verified owner before it shows a thing.
     */
    private suspend fun publishSponsorAttestationEvent(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad sponsor job")
        fun field(name: String): String? = payload[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val brandId = field("brandId") ?: throw IOException("that job names no brand")
        val rider = field("rider")?.takeIf { EVENT_ID.matches(it) }
            ?: throw IOException("that job names no rider")
        val signer = signers.requireSigner()
        // §17: only a brand can say who rides for it, so the key that signs
        // this has to be the one that approved it. An identity switch between
        // the tap and the send fails the job rather than publishing a
        // sponsorship in somebody else's name.
        val owner = field("owner")
        if (owner != null && !signer.pubkeyHex.equals(owner, ignoreCase = true)) {
            throw IOException("that approval was made as another identity; switch back to publish it")
        }
        val attestation = SponsorAttestation(
            riderPubkey = rider,
            brandId = brandId,
            level = field("level"),
            since = field("since"),
            revoked = payload["revoked"]?.jsonPrimitive?.boolean ?: false,
        )
        val event = signer.sign(attestation.toUnsigned(now() / 1000))
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        // The owner's own device should show its team without waiting for the
        // event to come back off a relay it just sent it to.
        runCatching { sponsorships()?.ingestAttestation(event) }
    }

    /**
     * The names for a claim's brand ids, from the directory on this device.
     *
     * A courtesy to clients without one: the id is what a Skative page
     * resolves, and a brand this device has never heard of simply travels
     * without a name rather than blocking the publish.
     */
    /**
     * Whether the friend credited as this claim's filmer has confirmed it
     * themselves (§3): a `role` = `filmer` vouch from their key, on this
     * claim's own coordinate.
     *
     * The coordinate is built rather than read off the publication row
     * because a claim has one whether or not it has ever been published --
     * which is exactly the case a train's clip is in when its filmer's
     * automatic vouch lands (§15).
     */
    private suspend fun filmerConfirmed(claim: dev.forgesworn.skative.core.Claim, pubkey: String): Boolean {
        val filmer = claim.filmedByPubkey?.takeIf { it.isNotBlank() }?.lowercase() ?: return false
        val address = "${SkativeClaim.KIND}:${pubkey.lowercase()}:${claim.id}"
        return filmer in VouchStorage.filmers(db.vouchDao().forClaim(address))
    }

    private suspend fun brandNames(brandIds: List<String>): Map<String, String> =
        brandIds.mapNotNull { id -> db.spotDao().byId(id)?.let { id to it.name } }.toMap()

    private suspend fun publishVouch(job: OutboxJob) {
        val payload = json.parseToJsonElement(job.payload) as? JsonObject ?: throw IOException("bad vouch job")
        fun field(name: String): String = payload[name]?.jsonPrimitive?.content.orEmpty()
        val vouch = Vouch(
            claimAddress = field("address"),
            claimantPubkey = field("claimant"),
            claimContentHash = field("hash"),
            method = VouchMethod.fromTag(field("method")) ?: VouchMethod.WITNESSED_IN_PERSON,
            clean = payload["clean"]?.jsonPrimitive?.boolean ?: false,
            comment = field("comment"),
        )
        val signer = signers.requireSigner()
        val wrapped = payload["wrapped"]?.jsonPrimitive?.boolean ?: false
        // §15's filmer vouch is an ordinary vouch with one extra tag, so it
        // takes the same path and only the tag set differs.
        val isFilmer = field("role") == FilmerVouch.FILMER
        val unsigned = if (isFilmer) {
            FilmerVouch.toUnsigned(vouch, now() / 1000)
        } else {
            vouch.toUnsigned(now() / 1000)
        }

        // A vouch is never more visible than the claim it references
        // (decisions v0.2 section 4): on a Friends claim it goes to the
        // claimant gift-wrapped and to nobody else.
        val event = if (wrapped) {
            Nip59.wrap(unsigned, signer, vouch.claimantPubkey, now() / 1000)
        } else {
            signer.sign(unsigned)
        }
        val results = pool.publish(event)
        if (!pool.anyAccepted(results)) throw IOException(rejectionMessage(results))
        db.vouchDao().replaceFor(
            VouchStorage.toEntity(
                id = if (wrapped) unsigned.id(signer.pubkeyHex) else event.id,
                vouch = vouch,
                voucherPubkey = signer.pubkeyHex,
                createdAt = unsigned.createdAt,
                eventJson = if (wrapped) null else event.toCompactJson(),
                role = if (isFilmer) FilmerVouch.FILMER else null,
            ),
        )
    }

    private suspend fun recordPublication(
        claimId: String,
        visibility: Visibility,
        event: NostrEvent?,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        publishedClipSha256: String? = null,
        blobServer: String? = null,
        stickerServer: String? = null,
    ) = recordPublication(
        claimId = claimId,
        visibility = visibility,
        event = event,
        address = null,
        eventJson = event?.toCompactJson(),
        blobSha256 = blobSha256,
        blobUrl = blobUrl,
        stickerUrl = stickerUrl,
        contentKeyHex = null,
        publishedClipSha256 = publishedClipSha256,
        blobServer = blobServer,
        stickerServer = stickerServer,
    )

    private suspend fun recordPublication(
        claimId: String,
        visibility: Visibility,
        event: NostrEvent?,
        address: String?,
        eventJson: String?,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        contentKeyHex: String? = null,
        publishedClipSha256: String? = null,
        blobServer: String? = null,
        stickerServer: String? = null,
    ) = db.withTransaction {
        // The NIP-71 video's handle is not this publish's to blank. It is
        // written by [publishVideo], a separate round trip that may already
        // have happened, and it is the *only* record of an event the rest of
        // Nostr can see. A Friends re-publish that nulled it left a video up
        // that no later Private could ever ask a relay to drop -- so it is
        // carried through, and only an accepted deletion clears it.
        val existing = db.claimPublicationDao().byId(claimId)
        db.claimPublicationDao().setPublication(
            id = claimId,
            // The row's tier rather than this job's, where they differ. They
            // only can when the rider changed their mind in the last second of
            // a publish, after [stillWanted] looked and before the relay
            // answered -- and then their tap is the answer, not the tier this
            // job was queued with. What is published still gets written down
            // regardless, because the ids below are the only handles a
            // withdrawal will have.
            visibility = existing?.visibility ?: visibility.name,
            publishedAt = now(),
            eventJson = eventJson,
            eventId = event?.id ?: address,
            blobSha256 = blobSha256,
            blobUrl = blobUrl,
            stickerUrl = stickerUrl,
            contentKeyHex = contentKeyHex,
            publishedClipSha256 = publishedClipSha256,
            videoEventId = existing?.videoEventId,
            videoKind = existing?.videoKind,
            noteEventId = existing?.noteEventId,
            blobServer = blobServer,
            stickerServer = stickerServer,
        )
    }

    /**
     * Sends one rumor to every recipient, and refuses to call a partial
     * delivery a success (§4, §15).
     *
     * "At least one relay took at least one wrap" was the old rule, and it is
     * not enough: a wrap is addressed to exactly one person, so a friend whose
     * wraps all failed simply never receives the clip -- and the job completed,
     * so nothing ever tried again. They would be looking at a share the rider
     * believes they made.
     *
     * Failing puts the job back in the queue. The retry re-sends to everybody,
     * including the friends who already have it, and that costs one duplicate
     * wrap each and nothing more: a claim is stored by its address
     * ([FeedSync.store]), so a second copy of the same rumor replaces the first
     * rather than arriving twice. The blob is not paid for twice either --
     * [PublishGate.reusableBlob] sees to that.
     */
    private suspend fun deliver(
        rumor: UnsignedEvent,
        recipients: List<String>,
        signer: dev.forgesworn.skative.protocol.Signer,
        onDelivered: suspend (Int) -> Unit = {},
    ) {
        var failed = 0
        recipients.forEachIndexed { index, recipient ->
            val wrap = Nip59.wrap(rumor, signer, recipient, now() / 1000)
            val accepted = runCatching { pool.anyAccepted(pool.publish(wrap)) }.getOrDefault(false)
            if (!accepted) failed++
            onDelivered(index + 1)
        }
        if (failed == recipients.size) throw IOException("No relay would take the gift wraps.")
        if (failed > 0) {
            throw IOException(
                "$failed of ${recipients.size} people did not get it. It will go out when you have signal.",
            )
        }
    }

    private suspend fun encryptToCache(source: File, key: ByteArray, name: String): File =
        withContext(Dispatchers.IO) {
            val destination = File(cacheDir, name).apply { parentFile?.mkdirs() }
            source.inputStream().use { input ->
                destination.outputStream().use { output -> ClipCrypto.encrypt(input, output, key) }
            }
            destination
        }

    private fun rejectionMessage(results: Map<String, dev.forgesworn.skative.protocol.PublishResult>): String {
        val reason = results.values
            .filterIsInstance<dev.forgesworn.skative.protocol.PublishResult.Rejected>()
            .firstOrNull()?.message
        return reason?.takeIf { it.isNotBlank() }?.let { "No relay took it: $it" }
            ?: "No relay answered. It will go out when you are back on the network."
    }

    companion object {
        /** NIP-01 user metadata. */
        private const val PROFILE_KIND: Int = 0

        /** The payload field that makes a tutorial job only the delete of a blob its row stopped naming. */
        private const val DELETE_ONLY = "deleteOnly"

        /**
         * Whether [job] is the delete [queueTutorialBlobDelete] queues, not a
         * share or a withdrawal. It shares the tutorial's `claimId`, but it is
         * not the share's state, so the tutorial's screen leaves it out.
         */
        fun isTutorialBlobDelete(job: OutboxJob): Boolean =
            job.type == OutboxJobType.PUBLISH_TUTORIAL_VIDEO &&
                runCatching {
                    Json.parseToJsonElement(job.payload).jsonObject[DELETE_ONLY]?.jsonPrimitive?.content == "true"
                }.getOrDefault(false)

        /** A job that has not gone out: waiting, part way through a run, or FAILED and waiting for Retry. */
        private val UNFINISHED_STATES: List<String> =
            listOf(OutboxState.PENDING.name, OutboxState.RUNNING.name, OutboxState.FAILED.name)

        private val EVENT_ID = Regex("^[0-9a-f]{64}$")
        private val PUBKEY = Regex("^[0-9a-f]{64}$")

        /** At most this many new reports a day from one phone (report abuse v1a, decision 8). */
        const val DAILY_REPORT_LIMIT: Int = 10

        private const val DAY_MS: Long = 24L * 60 * 60 * 1000

        /** §15: a published train carries this alongside `skative` and the sport. */
        const val TRAIN_HASHTAG: String = "train"

        /**
         * What a dependant is told when they tap Public (§4).
         *
         * Names the thing that would change it, because "no" on its own tells
         * a rider nothing they can act on -- and the guardian is a person they
         * can actually go and ask.
         */
        const val PUBLIC_REFUSED: String =
            "Public is off for a managed identity until your guardian turns it on in Signet."

        /** A queued Public share's line while My Signet's word on this device is still unread. */
        const val PUBLIC_STAGE_UNREAD: String = "Waiting for My Signet to confirm your sharing settings."

        /** How long a mute list read waits for a relay before calling it a failure. */
        private const val READY_TIMEOUT_MS = 5_000L

        /** The key material, as hex, for storing a Friends clip's content key. */
        fun keyHex(key: ByteArray): String = key.toHex()

        fun keyBytes(hex: String): ByteArray = hex.hexToBytes()

        /** The extension a Blossom URL should carry for a public clip. */
        fun clipExtension(): String = "mp4"

        fun blobUrlFor(server: String, sha256: String, extension: String?): String =
            BlossomAuth.blobUrl(server, sha256, extension)

        /**
         * The signed event kept from an earlier attempt, when it is exactly
         * what [build] would sign now (review 0.5.2, M7): the id the row
         * names, by this signer, verifying, and with the same id when its own
         * `created_at` is fed back through [build]. Anything else -- an edit,
         * another key, a damaged copy -- is null, and the caller signs anew.
         */
        internal fun reusableSigned(
            kept: String?,
            keptId: String?,
            pubkey: String,
            build: (createdAt: Long) -> UnsignedEvent,
        ): NostrEvent? {
            if (kept == null || keptId == null) return null
            val event = runCatching { NostrEvent.fromJson(Json.parseToJsonElement(kept)) }.getOrNull() ?: return null
            if (event.id != keptId.lowercase() || event.pubkey != pubkey.lowercase()) return null
            val again = runCatching { build(event.createdAt) }.getOrNull() ?: return null
            if (again.kind != event.kind || again.id(event.pubkey) != event.id) return null
            return event.takeIf { Events.verify(it) }
        }
    }
}
