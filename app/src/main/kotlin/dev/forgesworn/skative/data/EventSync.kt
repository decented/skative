package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeEvent
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.social.FeedIngest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The Events tab's half of the network: NIP-52 kinds 31922, 31923 and 31925
 * (decisions-v0.2 §13).
 *
 * Three questions, three filters, and each is a filter a relay can actually
 * answer:
 *
 * - **what is on near me**: `#t` = `skative` and `#g` = the same region
 *   prefixes [SpotSync] already watches. Both tags in one filter, so a relay
 *   ANDs them and a rider is not sent every calendar event in the world;
 * - **what is on at my parks**: `#g` at precision 8 -- about twenty metres,
 *   so one park -- for the spots the rider has a claim at. An event at a park
 *   they have skated matters wherever they are today, and the region filter
 *   would miss it the moment they drove home. Spelled by geohash rather than
 *   by `#spot` because NIP-01 indexes single-letter tags only, and a relay is
 *   free to ignore the rest;
 * - **who is coming, and what is off**: `#a` = the addresses of the events
 *   already on the device, asked of kind 31925 and of kind 31000. An RSVP
 *   carries no geohash -- it is an answer about an event, not about a place --
 *   so "the answers to what I can see" is the only way to spell it, and
 *   §18i's cancellations are the same question of a different kind: "has
 *   anybody said one of these is off". Two filters rather than one, because
 *   their sane limits differ by an order of magnitude -- an event has
 *   hundreds of answers and at most a handful of cancellations.
 *
 * Opened with the tab and closed with it, like [SpotSync] and for the same
 * reason: a rider who never opens Events should not be paying for a
 * subscription to everybody's jams. One consumer, so three relays delivering
 * the same event cannot race each other into a read-modify-write.
 */
class EventSync(
    private val events: EventsRepository,
    private val spots: SpotsRepository,
    private val pool: RelayPool,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null
    private var regions: List<String> = emptyList()

    fun regions(): List<String> = regions

    /**
     * Opens the subscription for [riderGeohash] and the regions of the spots
     * already on the device. A no-op when the regions have not changed.
     */
    suspend fun start(scope: CoroutineScope, riderGeohash: String?, knownGeohashes: List<String>) {
        val wanted = SpotRegions.forSubscription(riderGeohash, knownGeohashes)
        mutex.withLock {
            // A pump whose scope has gone (the screen that started it was
            // cleared) is not a live subscription, whatever the list says.
            if (wanted == regions && subscriptions.isNotEmpty() && pump?.isActive == true) return
            closeLocked()
            regions = wanted
            val filters = filters(wanted)
            if (filters.isEmpty()) return
            val queue = Channel<NostrEvent>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (event in queue) runCatching { ingest(event) }
            }
            subscriptions += pool.subscribe(filters) { event -> queue.trySend(event) }
        }
    }

    /** A one-shot pull, for the first open of the tab and for pull-to-refresh. */
    suspend fun refreshOnce(riderGeohash: String?, knownGeohashes: List<String>) {
        val wanted = SpotRegions.forSubscription(riderGeohash, knownGeohashes)
        val filters = filters(wanted)
        if (filters.isEmpty()) return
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
     * The filters worth sending, given what this device knows.
     *
     * Each is omitted when its tag list would be empty: a filter with no values
     * matches nothing, and a relay is entitled to say so rather than to guess
     * that an empty list meant "everything".
     */
    private suspend fun filters(regions: List<String>): List<Filter> = buildList {
        val kinds = listOf(SkativeKinds.EVENT_DATE, SkativeKinds.EVENT_TIME)
        if (regions.isNotEmpty()) {
            add(
                Filter(
                    kinds = kinds,
                    tags = mapOf("t" to listOf(SkativeEvent.HASHTAG), "g" to regions),
                    limit = EVENT_LIMIT,
                ),
            )
        }
        // By the spot's own geohash, not by `#spot`: NIP-01 indexes
        // single-letter tags only, so a relay was free to ignore the old
        // filter -- and the ones that do not ignore it reject the REQ. §13
        // already puts `g` at precision 8 on every Skative event, which is
        // about twenty metres and so names one park rather than a region.
        val spotGeohashes = SpotQueries.spotGeohashes(
            runCatching { spots.claimedSpotGeohashes() }.getOrDefault(emptyList()),
        )
        if (spotGeohashes.isNotEmpty()) {
            add(
                Filter(
                    kinds = kinds,
                    tags = mapOf("t" to listOf(SkativeEvent.HASHTAG), "g" to spotGeohashes),
                    limit = EVENT_LIMIT,
                ),
            )
        }
        val addresses = runCatching { events.knownAddresses() }.getOrDefault(emptyList())
        if (addresses.isNotEmpty()) {
            add(Filter(kinds = listOf(SkativeKinds.RSVP), tags = mapOf("a" to addresses), limit = RSVP_LIMIT))
            // §18i: "Cancelled by the venue". Kind 31000 carries every kind of
            // attestation Skative uses, so the `#a` is doing the narrowing --
            // an attestation about one of these addresses is about one of
            // these events. Whether the attester is allowed to say it is not a
            // question a relay could answer; that is derived at read time
            // against the spot's verified owners.
            add(
                Filter(
                    kinds = listOf(SkativeKinds.EVENT_CANCELLED),
                    tags = mapOf("a" to addresses),
                    limit = CANCELLATION_LIMIT,
                ),
            )
        }
    }

    private suspend fun ingest(event: NostrEvent) {
        // An RSVP is "one answer per rider per event", resolved by
        // `created_at`, and an event's own record is replaceable on the same
        // rule. A timestamp is whatever its author typed, so one dated next
        // year would be the last word on both of them for a year.
        if (!FeedIngest.notFromTheFuture(event.createdAt, now() / 1000)) return
        when (event.kind) {
            SkativeKinds.EVENT_DATE, SkativeKinds.EVENT_TIME -> events.ingestEvent(event)
            SkativeKinds.RSVP -> events.ingestRsvp(event)
            // The `#a` filter narrowed by event; the parser narrows by type,
            // and drops every other kind 31000 the same subscription may have
            // dragged in.
            SkativeKinds.EVENT_CANCELLED -> events.ingestCancellation(event)
        }
    }

    companion object {
        /** A region at precision 4 is about 20 km; a couple of hundred events covers one. */
        private const val EVENT_LIMIT = 200
        private const val RSVP_LIMIT = 500

        /**
         * A cancellation is one statement per venue per event, and a venue
         * that has cancelled a hundred of the events on this device has bigger
         * problems than a filter limit.
         */
        private const val CANCELLATION_LIMIT = 200
    }
}
