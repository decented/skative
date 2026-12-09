package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.Signer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Where a decrypted status record is kept.
 *
 * An interface so the sync can be tested without DataStore, and so the only
 * thing this class knows about the cache is that it takes a status and can be
 * told there is none. [FeedPreferences] is the implementation.
 */
interface DependantStatusCache {
    suspend fun setDependantStatus(status: SignetDependantStatus.Status?, rawToken: String? = null)

    suspend fun readStatus(): CachedDependantStatus
    suspend fun bindStatus(binding: String?)
}

data class CachedDependantStatus(
    val binding: String? = null,
    val stage: SignetDependantStatus.Stage? = null,
    val createdAt: Long = 0,
    /** The id of the record behind [createdAt], so a replay of it is recognised. Null when not known. */
    val eventId: String? = null,
)

/** The relay operations needed to test status decisions without a socket. */
interface StatusRelays {
    suspend fun query(filters: List<Filter>): List<NostrEvent>

    /**
     * A one-shot query that also says whether any relay finished answering. [query] gives an empty list for a relay
     * that timed out exactly as for one with nothing to say, which is not a distinction a stage read can lose.
     */
    suspend fun queryResult(filters: List<Filter>): dev.forgesworn.skative.net.PoolQueryResult

    suspend fun subscribe(filters: List<Filter>, onEvent: (NostrEvent) -> Unit): PoolSubscription

    /**
     * Whether any relay is connected to be asked. A query with none answers "nothing" the same way a relay with
     * nothing to say does, and [SignetStatusSync] must not take the first for the second.
     */
    val connected: Boolean get() = true

    companion object {
        fun of(pool: RelayPool): StatusRelays = object : StatusRelays {
            override val connected: Boolean
                get() = pool.health.value.values.any { it == dev.forgesworn.skative.net.RelayHealth.CONNECTED }

            override suspend fun query(filters: List<Filter>): List<NostrEvent> = pool.query(filters)

            override suspend fun queryResult(filters: List<Filter>) = pool.queryResult(filters)

            override suspend fun subscribe(
                filters: List<Filter>,
                onEvent: (NostrEvent) -> Unit,
            ): PoolSubscription = pool.subscribe(filters = filters, onEvent = onEvent)
        }
    }
}

/**
 * Reads My Signet's word about this device, and caches it (§14).
 *
 * A guardian publishes one replaceable kind 30078 per dependant, `d` =
 * `signet:dependant-status`, addressed with a `p` tag to the device's NIP-46
 * transport pubkey and encrypted to it. Skative already holds both halves of
 * that pairing, so this needs no new permission, no new scope and no new QR.
 *
 * Three rules decide what is cached, and each of them leans the same way --
 * towards *not* silently opening the feed:
 *
 * - **Only a Signet identity is read at all.** A stage cached against a local
 *   key is stale data, not an instruction, so switching away from Signet
 *   forgets it rather than leaving it to be obeyed later.
 * - **The newest record wins**, by the event's own `created_at`, because kind
 *   30078 is replaceable and two relays will disagree about which copy they
 *   still hold. The rule, in full:
 *   1. The high-water mark is the `created_at` and (lower-case) id of the
 *      newest record ever accepted. It never moves backwards, and it is kept
 *      with the pairing, so it survives a restart.
 *   2. A record with a later `created_at` than the mark is applied.
 *   3. A record with the same `created_at` is applied only if its stage is
 *      strictly tighter than the one held ([SignetDependantStatus.permissiveness];
 *      an unreadable record counts as the tightest), so on a tie the tighter
 *      stage wins whichever arrived first. A replay of the mark's own record
 *      is ignored.
 *   4. A record with an earlier `created_at` is ignored.
 *   A record dated in the future is accepted like any other, so a guardian
 *   phone with a fast clock can hold a stage until its date passes (known,
 *   and to be fixed with My Signet's publisher).
 * - **An unreadable record from the paired endpoint stays closed.** Its
 *   timestamp is retained with UNKNOWN so an older permission cannot replay
 *   over it. A record from another author or addressed elsewhere is ignored.
 */
class SignetStatusSync(
    private val signers: SignerProvider,
    private val relays: StatusRelays,
    private val cache: DependantStatusCache,
    /** See [ADULT_INFERENCE_OPENS_GATES]. A test of the switched-on path passes true. */
    private val adultInferenceOpensGates: Boolean = ADULT_INFERENCE_OPENS_GATES,
) {

    /**
     * What this pairing's status read has established.
     *
     * [stage] is the guardian's stage (UNKNOWN when nothing readable has been
     * read, null only alongside [likelyAdult]).
     */
    data class Policy(
        val stage: SignetDependantStatus.Stage? = SignetDependantStatus.Stage.UNKNOWN,
        /**
         * The gate-facing adult answer: what the Everyone feed, Public sharing,
         * RSVP publishing and coach contact links read. True only when
         * [likelyAdult] holds **and** [ADULT_INFERENCE_OPENS_GATES] is on, so
         * with the switch off those gates open only on a guardian's
         * `full-autonomy`, as they did before 2026-10-12.
         */
        val unmanaged: Boolean = false,
        /**
         * The persona signs as its own endpoint and an answered query found no
         * record for it: probably an adult, but not a positive signal (see
         * [ADULT_INFERENCE_OPENS_GATES]). Read **only** by [dependant], for the
         * U18 report filter and report privacy. It must never open a
         * publishing gate or the strangers' feed; [unmanaged] is for that.
         */
        val likelyAdult: Boolean = false,
    ) {
        /**
         * Whether the child defaults apply: the U18 report filter, "It's fine"
         * limits and private-only reports (report abuse v1a, decisions 1-3, as
         * amended by decisions v0.2 §57).
         *
         * **Fails closed.** A Signet identity is a dependant unless it is
         * [likelyAdult] with no stage, or its guardian's stage is
         * `full-autonomy`. Every other answer -- an affirmative dependant
         * stage, UNKNOWN (an unreadable record, a token this build does not
         * know, a pairing with no endpoint key), and a stage not yet read --
         * counts as a dependant. The one place this rule is written.
         */
        val dependant: Boolean
            get() = !(likelyAdult && stage == null) && stage != SignetDependantStatus.Stage.FULL_AUTONOMY
    }
    internal data class Pairing(val cacheKey: String, val generation: Long)
    private data class BoundPolicy(val binding: Pairing?, val policy: Policy)
    private val policyState = MutableStateFlow(BoundPolicy(null, Policy()))

    /** The policy for the current pairing, or null when logged out. */
    private fun current(read: BoundPolicy): Policy? {
        val now = binding() ?: return null
        return if (read.binding == now) read.policy else Policy()
    }

    /** A result belongs to one rider and endpoint; a new pairing starts closed immediately. */
    val policy: Flow<Policy> = combine(signers.activePubkey, signers.signetConnection, signers.signInGeneration, policyState) { _, _, _, read ->
        current(read) ?: Policy()
    }.distinctUntilChanged()

    /**
     * Whether the rider gets the child defaults right now ([Policy.dependant]).
     * Logged out there is no rider, so this is false, as it always was.
     * Worked out in the same step as [policy] so a change of rider can never
     * pair the new rider with the old rider's answer, even for one emission.
     */
    val dependant: Flow<Boolean> = combine(signers.activePubkey, signers.signetConnection, signers.signInGeneration, policyState) { _, _, _, read ->
        current(read)?.dependant ?: false
    }.distinctUntilChanged()

    /** [dependant], now: for a decision taken at a tap or in a job. */
    suspend fun isDependantNow(): Boolean = dependant.first()

    private var sawStatus = false

    private val mutex = Mutex()
    private var subscription: PoolSubscription? = null

    /**
     * Everything that arrives, in one queue.
     *
     * Three relays deliver the same replaceable record within a few
     * milliseconds of each other, and ingesting them concurrently made
     * [newestSeen] a check-then-set with a gap in the middle: both records read
     * the same high-water mark, both passed, and the *loser* wrote last. Since
     * the older record is often the more permissive stage, that race resolved
     * in exactly the direction a guardian's tightening must never resolve.
     *
     * One consumer, holding [ingestLock], makes it impossible rather than
     * unlikely -- the same shape [dev.forgesworn.skative.social.FeedSync] uses,
     * for the same reason.
     */
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null

    /** Guards [newestSeen], [boundTo] and the write to the cache, as one decision. */
    private val ingestLock = Mutex()

    /**
     * The `created_at` of the newest record already believed.
     *
     * Kind 30078 is replaceable, and three relays will each deliver whichever
     * copy they still hold. Without this, a slow relay's older record would
     * overwrite a guardian's newer one -- and since the older one may be the
     * permissive stage, in exactly the direction that must not happen by
     * accident.
     */
    @Volatile
    private var newestSeen: Long = 0

    /** The lower-case id of the record behind [newestSeen], when known, so a replay of it is ignored. */
    @Volatile
    private var newestSeenId: String? = null

    /** The id of an accepted record whose save failed: the mark has moved past it, the stage reads closed. */
    private var unsavedId: String? = null

    /** One status read at a time, whoever asked: the start-up read, a report, or [retry]. */
    private val refreshLock = Mutex()

    /** The retry of an unanswered first read ([retryUntilRead]). Guarded by [mutex]. */
    private var retry: Job? = null

    /**
     * Which pairing the cache and [newestSeen] currently belong to.
     *
     * A stage is a fact about *one guardian and one rider*, not about the
     * app. Two things can change underneath it while the phone stays logged
     * in: the rider can re-pair to a different bunker (a new
     * endpoint key), and a guardian can hand the same bunker to a sibling (a
     * new rider pubkey). Either one makes the cached stage somebody else's,
     * and -- worse -- leaves [newestSeen] holding a high-water mark set by a
     * guardian who no longer has anything to do with this device, which would
     * silently swallow the new guardian's first record.
     */
    private var boundTo: Pairing? = null

    /**
     * The pairing for which a read has **finished**, successfully, at least once (report abuse v1a, Q1).
     * A fresh pairing has no known stage, so a report waits for [attemptFinished]. An answered empty query
     * counts as finished, but only the persona's own endpoint can also make the [policy] [Policy.likelyAdult].
     */
    @Volatile
    private var attemptedFor: Pairing? = null

    /** Whether a read has finished for the current sign-in (and pairing). False when logged out. */
    fun attemptFinished(): Boolean {
        val now = binding() ?: return false
        return attemptedFor == now
    }

    /**
     * Makes sure a read has finished for the current sign-in, trying one now if none has, and says whether one
     * has. False means the relays could not be asked, so the stage is still unknown.
     */
    suspend fun ensureAttempted(): Boolean {
        if (attemptFinished()) return true
        refreshIfUnfinished()
        return attemptFinished()
    }

    /** Waits for any read in flight, and asks again only if that one did not finish either. */
    private suspend fun refreshIfUnfinished() {
        refreshLock.withLock {
            if (attemptFinished()) return@withLock
            refreshLocked()
        }
    }

    /** The pairing the cache would belong to right now, or null when logged out. */
    private fun binding(): Pairing? {
        val rider = signers.activePubkey.value ?: return null
        return Pairing("$rider@${signers.signetEndpointPubkey().orEmpty()}", signers.signInGeneration.value)
    }

    /** The filter for this device's own record. Public so a test and a log can read it. */
    fun filter(): Filter = SignetDependantStatus.filter(
        transportPubkey = signers.transportPubkey,
        // The bunker's endpoint key is the author. Pinning it is what stops
        // anybody else's kind 30078 addressed to this pubkey being read as a
        // guardian's instruction.
        guardianPubkey = signers.signetEndpointPubkey(),
    )

    /**
     * Drops the cache and the high-water mark when the pairing has changed.
     *
     * Called from both entry points, because either can be the first to run
     * after a re-pairing.
     */
    private suspend fun rebindIfNeeded(now: Pairing?) {
        if (now == boundTo) return
        boundTo = null
        attemptedFor = null
        unsavedId = null
        policyState.value = BoundPolicy(now, Policy())
        val stored = cache.readStatus()
        cache.bindStatus(now?.cacheKey)
        if (now != null && stored.binding == now.cacheKey) {
            newestSeen = stored.createdAt
            newestSeenId = stored.eventId?.lowercase()
            sawStatus = stored.stage != null
            policyState.value = BoundPolicy(now, Policy(stage = stored.stage ?: SignetDependantStatus.Stage.UNKNOWN))
        } else {
            newestSeen = 0
            newestSeenId = null
            sawStatus = now != null && stored.binding == null && stored.stage != null
            // Older caches had no pairing binding. Do not turn a remembered dependant into an adult on migration.
            if (sawStatus) cacheUnknown(now) else cache.setDependantStatus(null)
        }
        boundTo = now
    }

    /**
     * What is cached for a Signet pairing whose guardian key is unknown.
     *
     * A `nostrconnect://` handshake need not report the bunker's endpoint key,
     * and without it no kind 30078 addressed to this device can be told from
     * anybody else's. §14 wants the closed answer for a Signet identity, so
     * this writes an explicit UNKNOWN stage: [FeedGate] renders that as
     * "Managed by My Signet" with a reason, rather than as an ordinary
     * identity whose toggle happens to be off.
     */
    private suspend fun prepareRead(): Pairing? = ingestLock.withLock {
        val paired = binding()
        rebindIfNeeded(paired)
        if (paired == null) {
            attemptedFor = null
            cache.setDependantStatus(null)
            return@withLock null
        }
        if (binding() != paired) return@withLock null
        if (signers.signetEndpointPubkey() == null) {
            cacheUnknown(paired)
            attemptedFor = paired
            return@withLock null
        }
        paired
    }

    private suspend fun cacheUnknown(paired: Pairing?, createdAt: Long = 0, eventId: String? = null) {
        cache.setDependantStatus(
            SignetDependantStatus.Status(
                stage = SignetDependantStatus.Stage.UNKNOWN,
                rawStage = "",
                updatedAt = 0,
                guardianPubkey = signers.signetEndpointPubkey().orEmpty(),
                createdAt = createdAt,
                eventId = eventId,
            ),
        )
        policyState.value = BoundPolicy(paired, Policy())
    }

    /**
     * Opens the subscription, or closes it and forgets the cache when the
     * rider is not signing with Signet.
     *
     * Safe to call again on every identity change, which is exactly when it is
     * called.
     */
    suspend fun start(scope: CoroutineScope) {
        stop()
        val bound = prepareRead() ?: return
        val transport = signers.transportSigner
        // Unlimited: a status record arrives a handful of times in a session,
        // and dropping the one that closes the feed is not a trade worth
        // making.
        val queue = Channel<NostrEvent>(Channel.UNLIMITED)
        val consumer = scope.launch {
            for (event in queue) runCatching { ingest(event, transport, bound) }
        }
        val opened = runCatching {
            // The subscription callback is not a coroutine, and it must not
            // decide anything: it hands the record to the one consumer that
            // does.
            relays.subscribe(listOf(filter())) { event -> queue.trySend(event) }
        }.getOrNull()
        mutex.withLock {
            inbound = queue
            pump = consumer
            subscription = opened
        }
        retryUntilRead(scope)
    }

    /**
     * Keeps asking while the first read for this pairing has not finished (decisions v0.2 §57).
     *
     * A relay can be connected and still never answer the status query, and the start-up re-trigger fires only
     * when the pairing or the relays' connectedness changes; without this, an adult would sit on the closed
     * answers for the whole session. Tries again after [RETRY_FIRST_MS], doubling to at most [RETRY_CAP_MS].
     * Stops once a read finishes or the pairing changes, and [stop] cancels it (every [start] stops first, and
     * logging out restarts). Never runs a read alongside another: it waits on [refreshLock].
     */
    private suspend fun retryUntilRead(scope: CoroutineScope) {
        val bound = binding() ?: return
        mutex.withLock {
            retry?.cancel()
            retry = scope.launch {
                var wait = RETRY_FIRST_MS
                while (binding() == bound && !attemptFinished()) {
                    delay(wait)
                    if (binding() != bound) break
                    try {
                        refreshIfUnfinished()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A failed write is tried again on the next pass, like silence.
                    }
                    wait = (wait * 2).coerceAtMost(RETRY_CAP_MS)
                }
            }
        }
    }

    /** A one-shot read, for a screen that has just been opened. Waits for any read already in flight. */
    suspend fun refreshOnce() {
        refreshLock.withLock { refreshLocked() }
    }

    private suspend fun refreshLocked() {
        val bound = prepareRead() ?: return
        val transport = signers.transportSigner
        // Nobody to ask, or nobody answered at all: not an attempt that finished, so a waiting report keeps waiting.
        if (!relays.connected) return
        val result = runCatching { relays.queryResult(listOf(filter())) }.getOrNull() ?: return
        if (binding() != bound) return
        // Every copy, newest first. The mark makes the order irrelevant to the outcome; newest first just spares
        // the cache the older copies' writes.
        for (event in ordered(result.events)) ingest(event, transport, bound)
        // Finished only when at least one relay sent its end-of-stored-events marker. A query every relay timed out
        // on comes back empty too, and an adult's "no record" must not be taken from silence. Waiting for every relay
        // instead would hold reports for ever behind one dead one.
        ingestLock.withLock {
            if (binding() != bound || boundTo != bound) return@withLock
            if (result.answered) {
                attemptedFor = bound
                // My Signet's adult route signs as its endpoint, and a direct child install has a separate one
                // (signet-app child-bunker.ts / buildChildDirectRoutes). But a dependant used from a guardian's
                // phone, and a legacy phone-mode child, can present the same shape, so this is only "likely
                // adult": it opens the outward gates only behind [ADULT_INFERENCE_OPENS_GATES]. Any record seen,
                // even a future-dated one not believed, rules it out.
                val selfSigning = signers.signetEndpointPubkey()?.equals(signers.activePubkey.value, ignoreCase = true) == true
                // And only when every relay answered: one relay's empty answer
                // is that relay not holding the record, not there being none.
                if (selfSigning && !sawStatus && result.events.isEmpty() && result.complete) {
                    policyState.value = BoundPolicy(
                        bound,
                        Policy(stage = null, unmanaged = adultInferenceOpensGates, likelyAdult = true),
                    )
                }
            }
        }
    }

    suspend fun stop() {
        mutex.withLock {
            retry?.cancel()
            retry = null
            subscription?.let { runCatching { it.close() } }
            subscription = null
            pump?.cancel()
            pump = null
            inbound?.close()
            inbound = null
        }
    }

    /**
     * Decrypts one record and caches it, if it is newer than what is held.
     *
     * Returns the status it wrote, or null when the event was not ours to
     * read. Internal rather than private so a test can drive it with a real
     * [dev.forgesworn.skative.protocol.LocalSigner] pair and no relay at all.
     */
    internal suspend fun ingest(
        event: NostrEvent,
        transport: Signer,
        paired: Pairing? = binding(),
    ): SignetDependantStatus.Status? =
        ingestLock.withLock {
            if (paired == null || binding() != paired) return@withLock null
            // Read, decide and write under one lock. Split apart, two relays
            // delivering the same replaceable record both saw the old
            // high-water mark, both passed this line, and whichever finished
            // second won -- which is how an older, more permissive stage got to
            // overwrite a guardian's newer one.
            // The relay's `authors` filter is a request, not a guarantee. The
            // author is checked again here, against the endpoint key this
            // pairing actually named, because this is what decides what a child
            // sees.
            val guardian = signers.signetEndpointPubkey() ?: return@withLock null
            val addressed = event.kind == SignetDependantStatus.KIND && event.tagValue("d") == SignetDependantStatus.D_TAG &&
                event.tagValue("p")?.equals(transport.pubkeyHex, ignoreCase = true) == true && event.pubkey.equals(guardian, ignoreCase = true)
            if (!addressed) return@withLock null
            rebindIfNeeded(paired)
            val id = event.id.lowercase()
            // Older than the mark: ignored. The mark's own record again: already applied.
            // The one exception is a record whose save failed: it is tried again.
            val retry = id == newestSeenId && id == unsavedId
            if (event.createdAt < newestSeen || (id == newestSeenId && !retry)) return@withLock null
            val tie = event.createdAt == newestSeen && !retry
            val status = SignetDependantStatus.parse(event, transport, guardian)
            if (binding() != paired) return@withLock null
            // The guardian's word that this device is managed, so never an adult's empty read, applied or not.
            sawStatus = true
            if (tie) {
                // Two records in the same second: the tighter stage wins, whichever arrived first. An unreadable
                // one is UNKNOWN, which ranks as the tightest.
                val held = policyState.value.takeIf { it.binding == paired }?.policy?.stage
                val next = status?.stage ?: SignetDependantStatus.Stage.UNKNOWN
                if (held != null && SignetDependantStatus.permissiveness(next) >= SignetDependantStatus.permissiveness(held)) {
                    return@withLock null
                }
            }
            // From here the record is accepted. The mark moves first, in memory, and nothing after it can be
            // cancelled half-way: a write that failed, or a stop() that cut in after the write but before the mark,
            // used to leave the old mark standing, and a stale relay's older, looser record could then pass it.
            // If the write fails, the stage reads closed until the same record is delivered again and saved.
            withContext(NonCancellable) {
                newestSeen = event.createdAt
                newestSeenId = id
                try {
                    if (status == null) {
                        cacheUnknown(paired, event.createdAt, id)
                    } else {
                        cache.setDependantStatus(status.copy(eventId = id), rawToken = status.rawStage.takeIf { it.isNotEmpty() })
                        policyState.value = BoundPolicy(paired, Policy(stage = status.stage))
                    }
                    unsavedId = null
                    status
                } catch (failure: Throwable) {
                    unsavedId = id
                    policyState.value = BoundPolicy(paired, Policy())
                    throw failure
                }
            }
        }

    companion object {
        /**
         * Whether "this persona signs as its own endpoint and an answered query found no status record" may open
         * the outward gates (Public, the Everyone feed, RSVP publishing, coach contact links).
         *
         * Off (decisions v0.2 §57): it is an inference, not a positive adult signal, and My Signet can present a
         * child with the same shape -- a dependant used from a guardian's phone, and a legacy phone-mode paired
         * child. Switch it on only once My Signet publishes a positive adult (self) status record and this reader
         * checks for it. The U18 report filter and report privacy read [Policy.likelyAdult] either way.
         */
        const val ADULT_INFERENCE_OPENS_GATES = false

        /** The first wait before asking again after an unanswered read. */
        const val RETRY_FIRST_MS = 5_000L

        /** The longest wait between retries of an unanswered read. */
        const val RETRY_CAP_MS = 2 * 60_000L

        /**
         * The record to believe out of everything the relays sent.
         *
         * Kind 30078 is replaceable, so this is the same rule every reader of
         * a replaceable event applies: newest `created_at`, and on a tie the
         * lexicographically lower id, so two devices reading the same pair of
         * events reach the same answer.
         */
        fun newest(events: List<NostrEvent>): NostrEvent? = ordered(events).firstOrNull()

        /** Every status record in [events], in the order [newest] ranks them: newest first, lower id on a tie. */
        fun ordered(events: List<NostrEvent>): List<NostrEvent> =
            events.filter { it.kind == SignetDependantStatus.KIND }
                .sortedWith(compareByDescending<NostrEvent> { it.createdAt }.thenBy { it.id })
    }
}
