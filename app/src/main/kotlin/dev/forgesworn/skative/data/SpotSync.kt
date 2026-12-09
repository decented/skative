package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.social.FeedIngest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The Spots tab's half of the network: kind 30581 records, kind 1985 flags and
 * kind 31000 ownership claims for the region the rider is in (decisions-v0.2
 * §12).
 *
 * Deliberately not started with the process, unlike [dev.forgesworn.skative.social.FeedSync].
 * A rider who never opens the Spots tab should not be paying for a
 * subscription to two thousand parks; this opens when the tab does and closes
 * when it goes away.
 *
 * The query is by geohash prefix, not by author: the point of the directory is
 * that a stranger who fixed the opening hours of your local park is useful.
 * That makes everything arriving here untrusted, which is why nothing is
 * written straight through -- [SpotsRepository.ingestRecord] parses it and
 * [dev.forgesworn.skative.core.SpotMerge] decides whether it is shown.
 *
 * One consumer, like the feed's, so three relays delivering the same record
 * cannot race each other into a read-modify-write.
 */
class SpotSync(
    private val spots: SpotsRepository,
    private val pool: RelayPool,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null
    private var regions: List<String> = emptyList()

    /** The prefixes currently subscribed to, so a screen can say what it is watching. */
    fun regions(): List<String> = regions

    /**
     * Opens the subscription for [riderGeohash] and the regions of the spots
     * already on the device. Safe to call again -- a new location closes the
     * old subscription and opens a new one -- and a no-op when the regions
     * have not changed.
     */
    suspend fun start(scope: CoroutineScope, riderGeohash: String?, knownGeohashes: List<String>) {
        val wanted = SpotRegions.forSubscription(riderGeohash, knownGeohashes)
        // Nothing to watch -- the rider cleared their area (§46) -- so stop
        // watching where they were rather than leave it open.
        if (wanted.isEmpty()) return stop()
        mutex.withLock {
            // A pump whose scope has gone (the screen that started it was
            // cleared) is not a live subscription, whatever the list says.
            if (wanted == regions && subscriptions.isNotEmpty() && pump?.isActive == true) return
            closeLocked()
            regions = wanted
            val queue = Channel<NostrEvent>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (event in queue) runCatching { ingest(event) }
            }
            val filters = mutableListOf(
                Filter(kinds = listOf(SkativeKinds.SPOT), tags = mapOf("g" to wanted), limit = RECORD_LIMIT),
                Filter(kinds = listOf(SkativeKinds.SPOT_FLAG), tags = mapOf("g" to wanted), limit = FLAG_LIMIT),
            )
            ownershipFilter(wanted)?.let { filters += it }
            subscriptions += pool.subscribe(filters) { event -> queue.trySend(event) }
        }
    }

    /** A one-shot pull, for pull-to-refresh and for a tab opened while offline. */
    suspend fun refreshOnce(riderGeohash: String?, knownGeohashes: List<String>) {
        val wanted = SpotRegions.forSubscription(riderGeohash, knownGeohashes)
        if (wanted.isEmpty()) return
        val filters = mutableListOf(
            Filter(kinds = listOf(SkativeKinds.SPOT), tags = mapOf("g" to wanted), limit = RECORD_LIMIT),
            Filter(kinds = listOf(SkativeKinds.SPOT_FLAG), tags = mapOf("g" to wanted), limit = FLAG_LIMIT),
        )
        ownershipFilter(wanted)?.let { filters += it }
        pool.query(filters).forEach { runCatching { ingest(it) } }
    }

    suspend fun stop() = mutex.withLock { closeLocked() }

    private suspend fun closeLocked() {
        subscriptions.forEach { subscription -> runCatching { subscription.close() } }
        subscriptions = mutableListOf()
        pump?.cancel()
        pump = null
        inbound?.close()
        inbound = null
        regions = emptyList()
    }

    /**
     * The filter for the ownership claims of the spots in [regions].
     *
     * A kind 31000 carries no geohash -- it is an attestation about a spot id,
     * not about a place -- so "claims near me" can only be spelled as the
     * spots that are near me. It used to be spelled `#spot`, which NIP-01 does
     * not index: a relay is free to ignore a multi-letter tag, and one that
     * does not ignore it rejects the REQ, so this subscription came back empty
     * either way. An attestation's own `d` is `ownership:<spot id>` (or
     * `verifier:<spot id>`), and `d` is a letter -- see [SpotQueries].
     *
     * Null when there are no spots, because a filter with an empty tag list
     * matches nothing and a relay is entitled to say so.
     */
    private suspend fun ownershipFilter(regions: List<String>): Filter? {
        val ids = runCatching { spots.spotIdsInRegions(regions) }.getOrDefault(emptyList())
        val identifiers = SpotQueries.ownershipIdentifiers(ids)
        if (identifiers.isEmpty()) return null
        return Filter(
            kinds = listOf(SkativeKinds.VOUCH),
            tags = mapOf("d" to identifiers),
            limit = OWNERSHIP_LIMIT,
        )
    }

    private suspend fun ingest(event: NostrEvent) {
        // A record dated in the future would win every "newest wins" contest
        // here forever: a spot's own row, a flag's place in the list, an
        // ownership claim. `created_at` is whatever the author typed, so it is
        // checked before any of those comparisons, not after.
        if (!FeedIngest.notFromTheFuture(event.createdAt, now() / 1000)) return
        when (event.kind) {
            SkativeKinds.SPOT -> spots.ingestRecord(event)
            SkativeKinds.SPOT_FLAG -> spots.ingestFlag(event)
            // Kind 31000 is NIP-VA's one kind: a vouch, an ownership claim or a
            // verifier's word. The repository decides which, and re-verifies a
            // domain claim before it counts for anything.
            SkativeKinds.VOUCH -> spots.ingestOwnership(event)
        }
    }

    companion object {
        /** A region at precision 4 is about 20 km; a few hundred records covers one. */
        private const val RECORD_LIMIT = 500
        private const val FLAG_LIMIT = 200
        private const val OWNERSHIP_LIMIT = 200
    }
}
