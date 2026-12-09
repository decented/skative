package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.SkativeProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The supporter badge's half of the network (decisions-v0.2 §13a).
 *
 * Two filters, and the asymmetry between them is the point.
 *
 * **Receipts** are asked for by recipient: `#p` = the project pubkey, kind
 * 9735. That is one filter for every supporter there has ever been, because a
 * zap receipt names who was paid and the project is the only recipient this
 * app cares about.
 *
 * **Attestations** are asked for by subject: kind 31000 from the project key,
 * `#p` = the pubkeys this device actually knows -- the rider's friends, the
 * verified owners of the listings on screen, and the authors in the feed.
 * Asking for every badge the project has ever issued would be asking a relay
 * for a list that grows without bound to answer a question about a dozen
 * people.
 *
 * Nothing runs at all while [SkativeProject.isConfigured] is false: with no
 * project key there is no `#p` value to filter on, and a filter naming 64
 * zeros is a filter asking a relay for events that cannot exist.
 */
class SupportSync(
    private val support: SupportRepository,
    private val pool: RelayPool,
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null
    private var watching: List<String> = emptyList()

    /** The pubkeys currently being asked about, so a screen can say what it is watching. */
    fun watching(): List<String> = watching

    /**
     * Opens the subscription for [pubkeys] -- friends, business owners, feed
     * authors -- plus the rider's own key, which is how their own badge
     * appears on the Identity screen.
     *
     * Safe to call again as the set grows; a no-op when it has not changed.
     * Only ever widens: [pubkeys] are added to what is already watched, so a
     * screen asking about one rider cannot narrow the container's
     * subscription for everybody else down to that one key.
     */
    suspend fun start(scope: CoroutineScope, pubkeys: Collection<String>) {
        if (!SkativeProject.isConfigured) return
        mutex.withLock {
            val wanted = subjects(watching, pubkeys)
            // A pump whose scope has gone (the screen that started it was
            // cleared) is not a live subscription, whatever the list says.
            if (wanted == watching && subscriptions.isNotEmpty() && pump?.isActive == true) return
            closeLocked()
            watching = wanted
            val queue = Channel<NostrEvent>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (event in queue) runCatching { ingest(event) }
            }
            subscriptions += pool.subscribe(filters(wanted)) { event -> queue.trySend(event) }
        }
    }

    /** A one-shot pull, for a screen opened while the sockets were still coming up. */
    suspend fun refreshOnce(pubkeys: Collection<String>) {
        if (!SkativeProject.isConfigured) return
        val wanted = pubkeys.map { it.lowercase() }.distinct().take(MAX_SUBJECTS)
        pool.query(filters(wanted)).forEach { runCatching { ingest(it) } }
    }

    suspend fun stop() = mutex.withLock { closeLocked() }

    private suspend fun closeLocked() {
        subscriptions.forEach { subscription -> runCatching { subscription.close() } }
        subscriptions = mutableListOf()
        pump?.cancel()
        pump = null
        inbound?.close()
        inbound = null
        watching = emptyList()
    }

    private fun filters(subjects: List<String>): List<Filter> = buildList {
        add(
            Filter(
                kinds = listOf(SkativeKinds.ZAP_RECEIPT),
                tags = mapOf("p" to listOf(SkativeProject.PROJECT_PUBKEY_HEX.lowercase())),
                limit = RECEIPT_LIMIT,
            ),
        )
        if (subjects.isNotEmpty()) {
            add(
                Filter(
                    kinds = listOf(SkativeKinds.SUPPORTER),
                    authors = listOf(SkativeProject.PROJECT_PUBKEY_HEX.lowercase()),
                    tags = mapOf("p" to subjects),
                    limit = ATTESTATION_LIMIT,
                ),
            )
        }
    }

    private suspend fun ingest(event: NostrEvent) {
        when (event.kind) {
            SkativeKinds.ZAP_RECEIPT -> support.ingestReceipt(event)
            // 31000 is NIP-VA's one kind; the repository checks the signer is
            // the project and the type is the badge before believing any of it.
            SkativeKinds.SUPPORTER -> support.ingestAttestation(event)
        }
    }

    companion object {
        /** As many pubkeys as one `#p` filter should be asked to carry. */
        const val MAX_SUBJECTS: Int = 200

        /**
         * What [start] watches next: everything [held] already, then [asked],
         * lower-cased, without repeats, capped at [MAX_SUBJECTS]. The keys
         * already held go first, so a long list from one screen cannot push
         * the rider and their friends out from under the cap.
         */
        internal fun subjects(held: List<String>, asked: Collection<String>): List<String> =
            (held + asked.map { it.lowercase() }).distinct().take(MAX_SUBJECTS)

        private const val RECEIPT_LIMIT = 500
        private const val ATTESTATION_LIMIT = 200
    }
}
