package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.CoachAttestations
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.SkativeVerifiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The network half of §21d's attested connections.
 *
 * Two filters, asked for in two quite different ways, and the asymmetry is
 * §21d's rather than this file's.
 *
 * **By subject.** Kind 31000, `#p` = the coaches this device has a reason to
 * know about -- the verified owners of the coach listings in its directory,
 * plus anybody it has already heard something about -- narrowed by `#l` to the
 * four coach types, so a relay is not asked to send every vouch and every
 * supporter badge those people have ever collected. Not by author: a venue's
 * owner and the rider who had a lesson are signers this device may never have
 * heard of, and whether their word counts is checked afterwards.
 *
 * **By author.** The pinned verifier key, whose qualifications and DBS checks
 * are the two things §21d says may never be self-declared. Asking for them by
 * author is not an optimisation -- it is the only way to be sure a listing
 * that *should* show "Qualified" is not left blank because the subject filter
 * missed it. A no-op while no verifier key is pinned, which is what
 * [SkativeVerifiers.isConfigured] answers.
 *
 * Nothing here decides whether anybody coaches anywhere. It fetches;
 * `CoachTrust` decides.
 */
class CoachSync(
    private val coaches: CoachesRepository,
    private val spots: SpotsRepository,
    private val pool: RelayPool,
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null
    private var watching: List<String> = emptyList()

    /** The coaches currently being asked about, so a screen can say what it is watching. */
    fun watching(): List<String> = watching

    /** Opens the subscription. Safe to call again as the set of known coaches grows. */
    suspend fun start(scope: CoroutineScope) {
        val wanted = subjects()
        mutex.withLock {
            if (wanted == watching && subscriptions.isNotEmpty()) return
            closeLocked()
            watching = wanted
            val queue = Channel<NostrEvent>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (event in queue) runCatching { coaches.ingest(event) }
            }
            filters(wanted).forEach { filter ->
                subscriptions += pool.subscribe(listOf(filter)) { event -> queue.trySend(event) }
            }
        }
    }

    /** A one-shot pull, for a screen opened while the sockets were still coming up. */
    suspend fun refreshOnce() {
        val wanted = subjects()
        val filters = filters(wanted)
        if (filters.isEmpty()) return
        pool.query(filters).forEach { runCatching { coaches.ingest(it) } }
    }

    suspend fun stop() = mutex.withLock { closeLocked() }

    /**
     * The coach pubkeys worth asking about.
     *
     * A coach's listing is a spot, so the coach's key is whoever has proved
     * that listing is theirs (§12) -- there is no other way for the app to
     * learn it, and that is deliberate: an attestation about a coach who has
     * never claimed their listing has nothing to attach to.
     *
     * Plus everybody already in the table, so a coach heard about once is not
     * forgotten the moment their listing is edited.
     */
    private suspend fun subjects(): List<String> {
        val directory = runCatching { spots.observeSpots().first() }.getOrDefault(emptyList())
        val coachIds = directory.filter { SpotCoaches.isCoach(it.kind) }.map { it.id }
        val owners = coachIds.flatMap { id ->
            runCatching { spots.owners(id).map { it.pubkey } }.getOrDefault(emptyList())
        }
        val known = runCatching { coaches.knownCoachPubkeys() }.getOrDefault(emptyList())
        return (owners + known)
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(MAX_SUBJECTS)
    }

    private suspend fun closeLocked() {
        subscriptions.forEach { subscription -> runCatching { subscription.close() } }
        subscriptions = mutableListOf()
        pump?.cancel()
        pump = null
        inbound?.close()
        inbound = null
        watching = emptyList()
    }

    /**
     * One filter per direction, and either may be absent.
     *
     * A device with no coach listings claimed yet still asks the verifier
     * filter, because the answer to "has anybody been qualified" does not
     * depend on this device having heard of them.
     */
    private fun filters(subjects: List<String>): List<Filter> = buildList {
        if (subjects.isNotEmpty()) {
            add(
                Filter(
                    kinds = listOf(SkativeKinds.ATTESTATION),
                    tags = mapOf("p" to subjects, "l" to CoachAttestations.TYPES),
                    limit = SUBJECT_LIMIT,
                ),
            )
        }
        val verifiers = SkativeVerifiers.pinned.filter { SkativeVerifiers.isPinned(it) }
        if (verifiers.isNotEmpty()) {
            add(
                Filter(
                    kinds = listOf(SkativeKinds.ATTESTATION),
                    authors = verifiers,
                    tags = mapOf("l" to CoachAttestations.VERIFIER_ONLY_TYPES),
                    limit = VERIFIER_LIMIT,
                ),
            )
        }
    }

    companion object {
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        /** As many coaches as one filter should be asked to carry. */
        private const val MAX_SUBJECTS = 100

        private const val SUBJECT_LIMIT = 300

        /**
         * The verifier has issued few of these and each one matters, so the
         * cap is generous -- and it is a cap on one key's own output, which
         * nobody else can inflate.
         */
        private const val VERIFIER_LIMIT = 500
    }
}
