package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The outbox backed by Room, so a job survives the process being killed mid-upload. */
class RoomOutboxStore(private val db: SkativeDatabase) : OutboxStore {

    override suspend fun runnable(pubkey: String): List<OutboxJob> =
        db.outboxDao().runnableFor(pubkey.lowercase()).map { it.toJob() }

    override suspend fun save(job: OutboxJob) {
        // Writing an UNKNOWN back would replace the type this build could not
        // read with one nobody can; the row is left as it was stored.
        if (job.type == OutboxJobType.UNKNOWN) return
        db.outboxDao().upsert(job.toEntity())
    }

    override suspend fun byId(id: String): OutboxJob? = db.outboxDao().byId(id)?.toJob()

    override suspend fun delete(id: String) = db.outboxDao().delete(id)

    override suspend fun markRunning(id: String, at: Long): Boolean = db.outboxDao().markRunning(id, at) > 0

    override suspend fun setProgress(id: String, progress: Int, at: Long) = db.outboxDao().setProgress(id, progress, at)

    override suspend fun purgeDone(keepNewest: Int) = db.outboxDao().purgeDone(keepNewest)

    /** How many of [pubkey]'s jobs are still to go. */
    fun observeWaitingCount(pubkey: String): Flow<Int> = db.outboxDao().observeWaitingCount(pubkey.lowercase())

    /**
     * Puts the FAILED tutorial blob deletes ([Publisher.isTutorialBlobDelete])
     * queued within [maxAgeMs] of [now] back to PENDING with no attempts
     * spent, as a Retry does; returns how many. Nothing shows such a job to
     * the rider, so this is the only way one that ran out of attempts while
     * its server was down is ever tried again. Other jobs, and older ones, stay as they are.
     */
    suspend fun reviveBlobDeletes(now: Long, maxAgeMs: Long = REVIVE_WINDOW_MS): Int {
        val failed = db.outboxDao().failedOfTypeSince(OutboxJobType.PUBLISH_TUTORIAL_VIDEO.name, now - maxAgeMs)
            .map { it.toJob() }
            .filter(Publisher::isTutorialBlobDelete)
        failed.forEach { save(it.forRetry(now)) }
        return failed.size
    }

    fun observeForClaim(claimId: String): Flow<List<OutboxJob>> =
        db.outboxDao().observeForClaim(claimId).map { rows -> rows.map { it.toJob() } }
}

/** How long a FAILED tutorial blob delete stays eligible to be revived at the app's start. */
const val REVIVE_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

/** Row to job. Shared with [dev.forgesworn.skative.social.Publisher], which reads the queue directly. */
fun OutboxEntity.toJob() = OutboxJob(
    id = id,
    type = OutboxJobType.fromStored(type),
    claimId = claimId,
    payload = payload,
    state = OutboxState.fromStored(state),
    attempts = attempts,
    lastError = lastError,
    progress = progress,
    createdAt = createdAt,
    updatedAt = updatedAt,
    pubkey = pubkey,
    signerTimeouts = signerTimeouts,
)

fun OutboxJob.toEntity() = OutboxEntity(
    id = id,
    type = type.name,
    claimId = claimId,
    payload = payload,
    state = state.name,
    attempts = attempts,
    lastError = lastError,
    progress = progress,
    createdAt = createdAt,
    updatedAt = updatedAt,
    pubkey = pubkey,
    signerTimeouts = signerTimeouts,
)

/**
 * What actually turns the crank on the outbox.
 *
 * A foreground coroutine rather than a WorkManager worker: the queue only
 * matters while the rider is looking at the app, the jobs are short-lived, and
 * a worker would have to rebuild the whole signer/relay/Blossom stack in
 * another process for no benefit. If background publishing becomes a
 * requirement this is the one class that changes.
 *
 * It runs on four triggers: when something is queued ([kick]), when the
 * network comes back, when My Signet starts answering, and on a slow poll so
 * a retry after a transient failure eventually happens on its own.
 */
class OutboxService(
    private val scope: CoroutineScope,
    private val processor: OutboxProcessor,
    /** [dev.forgesworn.skative.net.Connectivity.online]. */
    private val online: StateFlow<Boolean>,
    /** Who is logged in; [pendingSendCount] counts their jobs. */
    private val activePubkey: StateFlow<String?>,
    /** Whether My Signet is answering. Turning true runs everything waiting, as one batch. */
    private val signerReachable: StateFlow<Boolean>,
    /** The waiting-job count for one pubkey. */
    private val waitingCount: (String) -> Flow<Int>,
    private val onWake: () -> Unit = {},
    private val pollIntervalMillis: Long = 60_000,
    /** Runs once, in [start], before the queue's first pass: what the app does to the queue once per process. */
    private val onStart: suspend () -> Unit = {},
) {

    /**
     * How many things are waiting to send only because My Signet is not
     * answering: the rider's own queued jobs while logged in with Signet
     * unreachable, and nothing otherwise. A job waiting for signal is not
     * counted -- that is not something opening My Signet would fix.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val pendingSendCount: Flow<Int> =
        combine(activePubkey, signerReachable) { pubkey, reachable -> pubkey.takeUnless { reachable } }
            .distinctUntilChanged()
            .flatMapLatest { pubkey -> if (pubkey == null) flowOf(0) else waitingCount(pubkey) }
            .distinctUntilChanged()

    fun start() {
        scope.launch {
            // Before the first pass of its own, so what it revives is in the queue for that pass. My Signet is
            // seldom answering this early, so the revived jobs usually go on its kick rather than here.
            runCatching { onStart() }
            runCatching { processor.runPending() }
        }
        scope.launch {
            online.collect { online ->
                if (online) {
                    onWake()
                    runCatching { processor.runPending() }
                }
            }
        }
        // My Signet answering again is the kick that runs the batch: every
        // job that sat out the quiet spell goes now, one after another, in
        // one run rather than one per poll.
        scope.launch {
            signerReachable.filter { it }.collect { runCatching { processor.runPending() } }
        }
        scope.launch {
            while (isActive) {
                // Not while the phone has no network. Every pass offline used
                // to cost each queued job one of its five attempts -- the
                // relay pool times out after ten seconds, every publish comes
                // back TimedOut, the job throws -- so a rider who queued a
                // share where there was no signal had it FAILED five minutes
                // later without a byte having left the phone. The runner
                // itself refuses too ([NoNetworkYet]); this saves the ten
                // seconds of waiting to find out.
                if (online.value) runCatching { processor.runPending() }
                delay(pollIntervalMillis)
            }
        }
    }

    fun kick() {
        scope.launch { runCatching { processor.runPending() } }
    }

    fun retry(jobId: String) {
        scope.launch {
            processor.retry(jobId)
            runCatching { processor.runPending() }
        }
    }
}
