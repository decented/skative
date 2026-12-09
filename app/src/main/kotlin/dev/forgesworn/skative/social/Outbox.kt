package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.SignetNotConnected
import dev.forgesworn.skative.protocol.Nip46Timeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.sync.withLock

/** What a queued job is trying to do. */
enum class OutboxJobType {
    PUBLISH_PART,
    UNPUBLISH_PART,
    /** Upload the media and publish the kind 30580 (or its gift wraps). */
    PUBLISH_CLAIM,

    /** NIP-09 deletion request for a claim that has been made private again. */
    UNPUBLISH_CLAIM,

    /** Publish a vouch, plainly or gift-wrapped to the claimant. */
    PUBLISH_VOUCH,

    /** Publish the kind 30581 for a spot the rider added or edited (decisions v0.2 section 12). */
    PUBLISH_SPOT,

    /** Publish the kind 1985 flag the rider raised on a spot. */
    PUBLISH_SPOT_FLAG,

    /** Upload a photo of a spot to Blossom, then republish the spot record naming it. */
    UPLOAD_SPOT_PHOTO,

    /** NIP-09 deletion request for a spot record the rider has withdrawn. */
    UNPUBLISH_SPOT,

    /** NIP-09 deletion request for a flag the rider has taken back. */
    UNPUBLISH_SPOT_FLAG,

    /** A rider claiming a spot is theirs: kind 31000, `type` = ownership (§12). */
    PUBLISH_SPOT_OWNERSHIP,

    /** An owner answering a flag: kind 1985 with an `e` tag to it (§12). */
    PUBLISH_SPOT_FLAG_REPLY,

    /** A jam, comp or lesson: NIP-52 kind 31922 or 31923 (decisions v0.2 section 13). */
    PUBLISH_EVENT,

    /** Whether the rider is coming: NIP-52 kind 31925. */
    PUBLISH_RSVP,

    /** NIP-09 deletion request for an event the rider has called off. */
    UNPUBLISH_EVENT,

    /** NIP-09 deletion request for an RSVP the rider would rather not have given. */
    UNPUBLISH_RSVP,

    /** Upload an event's picture to Blossom in the clear, then republish the event naming it. */
    UPLOAD_EVENT_IMAGE,

    /**
     * A verified owner of the spot saying an event there is off: kind 31000,
     * `type` = `dev.skative:cancelled` (decisions v0.2 §18i).
     *
     * Only for *somebody else's* listing -- the crawler's copy, or a rider's.
     * A host calling their own event off republishes it with `status` =
     * `cancelled`, which is [PUBLISH_EVENT] and needs no job of its own.
     */
    PUBLISH_EVENT_CANCELLATION,

    /**
     * One of §21d's two attestations about a coach: kind 31000,
     * `dev.skative:coaches-at` from a venue's verified owner, or
     * `dev.skative:coached-by` from a rider who had a lesson.
     *
     * One job type for both, because the difference between them is entirely
     * *who signs*, and that is checked where it can be -- against the
     * ownership table before the job is queued, and against the signature by
     * every device that reads it. The other two §21d types are never published
     * from a phone: a qualification and a DBS come from the verifier's laptop
     * (`tools/verify`) or they do not exist.
     */
    PUBLISH_COACH_ATTESTATION,

    /**
     * Replace the rider's NIP-51 mute list, kind 10000 (decisions v0.2 §14).
     *
     * "Replace" and not "add": the kind is replaceable, so the job reads the
     * list off the relays and republishes the whole of it.
     */
    PUBLISH_MUTE,

    /** A NIP-56 report, kind 1984: "this is objectionable" (§14). */
    PUBLISH_REPORT,

    /**
     * NIP-09 deletion request for a report the rider has withdrawn (§35 session 7).
     *
     * Queued only once the report has an event id to name; a report that never
     * went out is stopped by the send job finding its row gone.
     */
    UNPUBLISH_REPORT,

    /**
     * A private abuse report, or its withdrawal: the kind 30594 rumor,
     * gift-wrapped to the item's author alone (report abuse v1a, decision 3).
     * Everything is in the payload; a withdrawal is the same report id with
     * status `withdrawn`, not a NIP-09.
     */
    PUBLISH_PRIVATE_REPORT,

    /**
     * "Ask for a second look": the kind 30595 rumor, gift-wrapped to the
     * reporter alone (report abuse v1a). Everything is in the payload.
     */
    PUBLISH_SECOND_LOOK,

    /**
     * A clip offer: encrypt one segment of a train, upload it, and gift-wrap
     * the kind 30583 to the rider it is of (decisions v0.2 section 15).
     *
     * The trim and the sticker are already done by the time this runs -- they
     * happen on the save screen, under a progress bar the rider is watching.
     * What is queued is the part that needs the network, exactly as it is for
     * a Friends claim.
     */
    OFFER_CLIP,

    /**
     * Share the whole train clip at a tier (decisions v0.2 section 15's
     * "Publish train").
     *
     * A train is not a claim -- nobody claims a trick by publishing the run --
     * so a Public train goes out once, as a NIP-71 video, with no kind 30580
     * beside it.
     */
    PUBLISH_TRAIN,

    /**
     * NIP-09 deletion request for a train that has been narrowed off Public
     * (decisions v0.2 §9, §14, §15).
     *
     * A train had no such job at all, so "Private" on a published one did
     * nothing while telling the rider it had: the video naming every rider who
     * accepted stayed on every relay and the clip stayed on Blossom in the
     * clear. A train is several people's riding, so it is the last thing that
     * should be harder to take back than one rider's clip.
     *
     * Carries the video's id, its kind and the clear blob hashes with their
     * host, captured at queue time -- the publish that replaces the row
     * rewrites them, and a train the rider deletes has no row at all.
     */
    UNPUBLISH_TRAIN,

    /**
     * "I took it": the kind 30584 a rider sends the filmer when they accept a
     * clip offer (decisions v0.2 section 15).
     *
     * Gift-wrapped, like the offer it answers, because it names a Private
     * claim and a public acknowledgement would publish the existence of one.
     */
    PUBLISH_OFFER_ACCEPTED,

    /**
     * "Will you say I ride for you": the kind 30586 a rider sends a brand's
     * verified owner (decisions v0.2 section 17).
     *
     * Gift-wrapped, like the clip offer it is shaped after. Asking is a
     * private question, and a public one that goes unanswered is a public
     * refusal.
     */
    PUBLISH_SPONSOR_REQUEST,

    /**
     * The rider's own kind 31000 "I ride for X" (section 17).
     *
     * Published so *other* clients can look for the matching proof. Skative
     * itself never displays it -- `SponsorshipResolver` does not take it as an
     * input at all -- and the rider is told as much before it goes.
     */
    PUBLISH_RIDES_FOR,

    /**
     * A challenge to a game of SKATE: the kind 30587 rumor, gift-wrapped to
     * one opponent (decisions v0.2 section 19).
     *
     * Wrapped, like the clip offer it is shaped after, because section 19's
     * first cut is Friends tier only -- two people who met in person, and
     * nothing about the game in public.
     */
    PUBLISH_GAME,

    /**
     * One move: the rider's own claim, encrypted and delivered to the
     * opponent alone (section 19).
     *
     * The Friends-tier machinery with an audience of one, exactly as
     * [OFFER_CLIP] is. The claim itself is already in the rider's bag by the
     * time this runs; what is queued is the part that needs the network.
     */
    PUBLISH_GAME_MOVE,

    /**
     * "Show me another angle": the kind 30588 rumor (section 19).
     *
     * The only disagreement the app has, and it is a private question rather
     * than a published negative -- section 2's fourth resolution.
     */
    PUBLISH_ANGLE_REQUEST,

    /**
     * "Accept and share": the opponent's bag snapshot for a both-bags game,
     * the kind 30592 rumor, gift-wrapped to the challenger alone (§19a).
     * Read from the `game_bags` row when it runs, with the row's own time,
     * so a retry is the same rumor.
     */
    PUBLISH_GAME_BAG,

    /**
     * A friend suggesting a trick: the kind 30590 rumor, gift-wrapped to the
     * rider it is for (§36b). Read from the `trick_suggestions` row when it
     * runs, so a suggestion the rider takes back before it goes is not sent.
     */
    PUBLISH_TRICK_SUGGESTION,

    /**
     * "I landed it": the kind 30591 rumor, gift-wrapped to the friend who
     * suggested the trick (§36b). Everything it needs is in the payload.
     */
    PUBLISH_SUGGESTION_LANDED,

    /**
     * A saved YouTube tutorial link, or its withdrawal: the kind 30593 rumor,
     * gift-wrapped to each of the rider's Kin and Kith when the job runs
     * (§32, §35 session 11). A share is read from the `tutorial_links` row at
     * that time, so one deleted or unshared before it goes is not sent; a
     * withdrawal needs only the row's id.
     */
    PUBLISH_TUTORIAL_LINK,

    /**
     * An uploaded tutorial video, or its withdrawal: the kind 30596 rumor,
     * gift-wrapped to each of the rider's Kin and Kith when the job runs
     * (§29a, §35 session 14). A share is read from the `tutorial_videos` row
     * at that time, uploads the encrypted video first if the row has no blob
     * yet, and is dropped if the rider unshared or deleted it meanwhile. A
     * withdrawal goes first, then the blob is deleted (BUD-02). The job's
     * `claimId` is the row's id, so the tutorial's screen shows its progress
     * and its failures the way a clip's does.
     */
    PUBLISH_TUTORIAL_VIDEO,

    /**
     * "It worked for me" on a friend's tutorial, or taking it back: the kind
     * 30597 rumor, gift-wrapped to the tutorial's author and to nobody else
     * (§29b, §35 session 14). Everything it needs is in the payload.
     */
    PUBLISH_TUTORIAL_WORKED,

    /**
     * A brand owner's kind 31000 saying a rider rides for them (section 17).
     *
     * The only thing that puts anybody on a brand's team, and the only one of
     * these three that another device will believe.
     */
    PUBLISH_SPONSOR_ATTESTATION,

    /**
     * Deleting a game outright (§40, §35 session 3): the kind 30589 "left the
     * game" forfeit, if the game was still running when the rider deleted it,
     * and the BUD-02 delete of the rider's own move-video blobs.
     *
     * Both live in one job because both are captured at queue time from a row
     * that is gone by the time this runs -- [GamesRepository.delete] removes
     * the game locally in the same breath it queues this.
     */
    DELETE_GAME,

    /**
     * The rider's kind 0 profile: the name and NIP-05 other clients render.
     *
     * Carries the content as it was when the rider tapped Publish, so an edit
     * made while My Signet is not answering goes out as they saw it.
     */
    PUBLISH_PROFILE,

    /**
     * A stored type this build does not know: a job queued by a newer build,
     * or a row restored from one. Never run and never written back, so its
     * payload is not misread as some other job's and the row stays exactly
     * as the build that understands it left it.
     */
    UNKNOWN,
    ;

    companion object {
        fun fromStored(value: String): OutboxJobType =
            entries.firstOrNull { it.name == value && it != UNKNOWN } ?: UNKNOWN
    }
}

enum class OutboxState {
    PENDING,
    RUNNING,
    DONE,
    FAILED,
    ;

    companion object {
        fun fromStored(value: String): OutboxState = entries.firstOrNull { it.name == value } ?: PENDING
    }
}

data class OutboxJob(
    val id: String,
    val type: OutboxJobType,
    val claimId: String?,
    val payload: String,
    val state: OutboxState,
    val attempts: Int,
    val lastError: String?,
    val progress: Int,
    val createdAt: Long,
    val updatedAt: Long,
    /**
     * Who queued it: the pubkey that was logged in at the tap.
     *
     * A job runs only while that same pubkey is logged in. Signing happens
     * when the job runs, and a rider can log out and in as somebody else in
     * between; without this a share queued as one person went out signed by
     * the next.
     */
    val pubkey: String? = null,
    /**
     * How many times in a row My Signet has left this job's request
     * unanswered since it last spent an attempt.
     *
     * A timeout is not an attempt -- the job never got a signature -- but a
     * job that times out *every* time would otherwise never fail, and being
     * the oldest it would run first in every batch and take My Signet's
     * reachability down with it. Every [OutboxProcessor.TIMEOUTS_PER_ATTEMPT]
     * of them spend one attempt and put the job at the back of the queue.
     */
    val signerTimeouts: Int = 0,
)

/** [this] back in the queue as a fresh job: PENDING, no attempts spent, no error. A Retry and a revival both do this. */
fun OutboxJob.forRetry(at: Long): OutboxJob =
    copy(state = OutboxState.PENDING, attempts = 0, lastError = null, signerTimeouts = 0, updatedAt = at)

/**
 * What a runner throws when it never got as far as trying.
 *
 * A job gets five attempts and then stops retrying by itself, which is right
 * for a publish a relay keeps refusing and quite wrong for one that has not
 * been offered to a relay at all. The poll runs every sixty seconds whatever
 * the network is doing, so a rider who queued a Friends share in a car park
 * with no signal used to have the job FAILED five minutes later, in their
 * pocket, without a single byte having left the phone -- and then it would
 * never retry when the signal came back. They had to find the clip screen and
 * press Retry, which is exactly the "it goes out when you have signal" promise
 * the share sheet made.
 *
 * A network that was never there is not an attempt. [OutboxProcessor] puts a
 * job that throws this straight back to PENDING with its count untouched.
 */
class NoNetworkYet(
    message: String,
    /**
     * What the rider is told while the job waits, kept on the row as its
     * `lastError`; null leaves the row's line as it was. For a wait the rider
     * can do something about -- a dead relay to remove, a clock to fix.
     */
    val reason: String? = null,
) : java.io.IOException(message)

/**
 * What a runner throws for a failure that no retry will mend: the job goes
 * straight to FAILED with [message] as its `lastError`, and waits for the
 * rider's Retry rather than spending its other attempts on the same answer.
 * A Blossom server refusing a 200 MB tutorial as too big is one: each retry
 * would upload all of it again, possibly on mobile data, to be told the same.
 */
class FinalFailure(message: String?, cause: Throwable? = null) : java.io.IOException(message, cause)

/**
 * [NoNetworkYet]'s twin for the other thing a job needs: My Signet, to sign.
 *
 * Nothing is signed on the phone (decisions v0.2 §45), so a Signet that is
 * not answering is not a failed publish, it is one that has not started. Like
 * a missing network it costs the job nothing: back to PENDING, count
 * untouched, and it goes out in the batch that runs when My Signet answers.
 *
 * [OutboxProcessor] also reads [SignetNotConnected] and a NIP-46 timeout
 * this way, wherever in the job they were thrown.
 */
class SignerUnavailable(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/**
 * Throws [SignerUnavailable] unless the rider logged in now, and the Signet
 * session that would sign, are both the one who queued [job].
 *
 * [OutboxProcessor] checks the login before it starts a job, but the runner
 * then waits for a relay, and a rider can log out and in as somebody else in
 * that time. Asked last thing before the job signs anything, so a share
 * queued as one person cannot go out signed by the next; the job waits for
 * its own rider instead.
 */
fun SignerProvider.checkSignsAs(job: OutboxJob) {
    val queuedBy = job.pubkey
    val session = runCatching { requireSigner() }.getOrNull()
    val same = queuedBy != null &&
        queuedBy.equals(activePubkey.value, ignoreCase = true) &&
        queuedBy.equals(session?.pubkeyHex, ignoreCase = true)
    if (!same) throw SignerUnavailable("Waiting for the login that queued this.")
}

/**
 * Whether [this], or anything it wraps (eight causes down), says a job is
 * waiting on My Signet rather than failing: not answering, not connected, a
 * login other than the job's, or a request it left unanswered. What
 * [OutboxProcessor] reads as a wait, for a runner that catches failures of
 * its own and must pass a wait on as one.
 */
internal fun Throwable.isSignerWait(): Boolean =
    generateSequence(this) { it.cause }.take(8).any {
        it is SignerUnavailable || it is SignetNotConnected || it is NotLoggedIn || it is Nip46Timeout
    }

/** Where jobs live between attempts. Room on the device, a map in the tests. */
interface OutboxStore {
    /** Pending and interrupted jobs [pubkey] queued, oldest first. Nobody else's. */
    suspend fun runnable(pubkey: String): List<OutboxJob>
    suspend fun save(job: OutboxJob)
    suspend fun byId(id: String): OutboxJob?
    suspend fun delete(id: String)

    /**
     * Marks a waiting job RUNNING, **only if it is still there and waiting**.
     * False when it was deleted (a Cancel, a deleted claim) between the
     * processor reading it and starting it; saving the stale copy would bring
     * the job back as RUNNING. The default is the read-then-write a store
     * without transactions can offer; Room's is one UPDATE.
     */
    suspend fun markRunning(id: String, at: Long): Boolean {
        val job = byId(id) ?: return false
        if (job.state != OutboxState.PENDING && job.state != OutboxState.RUNNING) return false
        save(job.copy(state = OutboxState.RUNNING, updatedAt = at))
        return true
    }

    /**
     * A running job's progress, **only if the job is still there**: a Cancel
     * or a deleted claim can remove it mid-upload, and a read-then-save would
     * put it back. The default is what a store without transactions can
     * offer; Room's is one UPDATE.
     */
    suspend fun setProgress(id: String, progress: Int, at: Long) {
        byId(id)?.let { save(it.copy(progress = progress, updatedAt = at)) }
    }

    /**
     * Drops finished jobs, keeping the newest [keepNewest].
     *
     * The queue is also the log the clip screen reads to say what happened to
     * a publish, so a handful stay. Everything older goes: a finished job is a
     * payload nothing will read again, and a year of them on a phone whose
     * whole scrapbook may be smaller is not a queue, it is a leak.
     */
    suspend fun purgeDone(keepNewest: Int)
}

/**
 * Runs queued jobs one at a time, counting attempts and remembering failures.
 *
 * Serial rather than parallel on purpose: the jobs are mostly large uploads
 * over a phone's uplink, and two of them at once makes both slower and the
 * progress line meaningless.
 *
 * A job that throws goes back to PENDING with its attempt counted, so the next
 * connectivity change picks it up; a job that runs out of attempts becomes
 * FAILED and stops retrying, because a claim that will never upload should
 * show the rider a Retry button rather than burn their battery.
 *
 * Every job is signed by My Signet, so a run needs somebody logged in
 * ([activePubkey]) and My Signet answering ([signerReachable]). Without
 * either nothing starts and nothing is spent; a Signet that goes quiet part
 * way through ends the run there, rather than letting each job behind it
 * wait out the same timeout. The run that picks them up is the one kicked
 * when My Signet answers again.
 */
class OutboxProcessor(
    private val store: OutboxStore,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val now: () -> Long = System::currentTimeMillis,
    /** Who is logged in now; only their jobs run. Null when logged out. */
    private val activePubkey: () -> String?,
    /** Whether My Signet is answering right now. */
    private val signerReachable: () -> Boolean,
    private val run: suspend (OutboxJob, suspend (Int) -> Unit) -> Unit,
) {

    private val mutex = Mutex()

    /**
     * Works through everything runnable. Returns how many jobs completed.
     *
     * A pass that finished something tidies up after itself: the DONE rows are
     * trimmed to the last [KEEP_DONE], here rather than on a timer, because a
     * background job that never runs is not a bound and this is the one place
     * that is guaranteed to be reached whenever the queue has moved.
     */
    suspend fun runPending(): Int = mutex.withLock {
        val me = activePubkey()?.lowercase() ?: return@withLock 0
        if (!signerReachable()) return@withLock 0
        var completed = 0
        // The targets whose job did not finish in this pass. Everything later
        // on the same target waits for the next pass, still behind it: a
        // claim's withdrawal that failed part-way must not have its republish
        // run first, or the retry would withdraw the new share.
        val blockedTargets = mutableSetOf<String>()
        for (queued in store.runnable(me)) {
            // Asked again before every job, not once: a timeout on the job
            // before this one is how the run finds out My Signet has gone.
            if (!signerReachable() || activePubkey()?.lowercase() != me) break
            // Read again, not taken from the list: a job earlier in this pass
            // can settle or delete a later one (a deleted clip clears its
            // jobs), and saving the stale copy would bring it back.
            val fresh = store.byId(queued.id) ?: continue
            if (fresh.state != OutboxState.PENDING && fresh.state != OutboxState.RUNNING) continue
            // A job this build cannot read is left for one that can.
            if (fresh.type == OutboxJobType.UNKNOWN) continue
            val freshTarget = fresh.target()
            if (freshTarget != null && freshTarget in blockedTargets) continue
            val started = fresh.copy(state = OutboxState.RUNNING, updatedAt = now())
            // Conditional, not a save of what was read: a Cancel can commit
            // between the read above and here, and an upsert would re-insert
            // the deleted job as RUNNING.
            if (!store.markRunning(started.id, started.updatedAt)) continue
            // Throttled, and suspending rather than blocking. A 40 MB upload
            // reports progress on every buffer; the old callback wrapped each
            // one in runBlocking, which parks the upload's own thread on a
            // database write several hundred times a clip.
            var lastProgressAt: Long? = null
            var lastProgress = 0
            val outcome = runCatching {
                run(started) { percent ->
                    val at = now()
                    val due = lastProgressAt?.let { at - it >= PROGRESS_INTERVAL_MS } ?: true
                    // 100 always lands: it is the one value the screen has to
                    // end on, and dropping it leaves "Uploading 87%" forever.
                    // So does a big step: a job's milestones (5, then 20) can
                    // arrive well inside the interval, and the one dropped
                    // left "Uploading 5%" up for the length of an upload.
                    if (due || percent >= 100 || percent - lastProgress >= BIG_STEP) {
                        lastProgressAt = at
                        lastProgress = percent
                        store.setProgress(started.id, percent.coerceIn(0, 100), at)
                    }
                }
            }
            // Gone, not missing: a rider who deleted the claim while its
            // publish was running cleared the queue for it, and writing the
            // row back would put a job for a claim that no longer exists into
            // a queue that will then try to run it.
            val current = store.byId(started.id) ?: continue
            val failure = outcome.exceptionOrNull()
            // Any way of not finishing -- a wait, a refusal, a timeout -- holds
            // the jobs behind it on the same target for this pass.
            if (failure != null && freshTarget != null) blockedTargets += freshTarget
            // Read after the job, not only from the exception: a job that
            // caught the signer's silence and threw something of its own still
            // leaves My Signet unreachable, and that is what it waited on. A
            // final failure is not a wait, whatever My Signet did meanwhile:
            // a 413 stays a 413 when the session dropped during the upload.
            val waitingOnSigner = failure != null && failure !is FinalFailure &&
                (failure.isWaitingOnSigner() || !signerReachable() || activePubkey() == null)
            if (outcome.isSuccess) {
                store.save(current.copy(state = OutboxState.DONE, progress = 100, lastError = null, updatedAt = now()))
                completed++
            } else if (waitingOnSigner && failure != null && failure.timedOutOnSigner()) {
                // My Signet was asked and said nothing. Free, like any wait,
                // until the same job has done it too often in a row: then it
                // is this job, not the phone, and it spends an attempt and
                // goes to the back so the jobs behind it get a turn.
                val timeouts = current.signerTimeouts + 1
                if (timeouts < TIMEOUTS_PER_ATTEMPT) {
                    store.save(
                        current.copy(
                            state = OutboxState.PENDING,
                            progress = 0,
                            signerTimeouts = timeouts,
                            updatedAt = now(),
                        ),
                    )
                } else {
                    val attempts = current.attempts + 1
                    val at = now()
                    val spent = current.copy(
                        state = if (attempts >= maxAttempts) OutboxState.FAILED else OutboxState.PENDING,
                        attempts = attempts,
                        lastError = "My Signet didn't answer.",
                        progress = 0,
                        signerTimeouts = 0,
                        updatedAt = at,
                    )
                    // To the back -- the queue is oldest first, so a new
                    // createdAt is "last" -- and with it every job waiting on
                    // the same target, in the order they were in. A claim's
                    // withdrawal that ended up behind its own republish would
                    // delete the new version: kind 30580 is addressable.
                    val target = current.target()
                    val group = if (target == null) {
                        listOf(spent)
                    } else {
                        store.runnable(me).filter { it.id == current.id || it.target() == target }
                            .map { if (it.id == current.id) spent else it }
                    }
                    group.forEachIndexed { index, job -> store.save(job.copy(createdAt = at + index)) }
                }
                break
            } else if (failure is NoNetworkYet || waitingOnSigner) {
                // Straight back in the queue with the count untouched. The
                // rider is not told anything either: "no signal" is not news
                // on a screen that already says the clip is waiting to go,
                // and "waiting for My Signet" has its own line.
                val reason = (failure as? NoNetworkYet)?.reason
                store.save(
                    current.copy(
                        state = OutboxState.PENDING,
                        progress = 0,
                        lastError = reason ?: current.lastError,
                        updatedAt = now(),
                    ),
                )
                if (waitingOnSigner) break
            } else {
                val attempts = current.attempts + 1
                val message = failure?.message ?: failure?.toString()
                store.save(
                    current.copy(
                        state = if (attempts >= maxAttempts || failure is FinalFailure) OutboxState.FAILED else OutboxState.PENDING,
                        attempts = attempts,
                        lastError = message,
                        // A failure of its own ends the run of silences.
                        signerTimeouts = 0,
                        updatedAt = now(),
                    ),
                )
            }
        }
        if (completed > 0) runCatching { store.purgeDone(KEEP_DONE) }
        completed
    }

    /** Whether [this], or anything it wraps, says the job never got a signer. */
    private fun Throwable.isWaitingOnSigner(): Boolean = isSignerWait()

    /**
     * Whether [this] came from this job's own request to My Signet going
     * unanswered, as opposed to the job never getting as far as asking.
     *
     * Only the first kind counts towards [TIMEOUTS_PER_ATTEMPT], and only
     * when the timeout is in the job's own chain of causes. Signet merely
     * reading unreachable afterwards proves nothing about this job: the feed
     * opening a gift wrap at the same moment can have timed out instead. A
     * job that swallowed its own timeout and threw something else is not
     * counted either -- the send paths only swallow best-effort extras.
     */
    private fun Throwable.timedOutOnSigner(): Boolean =
        generateSequence(this) { it.cause }.take(MAX_CAUSES).any { it is Nip46Timeout }

    /**
     * What this job acts on, for keeping jobs on one thing in order: the
     * claim (or train segment) row it names, else the first target its
     * payload carries. Null when it names none, and moves alone.
     */
    private fun OutboxJob.target(): String? {
        claimId?.let { return "row:$it" }
        // Kind 0 is replaceable: one profile per pubkey, so every profile
        // edit the rider queued is about the same thing. Its payload names no
        // target, and without this an edit My Signet held up went to the
        // back alone and ran after the newer one (2026-10-01, "BlakeX").
        if (type == OutboxJobType.PUBLISH_PROFILE) return pubkey?.let { "kind0:${it.lowercase()}" }
        val payload = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
        return TARGET_KEYS.firstNotNullOfOrNull { key ->
            (payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { "$key:$it" }
        }
    }

    /** Puts a failed job back in the queue at the rider's request. */
    suspend fun retry(id: String) {
        val job = store.byId(id) ?: return
        store.save(job.forRetry(now()))
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS: Int = 5

        /** At most two progress rows a second, which is more than an eye can read anyway. */
        const val PROGRESS_INTERVAL_MS: Long = 500

        /** A step this big always lands, whatever the interval says. */
        const val BIG_STEP: Int = 10

        /**
         * How many finished jobs stay. Enough that the outbox screen still has
         * something to show a rider who wants to know what went out.
         */
        const val KEEP_DONE: Int = 200

        /**
         * How many unanswered Signet requests in a row cost a job one attempt
         * and its place in the queue. With [DEFAULT_MAX_ATTEMPTS] that is
         * fifteen before it FAILS and waits for the rider's Retry.
         */
        const val TIMEOUTS_PER_ATTEMPT: Int = 3

        /**
         * Payload fields that name what a job acts on, most specific first:
         * a train, a spot, a flag, an event or claim address, a game, a brand.
         */
        private val TARGET_KEYS = listOf("trainId", "spotId", "flagId", "address", "gameId", "brandId", "offerId")

        /** How far down a chain of causes to look for a signer's silence. */
        private const val MAX_CAUSES: Int = 8
    }
}
