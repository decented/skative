package dev.forgesworn.skative.data

import dev.forgesworn.skative.data.db.ProfileEntity
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.protocol.FeedFilters
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.social.FeedIngest
import dev.forgesworn.skative.social.FeedRetention
import dev.forgesworn.skative.social.MuteRepository
import dev.forgesworn.skative.social.PublicFeedMapping
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.forgesworn.skative.protocol.SkativePart
import dev.forgesworn.skative.protocol.verify
import dev.forgesworn.skative.social.PartIngest
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Everyone feed's half of the network (§14).
 *
 * What it asks for is [FeedFilters]' business, and deliberately so: the filters
 * are the whole of the feed's content policy and they are unit-tested in
 * `protocol` without a relay. What this class owns is everything that happens
 * to an event *after* a relay sends it, and there are four rules, in order:
 *
 * 1. **Deduplicate by id.** Three relays send the same clip; the rider sees one
 *    card.
 * 2. **Intersect with [FeedFilters.isFeedEvent].** A relay that ignores a `#t`
 *    constraint, or answers `bail` with everything tagged `bail` anywhere on
 *    Nostr, does not get to fill a skate feed with something else.
 * 3. **Drop muted authors.** Before the row is written, not when it is read: a
 *    muted person's clips should not be sitting in the database waiting for a
 *    query to remember to exclude them.
 * 4. **Map, or drop.** [PublicFeedMapping] refuses anything that does not
 *    parse, has nothing playable, or carries a `d` tag that is not an
 *    identifier.
 *
 * Nothing here is trusted and nothing here is retained on purpose: the table
 * is a cache, and dropping it costs a rider nothing they made.
 */
class EveryoneFeedSync(
    private val db: SkativeDatabase,
    private val relays: StatusRelays,
    private val mutes: MuteRepository,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * The rider's own pubkey, read when it is needed rather than captured.
     *
     * [clearCache] has to be able to tell a stranger's mirrored claim from the
     * rider's own, and the identity can change under a running process. A
     * supplier rather than a [dev.forgesworn.skative.identity.SignerProvider]
     * because that is the only fact about the identity this class wants.
     */
    private val me: () -> String = { "" },
    private val canShow: () -> Boolean = { true },
    private val partCacheDir: File? = null,
) {

    private val mutex = Mutex()
    private var subscriptions = mutableListOf<PoolSubscription>()
    private var partWatcher: Job? = null
    private var partSubscription: PoolSubscription? = null

    /**
     * Everything that arrives, in one queue.
     *
     * Ingestion used to be a `scope.launch` per event, so two relays sending
     * the same clip ran two read-modify-writes at once: both checked
     * `byId(row.id)`, both found nothing, and both wrote -- restamping
     * `receivedAt` and running [prune] twice over a table the other was
     * deleting from. One consumer, holding [ingestLock], makes that impossible
     * rather than unlikely.
     */
    private var inbound: Channel<NostrEvent>? = null
    private var pump: Job? = null

    /** Held across a whole ingest: read the row, decide, write, prune. */
    private val ingestLock = Mutex()

    /**
     * A page of the feed, filtered by the chips, newest first.
     *
     * §33/§35: the rider's own clips stay out of their own Everyone feed, the
     * same as the Friends feed -- the feed answers "what have other riders
     * done?", and a rider's own clips already live in the Bag, the Timeline
     * and their sessions. Folded into the mute machinery rather than a second
     * query parameter -- see [FeedMutes.hiding] -- so the rider is just one
     * more pubkey never shown, split the same way between the SQL `NOT IN`
     * and the page-side filter.
     */
    fun observe(
        sport: String,
        bailsOnly: Boolean,
        sketchyOnly: Boolean,
        muted: Set<String>,
        limit: Int,
    ): Flow<List<PublicFeedEntity>> {
        if (!canShow()) return flowOf(emptyList())
        val split = FeedMutes.split(FeedMutes.hiding(me(), muted))
        return db.publicFeedDao().observePage(
            sport = sport,
            bailsOnly = bailsOnly,
            sketchyOnly = sketchyOnly,
            muted = split.inQuery,
            limit = limit,
        ).let { rows ->
            if (split.overflow.isEmpty()) rows
            else rows.map { page -> page.filterNot { it.authorPubkey.lowercase() in split.overflow } }
        }
    }

    fun observeClip(id: String, muted: Set<String>) = visibleRows(db.publicFeedDao().observeClip(id), muted)

    fun observeBrand(brandId: String, muted: Set<String>) =
        visibleRows(db.publicFeedDao().observeTaggedWithBrand(brandId), muted)

    private fun visibleRows(rows: Flow<List<PublicFeedEntity>>, muted: Set<String>): Flow<List<PublicFeedEntity>> {
        if (!canShow()) return flowOf(emptyList())
        val hidden = FeedMutes.hiding(me(), muted).map { it.lowercase() }.toSet()
        return rows.map { page -> page.filterNot { it.authorPubkey.lowercase() in hidden } }
    }

    /** The kind 0 cache, keyed by lower-case pubkey. */
    fun observeProfiles(): Flow<Map<String, ProfileEntity>> =
        db.profileDao().observeAll().map { rows -> rows.associateBy { it.pubkey } }

    /**
     * Opens the subscription: recent videos and claims, plus the bails.
     *
     * `since` is seven days, not "everything": a feed is what is happening,
     * and a relay asked for the whole of its history answers with whatever it
     * feels like and takes a minute doing it. `limit` is per relay, per filter,
     * which is what a NIP-01 limit means.
     */
    suspend fun start(scope: CoroutineScope) {
        stop()
        val since = now() / 1000 - WINDOW_SECONDS
        // Unlimited: a busy relay's backlog arrives faster than SQLite takes
        // it, and a bounded queue would drop clips rather than wait.
        val queue = Channel<NostrEvent>(Channel.UNLIMITED)
        val consumer = scope.launch {
            for (event in queue) runCatching { ingest(event) }
        }
        val opened = runCatching {
            relays.subscribe(FeedFilters.everyone(since = since, limit = PAGE_LIMIT)) { event ->
                queue.trySend(event)
            }
        }.getOrNull()
        val bails = runCatching {
            relays.subscribe(FeedFilters.bails(since = since, limit = PAGE_LIMIT)) { event ->
                queue.trySend(event)
            }
        }.getOrNull()
        // §30: a dedicated subscription, for the same reason `bails` has one
        // -- a busy relay's `limit` on the general feed can fill with landed
        // clips before a sketchy one scrolls into the page.
        val sketchy = runCatching {
            relays.subscribe(FeedFilters.sketchy(since = since, limit = PAGE_LIMIT)) { event ->
                queue.trySend(event)
            }
        }.getOrNull()
        mutex.withLock {
            inbound = queue
            pump = consumer
            subscriptions = listOfNotNull(opened, bails, sketchy).toMutableList()
        }
        // Only authors of cached parts, and only part coordinates/part video IDs are acted on below.
        // This does not add a strangers' claim-deletion intake.
        partWatcher = scope.launch {
            db.publicFeedDao().observePartAuthors().distinctUntilChanged().collect { authors ->
                val filters = authors.chunked(100).map { dev.forgesworn.skative.protocol.Filter(kinds = listOf(5), authors = it, limit = 500) }
                val openedPart = if (filters.isEmpty()) null else runCatching {
                    relays.subscribe(filters) { queue.trySend(it) }
                }.getOrNull()
                var registered = false
                try {
                    mutex.withLock {
                        if (inbound !== queue) return@withLock
                        partSubscription?.let { runCatching { it.close() }; subscriptions.remove(it) }
                        partSubscription = openedPart
                        openedPart?.let { subscriptions += it }
                        registered = true
                    }
                } finally { if (!registered) openedPart?.let { runCatching { it.close() } } }
            }
        }
    }

    suspend fun stop() {
        mutex.withLock {
            partWatcher?.cancel(); partWatcher = null; partSubscription = null
            subscriptions.forEach { runCatching { it.close() } }
            subscriptions = mutableListOf()
            pump?.cancel()
            pump = null
            inbound?.close()
            inbound = null
        }
    }

    /** Pull to refresh: the same seven-day window, fetched once. */
    suspend fun refreshOnce() {
        val since = now() / 1000 - WINDOW_SECONDS
        ingestAll(query(FeedFilters.everyone(since = since, limit = PAGE_LIMIT)))
        ingestAll(query(FeedFilters.bails(since = since, limit = PAGE_LIMIT)))
        ingestAll(query(FeedFilters.sketchy(since = since, limit = PAGE_LIMIT)))
    }

    /**
     * "Load older": the same filters, ending where the oldest row held begins.
     *
     * Returns how many new rows landed, so the screen can say "that is all
     * there is" rather than spinning at somebody who has reached the end of
     * what the relays keep.
     */
    suspend fun loadOlder(): Int {
        val oldest = db.publicFeedDao().oldestCreatedAt() ?: return 0
        val until = oldest - 1
        val since = now() / 1000 - MAX_WINDOW_SECONDS
        if (until <= since) return 0
        val filters = FeedFilters.everyone(since = since, limit = PAGE_LIMIT).map { it.copy(until = until) } +
            FeedFilters.bails(since = since, limit = PAGE_LIMIT).map { it.copy(until = until) } +
            FeedFilters.sketchy(since = since, limit = PAGE_LIMIT).map { it.copy(until = until) }
        return ingestAll(query(filters))
    }

    private suspend fun query(filters: List<Filter>): List<NostrEvent> =
        runCatching { relays.query(filters) }.getOrDefault(emptyList())

    private suspend fun ingestAll(events: List<NostrEvent>): Int {
        var written = 0
        FeedIngest.dedupe(events).forEach { if (ingest(it)) written++ }
        return written
    }

    /** Returns whether a row was written. Never throws on a stranger's event. */
    internal suspend fun ingest(event: NostrEvent): Boolean = ingestLock.withLock {
        if (!canShow()) return@withLock false
        if (event.kind == 5) {
            if (!event.verify()) return@withLock false
            for (tag in event.tags.filter { it.size >= 2 }) {
                if (tag[0] == "a" && SkativePart.parseAddress(tag[1])?.first == event.pubkey.lowercase())
                    PartIngest(db, partCacheDir, now).withdraw(tag[1], event.pubkey, event.createdAt)
                if (tag[0] == "e") {
                    val held = db.publicFeedDao().byId(tag[1])
                    if (held != null && held.partChapters != null && held.authorPubkey == event.pubkey.lowercase() && held.createdAt <= event.createdAt)
                        db.publicFeedDao().deleteByIds(listOf(held.id))
                }
            }
            return@withLock false
        }
        if (event.kind == PROFILE_KIND) return@withLock ingestProfile(event)
        if (!FeedIngest.accepts(event, mutes.muted(), now() / 1000)) return@withLock false
        val row = PublicFeedMapping.toRow(event, now()) ?: return@withLock false
        if (row.partChapters != null && row.claimAddress != null) {
            val held = db.remoteWithdrawalDao().byAddress(row.authorPubkey, row.claimAddress)
            if (held != null && row.createdAt <= held.withdrawnAt) return@withLock false
            val manifest = db.remotePartDao().byAddress(row.claimAddress)
            if (manifest != null && row.createdAt < manifest.createdAt) return@withLock false
            val newer = db.publicFeedDao().byClaimAddress(row.claimAddress, row.authorPubkey)
            if (newer != null && newer.createdAt > row.createdAt) return@withLock false
            db.publicFeedDao().deletePartBefore(row.claimAddress, row.authorPubkey, row.createdAt - 1)
        }
        // Deduplicated by primary key, but checked first so a re-delivery does
        // not restamp `receivedAt` and disturb nothing else.
        if (db.publicFeedDao().byId(row.id) != null) return@withLock false
        db.publicFeedDao().upsert(row)
        // Report abuse v1a, decision 6: when the app first saw this pubkey.
        dev.forgesworn.skative.social.SeenPubkeys.note(db, row.authorPubkey, now())
        prune()
        true
    }

    /**
     * Drops whatever has fallen out of the window (§14).
     *
     * On every write rather than on a timer: the table is a cache of
     * strangers' clips, which on a child's phone is the one table on it whose
     * contents nobody chose, and a background job that never runs is not a
     * bound. [FeedRetention] holds the rule; this is the two queries it needs.
     * Profiles go with the rows that referenced them -- a name cached for
     * somebody whose clip is gone is a stranger's identity kept for nothing.
     */
    internal suspend fun prune() {
        val expired = FeedRetention.expired(db.publicFeedDao().stamps(), now() / 1000)
        if (expired.isEmpty()) return
        expired.chunked(DELETE_CHUNK).forEach { db.publicFeedDao().deleteByIds(it) }
        db.profileDao().pruneOrphans()
    }

    /**
     * Forgets the whole feed, because it has been closed to this rider.
     *
     * Called when [dev.forgesworn.skative.protocol.FeedGate] shuts -- the
     * rider turned the switch off, a guardian moved the stage, or the identity
     * changed. §14's feed being off means it is not there, and leaving a cache
     * of strangers' clips and names behind would make "off" a rendering
     * decision rather than a real one.
     *
     * `remote_claims` goes too, for the strangers in it. Opening a clip from
     * the open feed fetches the kind 30580 behind it so the rider can read and
     * vouch for it, and that row outlives the feed -- and, worse, its author
     * goes into the sponsorship subscription's `#p` list on the next launch, so
     * every relay this device connects to would be told whose clip the rider
     * once tapped. Friends' claims and the rider's own stay: those are not the
     * feed's, and one of them may hold the only copy of a content key.
     */
    suspend fun clearCache() {
        stop()
        db.publicFeedDao().clear()
        db.profileDao().clear()
        db.remoteClaimDao().deleteStrangersForContacts(me().lowercase(), emptyList())
    }

    /**
     * Fetches the kind 0 for whoever the feed has shown lately.
     *
     * One filter with an `authors` list rather than one REQ per author -- forty
     * cards must not be forty subscriptions -- and nobody whose profile was
     * read within [PROFILE_TTL_MS] is asked about again. A pubkey that answers
     * with nothing still gets a row, so the next scroll does not ask for it
     * forty more times.
     */
    suspend fun refreshProfiles() {
        val authors = db.publicFeedDao().authors().map { it.lowercase() }.distinct()
        if (authors.isEmpty()) return
        val fresh = db.profileDao().freshSince(now() - PROFILE_TTL_MS).map { it.lowercase() }.toSet()
        val wanted = authors.filterNot { it in fresh }.take(MAX_PROFILE_AUTHORS)
        if (wanted.isEmpty()) return
        val events = query(listOf(Filter(kinds = listOf(PROFILE_KIND), authors = wanted, limit = wanted.size)))
        events.forEach { runCatching { ingestProfile(it) } }
        // Whoever did not answer is still recorded as asked, so the TTL
        // applies to the question and not only to the answer.
        val answered = events.map { it.pubkey.lowercase() }.toSet()
        wanted.filterNot { it in answered }.forEach { pubkey ->
            if (db.profileDao().byPubkey(pubkey) == null) {
                db.profileDao().upsert(ProfileEntity(pubkey = pubkey, fetchedAt = now()))
            }
        }
    }

    private suspend fun ingestProfile(event: NostrEvent): Boolean {
        if (event.kind != PROFILE_KIND) return false
        val existing = db.profileDao().byPubkey(event.pubkey.lowercase())
        if (existing != null && existing.createdAt > event.createdAt) return false
        dev.forgesworn.skative.social.SeenPubkeys.note(db, event.pubkey, now())
        db.profileDao().upsert(parseProfile(event, now()))
        return true
    }

    companion object {
        /** NIP-01's metadata event. Not a Skative kind, so not in SkativeKinds. */
        const val PROFILE_KIND: Int = 0

        /** Seven days: §14's feed is what is happening, not an archive. */
        const val WINDOW_SECONDS: Long = 7L * 24 * 60 * 60

        /** How far back "load older" will ever reach. */
        const val MAX_WINDOW_SECONDS: Long = 90L * 24 * 60 * 60

        /** Per relay, per filter, as NIP-01 means it. */
        const val PAGE_LIMIT: Int = 200

        /** A day. A name changes rarely and a relay should not be asked hourly. */
        const val PROFILE_TTL_MS: Long = 24L * 60 * 60 * 1000

        /** One `authors` filter, not an unbounded one. */
        const val MAX_PROFILE_AUTHORS: Int = 200

        /** SQLite's variable limit is 999; a delete stays well inside it. */
        const val DELETE_CHUNK: Int = 400

        private val JSON = Json { ignoreUnknownKeys = true }

        /** How long a stranger's display name may be once cleaned up. */
        const val MAX_NAME: Int = 64

        /**
         * A kind 0, as thinly as the feed needs it. Never throws: an
         * unparseable profile is still a pubkey that was asked about, and a row
         * with empty fields is what stops it being asked about again.
         */
        fun parseProfile(event: NostrEvent, fetchedAt: Long): ProfileEntity {
            val obj = runCatching { JSON.parseToJsonElement(event.content) as? JsonObject }.getOrNull()
            fun field(name: String): String? =
                obj?.get(name)?.jsonPrimitive?.contentOrNull?.let { PublicFeedMapping.clean(it) }
                    ?.takeIf { it.isNotBlank() }
            return ProfileEntity(
                pubkey = event.pubkey.lowercase(),
                displayName = (field("display_name") ?: field("name"))?.take(MAX_NAME),
                // Only http(s): a `picture` naming a `file://` or a `data:` is
                // not a picture, it is an attempt at the image loader.
                pictureUrl = field("picture")?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                nip05 = field("nip05")?.take(MAX_NAME),
                createdAt = event.createdAt,
                fetchedAt = fetchedAt,
            )
        }
    }
}

/**
 * How a mute list is split between the query and the page (§14).
 *
 * A row for a muted author should already be gone from `public_feed`; the
 * `NOT IN` on the query is the belt to that braces, for the moment between the
 * tap and the delete, and for a mute that arrived from another client.
 *
 * Only [IN_LIMIT] of them can go into the query. SQLite binds one host
 * variable per element of an `IN` list and refuses past its limit, and a mute
 * list is a rider's to grow without bound -- a feed that threw once somebody
 * had muted a few hundred strangers would be a bug reachable only by the rider
 * who most wanted the feature to work. The rest are filtered off the page
 * instead, where the only cost is a page a row or two shorter.
 *
 * Lower-cased on both sides because a pubkey is hex and a mute may have
 * arrived from a client that writes it in capitals.
 */
internal object FeedMutes {

    /** As many muted authors as one `IN` list is allowed to name. */
    const val IN_LIMIT: Int = 400

    data class Split(val inQuery: List<String>, val overflow: Set<String>)

    /**
     * Folds the rider's own pubkey into a mute set (§33/§35): to this feed,
     * "not shown" is not shown, whether that is a muted stranger or the
     * rider's own clip. Blank is left alone rather than added -- an identity
     * that has not loaded yet must not read as "hide every author-less row".
     */
    fun hiding(me: String, muted: Set<String>): Set<String> =
        me.takeIf { it.isNotBlank() }?.let { muted + it.lowercase() } ?: muted

    fun split(muted: Set<String>): Split {
        val lowered = muted.map { it.lowercase() }
        return Split(
            // An empty `IN ()` is not valid SQL, so an empty mute list is one
            // impossible pubkey rather than no clause at all.
            inQuery = lowered.take(IN_LIMIT).ifEmpty { listOf("") },
            overflow = lowered.drop(IN_LIMIT).toSet(),
        )
    }
}
