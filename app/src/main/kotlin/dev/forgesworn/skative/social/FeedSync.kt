package dev.forgesworn.skative.social

import androidx.room.withTransaction
import java.io.File
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.data.Tombstones
import dev.forgesworn.skative.protocol.Replaceable
import dev.forgesworn.skative.data.RemoteStickerCache
import dev.forgesworn.skative.data.db.RemoteWithdrawalEntity
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.HeldGiftWrapEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.ClipOffer
import dev.forgesworn.skative.protocol.Digests
import dev.forgesworn.skative.protocol.FilmerVouch
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.OfferAccepted
import dev.forgesworn.skative.protocol.SkateMove
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.protocol.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** A claim somebody else made, as the feed shows it. */
data class RemoteClaim(
    val address: String,
    val authorPubkey: String,
    val claimId: String,
    val label: String?,
    val trickId: String,
    val sport: String,
    val performed: String?,
    val caption: String,
    val visibility: WireVisibility,
    val clipHash: String?,
    val clipUrl: String?,
    val imageUrl: String?,
    val contentHash: String,
    val contentKeyHex: String?,
    /** The claim's precision-5 geohash, when it carried one. */
    val geohash: String? = null,
    /**
     * The claim's exact spot id, when it carried one: a Friends claim, or a
     * Public claim its author opted in on ([ClaimMapping]). Null otherwise --
     * everything else only ever has [geohash] to go on.
     */
    val spotId: String? = null,
    /** How the claim says the clip went (§14, §20a). */
    val outcome: ClaimOutcome = ClaimOutcome.LANDED,
    /** The brands the author tagged (§17). Their word about the clip, never a sponsorship. */
    val brandIds: List<String> = emptyList(),
    /**
     * Who the author says filmed it (§3), or null.
     *
     * The rider reading this is being asked something when it is their own
     * key: the vouch dialog offers "I filmed this" then, and only then.
     */
    val filmerPubkey: String? = null,
    /** The author's own "Not for under-18s" (`content-warning` = `u18`): tier B for a dependant viewer. */
    val contentWarningU18: Boolean = false,
    val createdAt: Long,
    /**
     * A friend's Friends-tier train rather than a claim (§15): see
     * [FriendTrains.toFeedItem]. It has no coordinate, so nothing may vouch
     * for it.
     */
    val isTrain: Boolean = false,
    val isPart: Boolean = false,
    val partChapters: List<dev.forgesworn.skative.protocol.PartChapter> = emptyList(),
    /** A friend's train's chapters (§42): who is on screen when. Empty for a claim. */
    val chapters: List<dev.forgesworn.skative.protocol.TrainChapter> = emptyList(),
    /**
     * The claim's hash with its §42 `source` as the clip -- what the filmer's
     * vouch on the whole train it was cut from is bound to -- or null when
     * it declares no source. Honoured only for vouches on this claim's own
     * [address].
     */
    val sourceContentHash: String? = null,
) {
    /**
     * Whether the clip is a bail, for callers that only ever asked that.
     * Derived: [outcome] is the source of truth (§20a).
     */
    val isBail: Boolean get() = outcome == ClaimOutcome.BAIL

    /** Whether the Fails & Bails chip keeps this clip: a bail or a fail (§30: not a sketchy). */
    val isNotLanded: Boolean get() = outcome == ClaimOutcome.BAIL || outcome == ClaimOutcome.FAIL

    /** A Friends claim's blob is useless without the key that came with it. */
    val isEncrypted: Boolean get() = contentKeyHex != null

    val title: String get() = label ?: trickId

    /**
     * The name to give this claim's files in the cache directory.
     *
     * A digest of the address rather than the claim id, because the id is the
     * `d` tag -- a string a stranger chose, which has been `../../` before now.
     * Hashing the whole address also keeps two authors who picked the same id
     * out of each other's cache entries.
     */
    val cacheKey: String get() = Digests.sha256(address.toByteArray(Charsets.UTF_8)).toHex()
}

/**
 * Which copy of a claim wins when the same one arrives twice.
 *
 * Pure, and separate from [FeedSync], because the rules are the whole of the
 * correctness here and they should be readable without a database.
 */
object RemoteClaimMerge {

    /** Addressable replacement: a re-delivery of an older copy is not an edit. */
    fun replaces(existingCreatedAt: Long?, incomingCreatedAt: Long): Boolean =
        existingCreatedAt == null || incomingCreatedAt >= existingCreatedAt

    /**
     * The content key to keep.
     *
     * A Friends claim's key arrives in a gift wrap; the same claim can also
     * arrive as a plain 30580 from a relay, carrying no key at all. Letting the
     * keyless copy win makes the friend's clip undecryptable, with nothing on
     * screen to explain why.
     */
    fun keyToKeep(existing: String?, incoming: String?): String? = incoming ?: existing

    /** Whether an otherwise-stale delivery is still worth writing for its key. */
    fun carriesNewKey(existingKey: String?, incomingKey: String?): Boolean =
        incomingKey != null && incomingKey != existingKey
}

/**
 * One mirrored claim, as a row.
 *
 * Pure, and out of [FeedSync] for [RemoteClaimMerge]'s reason: the merge rule
 * decides *whether* to write, this decides *what* is written, and neither
 * needs a relay to be checked. The column that made this worth separating is
 * [RemoteClaimEntity.brandIds] -- denormalised out of the event, as its own
 * doc always claimed, and left empty for long enough that a brand page could
 * never show a single friend's clip (decisions-v0.2 §17).
 */
object RemoteClaimRow {

    fun of(
        claim: SkativeClaim,
        author: String,
        eventId: String?,
        eventJson: String,
        createdAt: Long,
        contentKeyHex: String?,
        chunkSize: Int?,
        receivedAt: Long,
        /** The claim arrived as a signed public kind 30580, not out of a gift wrap (report abuse v1a, decision 3). */
        arrivedPublic: Boolean = false,
    ): RemoteClaimEntity = RemoteClaimEntity(
        address = claim.address(author),
        authorPubkey = author.lowercase(),
        claimId = claim.id,
        eventId = eventId,
        eventJson = eventJson,
        sport = claim.sport,
        trickId = claim.trick,
        contextId = claim.context,
        modifierIds = claim.modifiers.joinToString(","),
        label = claim.label,
        performed = claim.performed,
        caption = claim.caption,
        visibility = claim.visibility.tagValue,
        clipHash = claim.clipHash,
        clipUrl = claim.urls.firstOrNull(),
        imageUrl = claim.image,
        contentHash = claim.contentHash(),
        contentKeyHex = contentKeyHex,
        chunkSize = chunkSize,
        geohash = claim.geohash,
        spotId = claim.spot,
        outcome = claim.outcome.tagValue,
        brandIds = claim.brandIds.joinToString(","),
        // §3: who the author says held the camera. Carried onto the row for
        // the one screen that acts on it -- the vouch dialog, when it is the
        // rider's own key.
        filmerPubkey = claim.filmer?.lowercase(),
        contentWarningU18 = claim.contentWarningU18,
        arrivedPublic = arrivedPublic,
        createdAt = createdAt,
        receivedAt = receivedAt,
    )
}

/**
 * Which list the spot screen's "friends' clips" section shows.
 *
 * A precise spot-id match always wins over a geohash-prefix one when there is
 * one to show -- mixing the two would understate how sure the app is about
 * where a clip was landed, and the label has to be honest about which this
 * is. Pure, and separate from the view model, for the same reason
 * [RemoteClaimMerge] is: the rule is what matters here, not a database.
 */
object FriendsAtSpot {
    data class Result(val claims: List<RemoteClaim>, val matchedBySpotId: Boolean)

    fun choose(bySpotId: List<RemoteClaim>, nearby: List<RemoteClaim>): Result =
        if (bySpotId.isNotEmpty()) Result(bySpotId, matchedBySpotId = true) else Result(nearby, matchedBySpotId = false)
}

/** Converting a [Vouch] to and from its row. */
object VouchStorage {

    fun toEntity(
        id: String,
        vouch: Vouch,
        voucherPubkey: String,
        createdAt: Long,
        eventJson: String?,
        role: String? = null,
    ): VouchEntity = VouchEntity(
        id = id,
        claimAddress = vouch.claimAddress,
        voucherPubkey = voucherPubkey.lowercase(),
        claimantPubkey = vouch.claimantPubkey.lowercase(),
        claimContentHash = vouch.claimContentHash.lowercase(),
        method = vouch.method.tagValue,
        clean = vouch.clean,
        comment = vouch.comment,
        createdAt = createdAt,
        eventJson = eventJson,
        role = role,
    )

    /**
     * Who has said, with §15's `role` = `filmer`, that they filmed the claim
     * these rows are on (§3).
     *
     * Lower-cased, because a key's case is whoever wrote it down's choice and
     * a set is compared exactly. Pure, so the two screens that ask -- the clip
     * sheet, and the publisher deciding whether a Public claim may name its
     * filmer -- ask it the same way.
     */
    fun filmers(rows: List<VouchEntity>): Set<String> =
        rows.filter { it.role == FilmerVouch.FILMER }.map { it.voucherPubkey.lowercase() }.toSet()

    /**
     * Whether a stored vouch still stands at [nowSeconds] (NIP-VA's
     * `expiration`, `valid_from` and `valid_to`).
     *
     * Read back out of the event the row kept rather than held in columns of
     * its own: a validity window is the voucher's word, it is rare, and
     * re-deriving it costs one parse of a few hundred bytes on a list that is
     * never more than a handful long. A row with no event kept -- a
     * gift-wrapped vouch, whose rumor is not stored -- has no window to fail,
     * so it stands; its window was checked when it arrived.
     */
    fun isActive(row: VouchEntity, nowSeconds: Long): Boolean {
        val json = row.eventJson ?: return true
        val event = runCatching {
            NostrEvent.fromJson(kotlinx.serialization.json.Json.parseToJsonElement(json))
        }.getOrNull() ?: return true
        val vouch = Vouch.parse(event) ?: return true
        return vouch.isActive(nowSeconds)
    }
}

/**
 * Keeps the local mirror of other people's claims and of the vouches on ours.
 *
 * Three subscriptions, because the three things arrive by three different
 * routes:
 *
 * - kind 30580 authored by a friend: their Public claims, in the clear;
 * - kind 1059 addressed to us: gift wraps, which may contain a Friends claim
 *   (with its content key) or a vouch on one of ours;
 * - kind 31000 with `#a` naming one of our published claims: public vouches.
 *
 * Everything that arrives is untrusted. Wraps are unwrapped with the active
 * signer and dropped silently if they do not open; a claim that does not parse
 * is dropped; a vouch is stored but its hash is checked against the claim at
 * read time, never here, because the claim can change afterwards.
 */
class FeedSync(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
    private val signers: SignerProvider,
    private val pool: RelayPool,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * What to do about an acceptance, once it has been matched to one of this
     * device's own train segments (§15).
     *
     * A callback rather than a [Publisher] reference because the publisher
     * already holds a [FeedSync]-shaped hole in the other direction, and a
     * cycle in the container is worse than one lambda. Set by the container;
     * inert in a test that has no outbox.
     */
    private val onAccepted: suspend (OfferAccepted) -> Unit = {},
    /**
     * What to do with a kind 30586 rumor: the rider asking a brand to say
     * they ride for it (§17).
     *
     * A callback for [onAccepted]'s reason. Given the rumor, the sender and
     * this device's own pubkey, because whether the request is worth keeping
     * turns entirely on whether *this* rider owns the brand it names -- and
     * that is a question about the ownership table, not about the wrap.
     */
    private val onSponsorRequest: (suspend (UnsignedEvent, String, String) -> Unit)? = null,
    /**
     * Where a game of SKATE's three rumors go (§19): the challenge, a move,
     * and "show me another angle".
     *
     * A direct reference rather than a lambda, unlike [onAccepted]: the games
     * repository is built *before* this one in the container and does not hold
     * a [FeedSync] of its own, so there is no cycle to break here and an
     * interface says more about what is being handed over than three lambdas
     * would. Null in a test with no games.
     */
    private val games: GameInbox? = null,
    /**
     * Where a friend's trick suggestion (kind 30590) and "I landed it"
     * (30591) go (§36b). Null in a test with no suggestions.
     */
    private val suggestions: SuggestionInbox? = null,
    /**
     * Where a friend's shared tutorial link (kind 30593) and its withdrawal go
     * (§32). Null in a test with no tutorials.
     */
    private val tutorials: TutorialInbox? = null,
    /**
     * Where a friend's uploaded tutorial (kind 30596) and a friend's "it worked
     * for me" on the rider's own (30597) go (§29a, §29b). Null in a test with
     * none.
     */
    private val tutorialVideos: TutorialVideoInbox? = null,
    /**
     * What has already been opened, so a wrap the relays hand back is neither
     * held nor decrypted a second time. Null in a test that has no memory.
     */
    private val openedWraps: OpenedWraps? = null,
    /** Private reports, second looks and public reports (report abuse v1a); null stores none. */
    private val reports: ReportInbox? = null,
    private val feedCacheDir: File? = null,
) {

    private val mutex = Mutex()
    private val tombstones = Tombstones(db)
    private var subscriptions = mutableListOf<PoolSubscription>()

    /**
     * The report subscriptions (public kind 1984 naming the rider, a friend or a cached author; kind 5
     * withdrawals by the reporters whose reports are held), kept apart from [subscriptions] so they can be
     * re-opened when that audience changes, without dropping the claim and wrap subscriptions mid-backlog.
     */
    private var reportSubscriptions = mutableListOf<PoolSubscription>()
    private var reportWatcher: Job? = null

    /**
     * What the open report subscriptions already cover, so a growing audience asks the relays about the **new**
     * pubkeys only (their 30-day backlog) and leaves the live subscriptions as they are. Guarded by [mutex].
     */
    private var coveredTargets: Set<String> = emptySet()
    private var coveredReporters: Set<String> = emptySet()

    /**
     * Everything that arrives, in one queue.
     *
     * Ingestion used to be a `scope.launch` per event, so three relays
     * delivering the same claim ran three read-modify-writes at once: each read
     * the row before any of them wrote, and the last write won -- which for a
     * Friends claim meant the copy without the content key could win. One
     * consumer, holding the same mutex the subscription list uses, makes that
     * race impossible rather than unlikely.
     */
    private var inbound: Channel<Inbound>? = null
    private var pump: Job? = null

    /**
     * How many things are queued or being ingested right now, for [awaitIdle].
     *
     * Counted at the door (every send onto the queue, every ingest done in
     * place of one) and let go in a `finally` after the ingest, so a wrap that
     * throws or is dropped still comes off. Reset when the pump is replaced,
     * since whatever was queued behind the old one is gone with it.
     */
    private val backlog = MutableStateFlow(0)

    /**
     * Which pump's work the count belongs to. [start] and [stop] bump it and
     * zero the count; a pump, or a caller that counted before the bump, still
     * settles with the number it was given, and that is a no-op once it is
     * stale -- so an old pump winding down cannot take away what the new one
     * has counted.
     */
    private var generation = 0
    private val countLock = Any()

    private fun busy(): Int = synchronized(countLock) {
        backlog.value += 1
        generation
    }

    private fun settled(generation: Int) = synchronized(countLock) {
        if (generation == this.generation) backlog.value = (backlog.value - 1).coerceAtLeast(0)
    }

    private fun resetBacklog(): Int = synchronized(countLock) {
        generation += 1
        backlog.value = 0
        generation
    }

    /** Puts [item] on [queue], counting it; false (and not counted) when the queue is closed. */
    private fun offer(queue: Channel<Inbound>, item: Inbound): Boolean {
        val counted = busy()
        val sent = queue.trySend(item).isSuccess
        if (!sent) settled(counted)
        return sent
    }

    /**
     * Suspends until nothing is queued or being ingested, or [timeoutMillis]
     * runs out; true when it went quiet.
     *
     * [refreshOnce] only hands events to the pump and returns, so a caller
     * that wants to read what the refresh *produced* (the inbox check, which
     * runs with no screen to watch a Flow) has nothing else to wait on.
     */
    suspend fun awaitIdle(timeoutMillis: Long = 45_000): Boolean =
        withTimeoutOrNull(timeoutMillis) { backlog.first { it == 0 } } != null

    /** One thing off the wire, waiting its turn. */
    private sealed interface Inbound {
        data class PublicPart(val event: NostrEvent) : Inbound
        data class PublicClaim(val event: NostrEvent) : Inbound
        /** [heldFor]: the login a held wrap was kept for; null off a relay. */
        data class GiftWrap(val event: NostrEvent, val heldFor: String? = null) : Inbound
        data class PublicVouch(val event: NostrEvent) : Inbound
        data class PublicReport(val event: NostrEvent) : Inbound
        /** A kind 5 by a reporter, possibly withdrawing a public report we hold. */
        data class ReportDeletion(val event: NostrEvent) : Inbound
        data class ClaimDeletion(val event: NostrEvent) : Inbound
    }

    fun observeFeed(): Flow<List<RemoteClaim>> =
        friends.observeFriends().flatMapLatest { roster ->
            val keys = roster.map { it.pubkey }
            combine(db.remoteClaimDao().observeFeedForContacts(keys), db.remoteTrainDao().observeFeedForContacts(keys),
                db.remotePartDao().observeForAuthors(keys.filter { it != me() })) { claims, trains, parts ->
                (claims.map { it.toDomain() } + trains.map(FriendTrains::toFeedItem) + parts.map { it.toFeedItem() })
                    .sortedByDescending { it.createdAt }
            }
        }

    /**
     * Fetches one Public claim by its coordinate, whoever wrote it.
     *
     * This is the one door into `remote_claims` that is not about the rider's
     * own people: a clip in the Everyone feed carries an `a` tag back to a
     * kind 30580, and "View claim" has to be able to show it -- and to let the
     * rider vouch for it, which is the same flow it has always been. The
     * Friends feed is unaffected, because [observeFeed] names its authors
     * rather than excluding some.
     *
     * Returns whether a claim was stored.
     */
    suspend fun fetchPublicClaim(address: String): Boolean {
        val parsed = SkativeClaim.parseAddress(address) ?: return false
        if (parsed.first != SkativeKinds.CLAIM) return false
        val (_, author, identifier) = parsed
        if (!isSafeClaimId(identifier)) return false
        val events = runCatching {
            pool.query(
                listOf(
                    Filter(
                        kinds = listOf(SkativeKinds.CLAIM),
                        authors = listOf(author),
                        tags = mapOf("d" to listOf(identifier)),
                        limit = 5,
                    ),
                ),
            )
        }.getOrDefault(emptyList())
        // Addressable: newest wins, and only the named author's copy counts --
        // a relay is free to answer a filter with anything at all.
        val newest = events.filter { it.pubkey.equals(author, ignoreCase = true) }
            .maxByOrNull { it.createdAt } ?: return false
        val claim = SkativeClaim.parse(newest) ?: return false
        store(claim, newest.pubkey, newest.id, newest.toCompactJson(), newest.createdAt, key = null, chunkSize = null, arrivedPublic = true)
        return true
    }

    fun observeByAuthor(pubkey: String): Flow<List<RemoteClaim>> =
        friends.observeFriends().flatMapLatest { roster ->
            val allowed = (roster.map { it.pubkey } + me()).filter { it.equals(pubkey, ignoreCase = true) }
            combine(db.remoteClaimDao().observeByAuthorForContacts(roster.map { it.pubkey }, pubkey, me()),
                db.remotePartDao().observeForAuthors(allowed)) { rows, parts ->
                (rows.map { it.toDomain() } + parts.map { it.toFeedItem() }).sortedByDescending { it.createdAt }
            }
        }

    /** Friends' clips from around a spot: a prefix match on the coarse geohash a claim carries. */
    fun observeNear(geohashPrefix: String): Flow<List<RemoteClaim>> =
        friends.observeFriends().flatMapLatest { roster ->
            db.remoteClaimDao().observeNearForContacts(roster.map { it.pubkey }, geohashPrefix, me())
                .map { rows -> rows.map { it.toDomain() } }
        }

    /** Friends' clips claimed exactly at a spot: an exact match on the spot id a claim carries, when it has one. */
    fun observeAtSpot(spotId: String): Flow<List<RemoteClaim>> =
        friends.observeFriends().flatMapLatest { roster ->
            db.remoteClaimDao().observeAtSpotForContacts(roster.map { it.pubkey }, spotId, me())
                .map { rows -> rows.map { it.toDomain() } }
        }

    /**
     * Whose device this is, as the friends queries name it.
     *
     * All four of them are allow-lists of "me or a friend of mine", and each
     * needs the rider's own key to say so.
     */
    private fun me(): String = signers.activePubkey.value.orEmpty().lowercase()

    fun observeClaim(address: String): Flow<RemoteClaim?> {
        if (dev.forgesworn.skative.protocol.SkativePart.parseAddress(address) != null)
            return db.remotePartDao().observeOne(address).map { it?.toFeedItem() }
        val trainId = FriendTrains.idOf(address)
            ?: return db.remoteClaimDao().observeOne(address).map { it?.toDomain() }
        return db.remoteTrainDao().observeOne(trainId).map { row -> row?.let(FriendTrains::toFeedItem) }
    }

    /**
     * The vouches on a claim, expired ones dropped.
     *
     * The one funnel both clip screens read, so this is where a vouch that
     * has run out stops counting -- NIP-VA's validity window was being parsed
     * and then ignored, which showed a witness still vouching for something
     * they had put a date on.
     */
    fun observeVouches(claimAddress: String): Flow<List<VouchEntity>> =
        db.vouchDao().observeForClaim(claimAddress)
            .map { rows -> rows.filter { VouchStorage.isActive(it, now() / 1000) } }

    /** Opens the three subscriptions. Safe to call again; the old ones are closed first. */
    suspend fun start(scope: CoroutineScope) {
        val queue = mutex.withLock {
            subscriptions.forEach { runCatching { it.close() } }
            subscriptions = mutableListOf()
            closeReportSubscriptions()

            pump?.cancel()
            inbound?.close()
            val pumpGeneration = resetBacklog()
            // Unlimited: dropping a friend's claim because a backlog arrived
            // faster than the database could take it is not a trade worth
            // making, and the events are small.
            val queue = Channel<Inbound>(Channel.UNLIMITED)
            inbound = queue
            pump = scope.launch {
                for (item in queue) {
                    // A pump that has been replaced stops here rather than
                    // draining a queue nobody is counting any more.
                    ensureActive()
                    try {
                        ingest(item)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // One bad event must not stop the pump.
                    } finally {
                        settled(pumpGeneration)
                    }
                }
            }
            queue
        }
        mutex.withLock {
            // Logged out: nothing is addressed to nobody, and there is nobody's
            // claims to watch for vouches. The pump stays up for a refresh.
            val me = signers.activePubkey.value ?: return@withLock
            val friendKeys = friends.friends().map { it.pubkey }
            val myAddresses = db.claimPublicationDao().publishedClaimIds()
                .map { "${SkativeClaim.KIND}:$me:$it" }

            if (friendKeys.isNotEmpty()) {
                subscriptions += pool.subscribe(
                    listOf(Filter(kinds = listOf(SkativeKinds.CLAIM), authors = friendKeys, limit = 200),
                        Filter(kinds = listOf(SkativeKinds.PART), authors = friendKeys, limit = 100)),
                ) { event -> offer(queue, if (event.kind == SkativeKinds.PART) Inbound.PublicPart(event) else Inbound.PublicClaim(event)) }
            }

            subscriptions += pool.subscribe(
                listOf(Filter(kinds = listOf(SkativeKinds.DELETION), authors = (friendKeys + me).distinct(), limit = 500)),
            ) { event -> offer(queue, Inbound.ClaimDeletion(event)) }

            subscriptions += pool.subscribe(
                listOf(Filter(kinds = listOf(SkativeKinds.GIFT_WRAP), tags = mapOf("p" to listOf(me)), limit = WRAP_LIMIT)),
            ) { event -> offer(queue, Inbound.GiftWrap(event)) }

            if (myAddresses.isNotEmpty()) {
                subscriptions += pool.subscribe(
                    listOf(Filter(kinds = listOf(SkativeKinds.VOUCH), tags = mapOf("a" to myAddresses), limit = 200)),
                ) { event -> offer(queue, Inbound.PublicVouch(event)) }
            }

            // Report abuse v1a, "Ingest": public reports (kind 1984) naming the rider, a friend or the
            // author of something cached from the open feed.
            if (reports != null) {
                val audience = reportAudience(me)
                val targets = reportTargets(me, audience.authors)
                reportSubscriptions += openReportSubscriptions(
                    queue, targets, audience.reporters, since = now() / 1000 - REPORT_WINDOW_SECONDS,
                )
                coveredTargets = targets
                coveredReporters = audience.reporters
                reportWatcher = scope.launch { watchReportAudience(queue, me, audience) }
            }
        }
        runCatching { reports?.sweep() }
    }

    /** What the report subscriptions are built from besides the friends: cached authors and public reporters. */
    private data class ReportAudience(val authors: Set<String>, val reporters: Set<String>)

    private suspend fun reportAudience(me: String): ReportAudience = ReportAudience(
        authors = db.publicFeedDao().authorsSince(now() / 1000 - REPORT_WINDOW_SECONDS).map { it.lowercase() }.toSet(),
        reporters = db.reportSeenDao().publicReporters(me).map { it.lowercase() }.toSet(),
    )

    /** Must hold [mutex] (or be the only caller, as [start] is). */
    private suspend fun closeReportSubscriptions() {
        reportWatcher?.cancel()
        reportWatcher = null
        reportSubscriptions.forEach { runCatching { it.close() } }
        reportSubscriptions = mutableListOf()
        coveredTargets = emptySet()
        coveredReporters = emptySet()
    }

    /**
     * Opens the 1984 subscriptions for [targets] and the withdrawal subscriptions for [reporters], each reaching back
     * to [since]. Holds [mutex] via the caller.
     */
    private suspend fun openReportSubscriptions(
        queue: Channel<Inbound>,
        targets: Collection<String>,
        reporters: Collection<String>,
        since: Long,
    ): List<PoolSubscription> {
        val opened = mutableListOf<PoolSubscription>()
        val reportFilters = publicReportFilters(targets, since)
        if (reportFilters.isNotEmpty()) {
            opened += pool.subscribe(reportFilters) { event -> offer(queue, Inbound.PublicReport(event)) }
        }
        val deletionFilters = reportDeletionFilters(reporters, since)
        if (deletionFilters.isNotEmpty()) {
            opened += pool.subscribe(deletionFilters) { event -> offer(queue, Inbound.ReportDeletion(event)) }
        }
        return opened
    }

    /**
     * Hears the reports of a **new** public-feed author or public reporter that turns up after [start], without
     * waiting for a restart or the inbox check. Debounced, since a feed refresh adds authors in bursts.
     *
     * The subscriptions already open are left alone: a second one is opened for just the added pubkeys, with the
     * full 30-day backlog for them, so a flood of fresh keys costs their backlog and not the whole list's each time.
     * Relays cap the subscriptions on a connection, so once [MAX_REPORT_SUBSCRIPTIONS] are open they are replaced by
     * one set over everything, reaching back only [REPORT_RESUBSCRIBE_OVERLAP_SECONDS]: the backlog of every pubkey
     * in it was fetched when it was added.
     */
    @OptIn(FlowPreview::class)
    private suspend fun watchReportAudience(queue: Channel<Inbound>, me: String, opened: ReportAudience) {
        var current = opened
        combine(
            db.publicFeedDao().observeAuthorsSince(now() / 1000 - REPORT_WINDOW_SECONDS),
            db.reportSeenDao().observePublicReporters(me),
        ) { authors, reporters -> ReportAudience(authors.map { it.lowercase() }.toSet(), reporters.map { it.lowercase() }.toSet()) }
            .distinctUntilChanged()
            .debounce(REPORT_RESUBSCRIBE_DEBOUNCE_MS)
            .collect { audience ->
                if (audience == current) return@collect
                current = audience
                mutex.withLock {
                    // This watcher was replaced while it waited for the lock: its queue is no longer the pump's.
                    if (inbound !== queue) return@withLock
                    val targets = reportTargets(me, audience.authors)
                    val addedTargets = targets - coveredTargets
                    val addedReporters = audience.reporters - coveredReporters
                    if (addedTargets.isEmpty() && addedReporters.isEmpty()) return@withLock
                    val at = now() / 1000
                    if (reportSubscriptions.size < MAX_REPORT_SUBSCRIPTIONS) {
                        reportSubscriptions += openReportSubscriptions(queue, addedTargets, addedReporters, at - REPORT_WINDOW_SECONDS)
                    } else {
                        // Opened before the old ones close, so nothing is missed in between.
                        val replacement = openReportSubscriptions(queue, targets, audience.reporters, at - REPORT_RESUBSCRIBE_OVERLAP_SECONDS)
                        reportSubscriptions.forEach { runCatching { it.close() } }
                        reportSubscriptions = replacement.toMutableList()
                    }
                    coveredTargets = coveredTargets + addedTargets
                    coveredReporters = coveredReporters + addedReporters
                }
            }
    }

    /**
     * The kind 5 filters for withdrawals of public reports we hold, by [reporters] (the reporters of non-private
     * `reports_seen` rows), 200 authors to a filter. Not `#k`-filtered: other clients may omit it.
     */
    private fun reportDeletionFilters(reporters: Collection<String>, since: Long): List<Filter> =
        reporters.distinct()
            .chunked(REPORT_PUBKEYS_PER_FILTER)
            .map { chunk -> Filter(kinds = listOf(SkativeKinds.DELETION), authors = chunk, since = since, limit = 500) }

    /** Whose public reports are heard: the rider, their Kin and Kith, and the cached public-feed [authors]. */
    private suspend fun reportTargets(me: String, authors: Collection<String>): Set<String> =
        (listOf(me) + friends.friends().map { it.pubkey } + authors).map { it.lowercase() }.toSet()

    /**
     * The kind 1984 filters: `#p` is [targets], 200 pubkeys to a filter, reaching back to [since].
     */
    private fun publicReportFilters(targets: Collection<String>, since: Long): List<Filter> =
        targets.distinct().chunked(REPORT_PUBKEYS_PER_FILTER).map { chunk ->
            Filter(kinds = listOf(PUBLIC_REPORT_KIND), tags = mapOf("p" to chunk), since = since, limit = 500)
        }

    /**
     * Watches one claim of ours for incoming public vouches.
     *
     * Separate from [start] because a claim published a moment ago is not in
     * the filter [start] built, and re-opening all three subscriptions to pick
     * up one address would drop the backlog the others are mid-way through.
     */
    suspend fun watchClaim(address: String, scope: CoroutineScope): PoolSubscription {
        val queue = inbound
        return pool.subscribe(
            listOf(Filter(kinds = listOf(SkativeKinds.VOUCH), tags = mapOf("a" to listOf(address)), limit = 100)),
        ) { event ->
            val item = Inbound.PublicVouch(event)
            if (queue == null || !offer(queue, item)) scope.launch { submit(item) }
        }
    }

    suspend fun stop() {
        mutex.withLock {
            subscriptions.forEach { runCatching { it.close() } }
            subscriptions = mutableListOf()
            closeReportSubscriptions()
            pump?.cancel()
            pump = null
            inbound?.close()
            inbound = null
            resetBacklog()
        }
    }

    /** A one-shot pull, for pull-to-refresh and for the first launch. */
    suspend fun refreshOnce() {
        val me = signers.activePubkey.value ?: return
        val friendKeys = friends.friends().map { it.pubkey }
        val filters = buildList {
            if (friendKeys.isNotEmpty()) {
                add(Filter(kinds = listOf(SkativeKinds.CLAIM), authors = friendKeys, limit = 200))
                add(Filter(kinds = listOf(SkativeKinds.PART), authors = friendKeys, limit = 100))
            }
            add(Filter(kinds = listOf(SkativeKinds.DELETION), authors = (friendKeys + me).distinct(), limit = 500))
            add(Filter(kinds = listOf(SkativeKinds.GIFT_WRAP), tags = mapOf("p" to listOf(me)), limit = WRAP_LIMIT))
            val myAddresses = db.claimPublicationDao().publishedClaimIds()
                .map { "${SkativeClaim.KIND}:$me:$it" }
            if (myAddresses.isNotEmpty()) {
                add(Filter(kinds = listOf(SkativeKinds.VOUCH), tags = mapOf("a" to myAddresses), limit = 200))
            }
        }
        val reportFilters = if (reports != null) {
            val since = now() / 1000 - REPORT_WINDOW_SECONDS
            val audience = reportAudience(me)
            publicReportFilters(reportTargets(me, audience.authors), since) + reportDeletionFilters(audience.reporters, since)
        } else {
            emptyList()
        }
        val answered = pool.query(filters + reportFilters)
        answered.forEach { event ->
            when (event.kind) {
                SkativeKinds.PART -> submit(Inbound.PublicPart(event))
                SkativeKinds.CLAIM -> submit(Inbound.PublicClaim(event))
                SkativeKinds.GIFT_WRAP -> submit(Inbound.GiftWrap(event))
                SkativeKinds.VOUCH -> submit(Inbound.PublicVouch(event))
                PUBLIC_REPORT_KIND -> submit(Inbound.PublicReport(event))
                SkativeKinds.DELETION -> {
                    submit(Inbound.ClaimDeletion(event))
                    submit(Inbound.ReportDeletion(event))
                }
            }
        }
        pageOlderWraps(me, answered.filter { it.kind == SkativeKinds.GIFT_WRAP })
        runCatching { reports?.sweep() }
    }

    /**
     * Walks back past the newest [WRAP_LIMIT] wraps when a relay had that many
     * (review M14).
     *
     * Anybody may address a gift wrap to anybody, so a stranger who sent the
     * rider a few hundred freshly-dated ones used to fill the whole backlog a
     * refresh asks for, and a friend's real one behind them was never seen.
     * Each further page asks for what is older than the oldest seen so far,
     * up to [MAX_WRAP_PAGES]; a wrap already opened or already rejected costs
     * a lookup in [OpenedWraps], not a decrypt.
     */
    private suspend fun pageOlderWraps(me: String, first: List<NostrEvent>) {
        if (first.size < WRAP_LIMIT) return
        val seen = first.mapTo(HashSet()) { it.id }
        var until = first.minOf { it.createdAt }
        repeat(MAX_WRAP_PAGES) {
            val page = runCatching {
                pool.query(listOf(Filter(kinds = listOf(SkativeKinds.GIFT_WRAP), tags = mapOf("p" to listOf(me)), until = until, limit = WRAP_LIMIT)))
            }.getOrElse { return }
                .filter { it.kind == SkativeKinds.GIFT_WRAP && seen.add(it.id) }
            if (page.isEmpty()) return
            page.forEach { submit(Inbound.GiftWrap(it)) }
            // Strictly older next time, so a relay that answers `until` with
            // the same second's wraps again cannot hold the walk in place.
            until = minOf(until - 1, page.minOf { it.createdAt })
        }
    }

    /**
     * Hands one event to the queue, or does the work here when there is no
     * pump -- a refresh before [start], or after [stop]. Either way exactly one
     * event is being ingested at a time.
     */
    private suspend fun submit(item: Inbound) {
        val queue = inbound
        if (queue != null && offer(queue, item)) return
        val counted = busy()
        try {
            runCatching { ingest(item) }
        } finally {
            settled(counted)
        }
    }

    private suspend fun ingest(item: Inbound) = mutex.withLock {
        when (item) {
            is Inbound.PublicPart -> onPublicPart(item.event)
            is Inbound.PublicClaim -> onPublicClaim(item.event)
            is Inbound.GiftWrap -> onGiftWrap(item.event, item.heldFor)
            is Inbound.PublicVouch -> onPublicVouch(item.event)
            is Inbound.PublicReport -> onPublicReport(item.event)
            is Inbound.ReportDeletion -> onReportDeletion(item.event)
            is Inbound.ClaimDeletion -> onClaimDeletion(item.event)
        }
    }

    // ---- inbound ---------------------------------------------------------

    internal suspend fun receiveClaimDeletion(event: NostrEvent) = ingest(Inbound.ClaimDeletion(event))

    private suspend fun onClaimDeletion(event: NostrEvent) {
        if (event.kind != SkativeKinds.DELETION || !event.verify()) return
        if (friends.friend(event.pubkey) == null && event.pubkey != signers.activePubkey.value) return
        event.tags.filter { it.size >= 2 && it[0] == "a" }.forEach {
            withdrawClaim(it[1], event.pubkey, event.createdAt)
            PartIngest(db, feedCacheDir, now).withdraw(it[1], event.pubkey, event.createdAt)
        }
    }

    private fun evict(item: RemoteClaim) {
        feedCacheDir?.let { dir ->
            RemoteClipCache.deleteCached(dir, item.cacheKey)
            RemoteStickerCache.keyFor(item.imageUrl, item.contentKeyHex)?.let { RemoteStickerCache.deleteCached(dir, it) }
        }
    }

    private suspend fun rememberWithdrawal(owner: String, address: String, at: Long) {
        val dao = db.remoteWithdrawalDao()
        val held = dao.byAddress(owner, address)
        if (held == null || at > held.withdrawnAt) {
            dao.upsert(RemoteWithdrawalEntity(owner, address, at, now() / 1000))
        }
        dao.prune(now() / 1000 - TutorialsRepository.TOMBSTONE_KEEP_SECONDS)
        dao.trim(owner, TutorialsRepository.MAX_TOMBSTONES_PER_FRIEND)
    }

    internal suspend fun withdrawClaim(address: String, author: String, at: Long) = db.withTransaction {
        val prefix = "${SkativeClaim.KIND}:$author:"
        if (!address.startsWith(prefix) || !isSafeClaimId(address.removePrefix(prefix))) return@withTransaction
        val capped = minOf(at, now() / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS)
        val row = db.remoteClaimDao().byAddress(address)
        if (row != null && row.authorPubkey == author && row.createdAt < capped) {
            evict(row.toDomain())
            db.remoteClaimDao().deleteByAddresses(listOf(address))
            // Only a friend's withdrawn claim loses its vouches, and never the
            // ones this rider issued. The rider's own claim comes back here
            // through the self-wrap of a Friends -> Private, and its vouches
            // are friends' wrapped vouches that cannot be fetched again.
            val mine = me()
            if (!author.equals(mine, ignoreCase = true)) {
                val doomed = db.vouchDao().stamps(address)
                    .filterNot { it.voucherPubkey.equals(mine, ignoreCase = true) }
                    .map { it.id }
                if (doomed.isNotEmpty()) db.vouchDao().deleteByIds(doomed)
            }
        }
        rememberWithdrawal(author, address, capped)
    }

    private suspend fun onPublicClaim(event: NostrEvent) {
        val claim = SkativeClaim.parse(event) ?: return
        if (friends.friend(event.pubkey) == null) return
        store(claim, event.pubkey, event.id, event.toCompactJson(), event.createdAt, key = null, chunkSize = null, arrivedPublic = true)
    }

    private suspend fun onPublicPart(event: NostrEvent) {
        if (friends.friend(event.pubkey) == null || dev.forgesworn.skative.protocol.SkativePart.parse(event) == null) return
        PartIngest(db, feedCacheDir, now).receive(UnsignedEvent(event.kind, event.createdAt, event.tags, event.content),
            event.pubkey, event.id, event.toCompactJson())
    }

    private suspend fun onWrappedPart(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null && sender != me()) return WrapOutcome.NOT_A_FRIEND
        val ingest = PartIngest(db, feedCacheDir, now)
        dev.forgesworn.skative.protocol.SkativePart.parseWithdrawal(rumor)?.let { id ->
            ingest.withdraw(dev.forgesworn.skative.protocol.SkativePart.address(sender, id), sender, rumor.createdAt)
            return WrapOutcome.STORED
        }
        return if (ingest.receive(rumor, sender, eventJson = rumor.toRumorJson(sender).toString())) WrapOutcome.STORED else WrapOutcome.INVALID
    }

    private suspend fun onPublicReport(event: NostrEvent) {
        val me = me().takeIf { it.isNotEmpty() } ?: return
        reports?.onPublicReport(event, me)
    }

    private suspend fun onReportDeletion(event: NostrEvent) {
        val me = me().takeIf { it.isNotEmpty() } ?: return
        reports?.onDeletion(event, me)
    }

    private suspend fun onGiftWrap(wrap: NostrEvent, heldFor: String? = null) {
        // Logged out: nothing is addressed to nobody.
        val me = me().takeIf { it.isNotEmpty() } ?: return
        // Held for somebody else, who logged out while it waited its turn:
        // this login's Signet cannot open it, and failing to is no reason to
        // lose it. It stays held for them.
        if (heldFor != null && !heldFor.equals(me, ignoreCase = true)) return
        // Opened before (and kept or let go then): nothing to hold, nothing to ask My Signet.
        if (openedWraps?.has(me, wrap.id) == true) {
            db.heldGiftWrapDao().deleteFor(wrap.id, me)
            return
        }
        val signer = signers.signer.value
        // My Signet not answering (not reconnected yet, or gone quiet), or a
        // session that is not yet the new login's: the wrap cannot be opened
        // now, so it is kept until it can be, rather than left to whether a
        // relay still has it next time.
        if (signer == null || !signers.signetReachable.value || !signer.pubkeyHex.equals(me, ignoreCase = true)) {
            hold(wrap, me)
            return
        }
        val opened = Nip59.unwrapOrNull(wrap, signer)
        if (opened == null) {
            // Signet going quiet on this very wrap, or the login changing
            // while it was asked, is not the wrap failing to open. Anything
            // else -- not ours, forged, malformed -- is dropped, as it always
            // was.
            when {
                !signers.signetReachable.value -> timedOut(wrap, me)
                me() != me -> hold(wrap, me)
                else -> {
                    db.heldGiftWrapDao().deleteFor(wrap.id, me)
                    // Remembered like an opened one (review M14): a stranger's
                    // junk wrap was otherwise a fresh round trip to My Signet
                    // on every refresh, for as long as a relay kept it.
                    currentCoroutineContext().ensureActive()
                    openedWraps?.add(me, wrap.id)
                }
            }
            return
        }
        db.heldGiftWrapDao().deleteFor(wrap.id, me)
        val (rumor, sender) = opened
        val outcome = when (rumor.kind) {
            SkativeKinds.PART -> onWrappedPart(rumor, sender)
            SkativeKinds.CLAIM -> onWrappedClaim(rumor, sender)
            SkativeKinds.VOUCH -> onWrappedVouch(rumor, sender)
            SkativeKinds.CLIP_OFFER -> onClipOffer(rumor, sender)
            SkativeKinds.OFFER_ACCEPTED -> onOfferAccepted(rumor, sender)
            SkativeKinds.SPONSOR_REQUEST -> onSponsorRequest(rumor, sender)
            SkativeKinds.SKATE_GAME -> onSkateGame(rumor, sender)
            SkativeKinds.SKATE_ANGLE_REQUEST -> onAngleRequest(rumor, sender)
            SkativeKinds.SKATE_GAME_LEFT -> onGameLeftWrap(rumor, sender)
            SkativeKinds.GAME_BAG -> onGameBagWrap(rumor, sender)
            SkativeKinds.TRICK_SUGGESTION -> onTrickSuggestion(rumor, sender, me)
            SkativeKinds.SUGGESTION_LANDED -> onSuggestionLanded(rumor, sender, me)
            SkativeKinds.TUTORIAL_LINK -> onTutorialLink(rumor, sender, me)
            SkativeKinds.TUTORIAL_VIDEO -> onTutorialVideo(rumor, sender, me)
            SkativeKinds.TUTORIAL_WORKED -> onTutorialWorked(rumor, sender, me)
            SkativeKinds.PRIVATE_REPORT -> onPrivateReport(rumor, sender, me)
            SkativeKinds.SECOND_LOOK -> onSecondLook(rumor, sender, me)
            Nip71Video.KIND_NORMAL, Nip71Video.KIND_SHORT -> onWrappedTrain(rumor, sender)
            else -> WrapOutcome.UNKNOWN_KIND
        }
        // Remembered only when nothing more can come of opening it again:
        // what it carried is stored, was already stored, or is malformed for
        // good. A wrap that was passed over for now (its sender is not a
        // friend yet, a kind a later release learns) or whose handler failed
        // is opened again next time, which costs a decrypt and nothing else.
        // Cancelled mid-ingest is not an outcome either.
        if (outcome.remembered) {
            currentCoroutineContext().ensureActive()
            openedWraps?.add(me, wrap.id)
        }
    }

    /**
     * What came of opening one gift wrap, which decides whether it is
     * remembered as opened ([OpenedWraps]).
     */
    internal enum class WrapOutcome(val remembered: Boolean) {
        /** Its rumor was written to the database (or handed to a repository that decided what to keep). */
        STORED(true),

        /** Already stored: the same thing again, so there is nothing to do and nothing to wait for. */
        DUPLICATE(true),

        /** Malformed after opening, or addressed to somebody else: no later release or friend list will change that. */
        INVALID(true),

        /** The sender is not (yet) a friend; adding them later should bring this in. */
        NOT_A_FRIEND(false),

        /** A kind this version does not know; an update may. */
        UNKNOWN_KIND(false),

        /** It refers to something this device does not have yet. */
        NOT_YET(false),

        /** The handler threw (and was told to carry on). */
        FAILED(false),
    }

    /** Runs a repository's handler: carrying on after it throws, but never past a cancellation. */
    private suspend inline fun handled(block: () -> Unit): WrapOutcome = try {
        block()
        WrapOutcome.STORED
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        WrapOutcome.FAILED
    }

    /**
     * Keeps a wrap to open when My Signet answers.
     *
     * Its signature is checked first, because that needs no Signet: a
     * forged wrap is dropped now rather than taking a place in the bounded
     * store from a real one.
     */
    private suspend fun hold(wrap: NostrEvent, me: String) {
        if (wrap.kind != SkativeKinds.GIFT_WRAP || !wrap.verify()) return
        db.heldGiftWrapDao().hold(
            HeldGiftWrapEntity(id = wrap.id, recipientPubkey = me, eventJson = wrap.toCompactJson(), heldAt = now()),
        )
        db.heldGiftWrapDao().trim(MAX_HELD_WRAPS)
    }

    /**
     * My Signet was asked to open [wrap] and did not answer.
     *
     * Usually that is Signet, and the wrap waits like any other. But one
     * Signet never answers for would time out first in every batch and take
     * the rest down with it, so every [WRAP_TIMEOUTS_TO_BACK] it goes to the
     * back of the line, and at [WRAP_TIMEOUTS_TO_DROP] it is let go.
     */
    private suspend fun timedOut(wrap: NostrEvent, me: String) {
        hold(wrap, me)
        val row = db.heldGiftWrapDao().byId(wrap.id) ?: return
        if (!row.recipientPubkey.equals(me, ignoreCase = true)) return
        val timeouts = row.decryptTimeouts + 1
        if (timeouts >= WRAP_TIMEOUTS_TO_DROP) {
            db.heldGiftWrapDao().deleteFor(wrap.id, me)
            return
        }
        val toBack = timeouts % WRAP_TIMEOUTS_TO_BACK == 0
        db.heldGiftWrapDao().update(
            row.copy(decryptTimeouts = timeouts, heldAt = if (toBack) now() else row.heldAt),
        )
    }

    /**
     * Opens the wraps held while My Signet was quiet, oldest first, one after
     * another. Called when Signet starts answering.
     *
     * Each goes through the same door as one off a relay, so what it may do
     * is decided exactly as it would have been. Stops where it is if Signet
     * goes quiet again or the login changes; what is left stays held.
     */
    suspend fun openHeldWraps() {
        // One stretch of work as far as [awaitIdle] is concerned, so it does
        // not read as quiet in the gap between two wraps.
        val counted = busy()
        try {
            openHeldWrapsNow()
        } finally {
            settled(counted)
        }
    }

    private suspend fun openHeldWrapsNow() {
        val me = me().takeIf { it.isNotEmpty() } ?: return
        for (row in db.heldGiftWrapDao().forRecipient(me)) {
            if (!signers.signetReachable.value || me() != me) return
            val wrap = runCatching { NostrEvent.fromJson(Json.parseToJsonElement(row.eventJson)) }.getOrNull()
            if (wrap == null) {
                db.heldGiftWrapDao().delete(row.id)
                continue
            }
            runCatching { ingest(Inbound.GiftWrap(wrap, heldFor = row.recipientPubkey)) }
        }
    }

    /**
     * One gift wrap, ingested as if it had come off a subscription.
     *
     * For a test that seals a wrap exactly as the sending side does and needs
     * to put it through the same door a relay would.
     */
    internal suspend fun receiveGiftWrap(wrap: NostrEvent) = ingest(Inbound.GiftWrap(wrap))

    /** One public vouch off a relay, as the pump hands it over. For tests. */
    internal suspend fun receivePublicVouch(event: NostrEvent) = ingest(Inbound.PublicVouch(event))

    /** One gift wrap, put on the pump's queue as a relay's would be (for a test of [awaitIdle]). */
    internal suspend fun receiveQueued(wrap: NostrEvent) = submit(Inbound.GiftWrap(wrap))

    /**
     * A friend's train, shared at the Friends tier (§15, §35 item 2).
     *
     * [onWrappedClaim]'s filter, for its reason: anyone can address a gift
     * wrap to anyone, so it has to come from a friend -- or from this rider,
     * whose own wrap is how a second device gets the key back. Everything
     * about what the rumor itself must say is [FriendTrains.toRow]'s.
     *
     * The newest copy of a row wins; a slow relay re-delivering an older one
     * does not put back a title the filmer has since changed.
     */
    private suspend fun onWrappedTrain(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null && !sender.equals(signers.activePubkey.value, ignoreCase = true)) {
            return WrapOutcome.NOT_A_FRIEND
        }
        FriendTrains.parseWithdrawal(rumor)?.let { hash ->
            val id = "$sender:$hash"
            val address = FriendTrains.address(id)
            db.withTransaction {
                val at = minOf(rumor.createdAt, now() / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS)
                val row = db.remoteTrainDao().byId(id)
                if (row != null && row.authorPubkey == sender && row.createdAt < at) {
                    evict(FriendTrains.toFeedItem(row))
                    db.remoteTrainDao().delete(id)
                }
                rememberWithdrawal(sender, address, at)
            }
            return WrapOutcome.STORED
        }
        val row = FriendTrains.toRow(rumor, sender, now()) ?: return WrapOutcome.INVALID
        val tombstone = db.remoteWithdrawalDao().byAddress(sender, FriendTrains.address(row.id))
        // Strictly older: on a tie the share wins, in either arrival order.
        if (tombstone != null && row.createdAt < tombstone.withdrawnAt) return WrapOutcome.DUPLICATE
        if (tombstone != null) db.remoteWithdrawalDao().delete(sender, FriendTrains.address(row.id))
        val existing = db.remoteTrainDao().byId(row.id)
        if (existing != null && existing.createdAt > row.createdAt) return WrapOutcome.DUPLICATE
        db.remoteTrainDao().upsert(row)
        return WrapOutcome.STORED
    }

    /**
     * "Will you say I ride for you": one kind 30586 rumor (§17).
     *
     * Unlike a wrapped claim, this is deliberately **not** filtered by the
     * friend list -- a rider asking a brand for flow is a stranger to that
     * brand by definition, and refusing strangers would refuse the whole
     * point. What replaces that filter is stricter: the repository writes
     * nothing unless this device's rider is the *verified owner* of the brand
     * the request names, so a wrap addressed to somebody who owns no brand
     * lands nowhere at all.
     */
    private suspend fun onSponsorRequest(rumor: UnsignedEvent, sender: String): WrapOutcome {
        val me = signers.activePubkey.value ?: return WrapOutcome.FAILED
        return handled { onSponsorRequest?.invoke(rumor, sender, me) }
    }

    /**
     * A challenge to a game of SKATE (kind 30587, §19).
     *
     * Handed straight over: whether the challenge is worth keeping turns on
     * whether it names *this* rider as the opponent and comes from a friend,
     * and both of those are the games repository's questions rather than the
     * wrap's. A failure is swallowed for [onSponsorRequest]'s reason -- one
     * bad rumor must not stop the queue.
     */
    private suspend fun onSkateGame(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { games?.onChallenge(rumor, sender, rumor.createdAt) }
    }

    /** "Show me another angle" on one move (kind 30588, §19). */
    private suspend fun onAngleRequest(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { games?.onAngleRequest(rumor, sender, rumor.createdAt) }
    }

    /**
     * A friend suggesting a trick (kind 30590, §36b). The sender must be a
     * friend and the `p` tag must be this rider; the repository checks the
     * rest (duplicate, muted, already landed, sport known).
     */
    private suspend fun onTrickSuggestion(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { suggestions?.onSuggestion(rumor, sender, me) }
    }

    /**
     * A private abuse report (kind 30594, report abuse v1a): from anyone, since
     * who sent it decides how it counts. Dropped unless it names this rider.
     */
    private suspend fun onPrivateReport(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        val inbox = reports ?: return WrapOutcome.UNKNOWN_KIND
        return handledReport { inbox.onPrivateReport(rumor, sender, me) }
    }

    /** "Ask for a second look" (kind 30595): the reported rider, answered only if it matches one of our own reports. */
    private suspend fun onSecondLook(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        val inbox = reports ?: return WrapOutcome.UNKNOWN_KIND
        return handledReport { inbox.onSecondLook(rumor, sender, me) }
    }

    private suspend inline fun handledReport(block: () -> ReportInbox.Outcome): WrapOutcome = try {
        when (block()) {
            ReportInbox.Outcome.STORED -> WrapOutcome.STORED
            ReportInbox.Outcome.DUPLICATE -> WrapOutcome.DUPLICATE
            ReportInbox.Outcome.INVALID -> WrapOutcome.INVALID
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        WrapOutcome.FAILED
    }

    /** "I landed it" (kind 30591, §36b): the friend the suggestion was sent to, answering it. */
    private suspend fun onSuggestionLanded(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { suggestions?.onSuggestionLanded(rumor, sender, me) }
    }

    /**
     * "Accept and share" (kind 30592, §19a): the opponent's bag snapshot for
     * a both-bags game. The repository checks it is addressed to this rider,
     * from the game's opponent, and holds one for a game not yet known.
     */
    private suspend fun onGameBagWrap(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { games?.onGameBag(rumor, sender, rumor.createdAt) }
    }

    /**
     * A friend's saved YouTube link or its withdrawal (kind 30593, §32). The
     * sender must be a Kin or Kith friend; the repository cleans the URL again
     * and checks the rest.
     */
    private suspend fun onTutorialLink(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { tutorials?.onTutorialLink(rumor, sender, me) }
    }

    /**
     * A friend's uploaded tutorial video or its withdrawal (kind 30596, §29a).
     * The sender must be a Kin or Kith friend; the repository checks the rest,
     * and nothing is downloaded until the rider taps it.
     */
    private suspend fun onTutorialVideo(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { tutorialVideos?.onTutorialVideo(rumor, sender, me) }
    }

    /**
     * A friend's "it worked for me" on one of the rider's own tutorials, or
     * taking it back (kind 30597, §29b).
     *
     * From somebody not proven a friend it is held, not dropped, as a shared
     * tutorial is: the friend list is empty whenever My Signet's directory
     * is not loaded, and a mark dropped then would be lost for good. Dropped,
     * and the wrap remembered, when it is the rider's own, does not name
     * `30596:<me>:<d>`, or no own tutorial with that `d` exists: opening it
     * again would change none of those.
     */
    private suspend fun onTutorialWorked(rumor: UnsignedEvent, sender: String, me: String): WrapOutcome {
        if (sender.equals(me, ignoreCase = true)) return WrapOutcome.INVALID
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        val taken = try {
            tutorialVideos?.onTutorialWorked(rumor, sender, me) ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return WrapOutcome.FAILED
        }
        return if (taken) WrapOutcome.STORED else WrapOutcome.INVALID
    }

    /** "Left the game" (kind 30589, §40): the opponent deleted their copy and forfeited. */
    private suspend fun onGameLeftWrap(rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        return handled { games?.onGameLeft(rumor, sender, rumor.createdAt) }
    }

    /**
     * A claim that is also a move in a game (§19).
     *
     * Called after the claim has been stored, never instead of it: a move is
     * an ordinary claim first, and a rider whose opponent has taken up
     * scootering mid-game should still find the clip in their friends feed
     * even if this device cannot place it in a game. So a rumor with the four
     * tags but no game this device knows about is simply a claim, which is
     * what it was anyway.
     */
    private suspend fun fileAsMove(claim: SkativeClaim, rumor: UnsignedEvent, sender: String): WrapOutcome {
        val move = SkateMove.parse(rumor) ?: return WrapOutcome.STORED
        return handled { games?.onMove(claim, move, sender, rumor.createdAt) }
    }

    private suspend fun onWrappedClaim(rumor: UnsignedEvent, sender: String): WrapOutcome {
        // A wrap from a stranger is not shown: anyone can address a gift wrap
        // to anyone, so the friend list is the only filter that means anything.
        if (friends.friend(sender) == null && !sender.equals(signers.activePubkey.value, ignoreCase = true)) {
            return WrapOutcome.NOT_A_FRIEND
        }
        SkativeClaim.parseWithdrawal(rumor)?.let { d ->
            withdrawClaim("${SkativeClaim.KIND}:$sender:$d", sender, rumor.createdAt)
            return WrapOutcome.STORED
        }
        val (claim, key) = ClipCrypto.parseFriendRumor(rumor) ?: run {
            val plain = SkativeClaim.parse(rumor) ?: return WrapOutcome.INVALID
            val stored = store(plain, sender, null, rumor.toRumorJson(sender).toString(), rumor.createdAt, null, null)
            return withMove(stored, plain, rumor, sender)
        }
        val stored = store(
            claim = claim,
            author = sender,
            eventId = null,
            eventJson = rumor.toRumorJson(sender).toString(),
            createdAt = rumor.createdAt,
            key = key.keyHex,
            chunkSize = key.chunkSize,
        )
        return withMove(stored, claim, rumor, sender)
    }

    /**
     * Files a stored claim as a move if it is one. A move whose challenge has
     * not arrived is simply the claim, kept in the database for
     * `fileMovesThatArrivedFirst`, so it counts as stored; only a filing that
     * threw makes the wrap one to open again.
     */
    private suspend fun withMove(stored: WrapOutcome, claim: SkativeClaim, rumor: UnsignedEvent, sender: String): WrapOutcome {
        if (stored == WrapOutcome.INVALID) return stored
        return if (fileAsMove(claim, rumor, sender) == WrapOutcome.FAILED) WrapOutcome.FAILED else stored
    }


    // ---- trains (decisions-v0.2 §15) ---------------------------------------

    /**
     * A clip offer: somebody filmed this rider and is handing them the clip.
     *
     * Three checks before it reaches the inbox, and each of them is the answer
     * to a different way this could be abused.
     *
     * - **It must come from a friend.** Anyone can address a gift wrap to
     *   anyone, so a stranger could otherwise put a video of anything in a
     *   rider's inbox. The friend list is the only filter that means something.
     * - **The `filmer` tag must be the sender.** The tag says who the offer
     *   claims to be from; only the seal says who it is actually from. An
     *   offer whose two disagree is one of them lying and there is no way to
     *   tell which.
     * - **It must not have lapsed.** §15 gives an offer 30 days, measured from
     *   the rumor's own `created_at` -- NIP-59 backdates the seal and the wrap
     *   but never the rumor, so that is the only honest clock here.
     *
     * An offer the rider has already answered is left exactly as it is. A
     * relay re-delivering it must not put a declined clip back in the inbox,
     * and must not un-answer an accepted one.
     */
    private suspend fun onClipOffer(rumor: UnsignedEvent, sender: String): WrapOutcome {
        val offer = ClipOffer.parse(rumor) ?: return WrapOutcome.INVALID
        if (OfferSport.of(offer) == null) return WrapOutcome.INVALID
        if (!offer.filmerPubkey.equals(sender, ignoreCase = true)) return WrapOutcome.INVALID
        if (friends.friend(sender) == null) return WrapOutcome.NOT_A_FRIEND
        if (ClipOffer.hasExpired(rumor.createdAt, now() / 1000)) return WrapOutcome.INVALID
        if (!isSafeClaimId(offer.id)) return WrapOutcome.INVALID

        val existing = db.clipOfferDao().byId(offer.id)
        if (existing != null && existing.state != ClipOfferState.PENDING.name) return WrapOutcome.DUPLICATE
        db.clipOfferDao().upsert(
            ClipOfferEntity(
                id = offer.id,
                filmerPubkey = sender.lowercase(),
                sport = offer.sport,
                trickId = offer.trick,
                contextId = offer.context,
                modifierIds = offer.modifiers.joinToString(","),
                label = offer.label,
                performed = offer.performed,
                spotId = offer.spot,
                trainId = offer.train,
                startMs = offer.segment.startMs,
                endMs = offer.segment.endMs,
                blobHash = offer.blobHash,
                blobUrl = offer.urls.firstOrNull(),
                imageUrl = offer.image,
                imageHash = offer.imageHash,
                contentKeyHex = offer.clipKey.keyHex,
                chunkSize = offer.clipKey.chunkSize,
                caption = offer.caption,
                // The filmer's own tagging of the segment (§20a), stored as
                // the wire says it so that accepting makes the claim the
                // filmer described rather than a landed one.
                outcome = offer.outcome.tagValue,
                state = ClipOfferState.PENDING.name,
                createdAt = rumor.createdAt,
                receivedAt = now(),
                // A re-delivery keeps the sticker this device already decrypted.
                stickerPath = existing?.stickerPath,
                // §42: the whole train, and who is on screen when. Null is a
                // pre-§42 offer whose blob is the segment alone.
                chapters = dev.forgesworn.skative.protocol.TrainChapters.encode(offer.chapters),
            ),
        )
        return WrapOutcome.STORED
    }

    /**
     * A rider took a clip this device offered them (decisions-v0.2 §15).
     *
     * Two things happen, in this order and only once. The segment is marked
     * accepted with the coordinate of the claim the rider actually made, and
     * the filmer's witnessed-in-person vouch is queued back to them -- the one
     * vouch in Skative nobody taps a button for, because the filmer was
     * holding the camera and has already proved they were there.
     *
     * "Only once" is [TrainAcceptance.shouldVouch]'s job, and it matters: this
     * same wrap arrives from every relay it reached, and a rider should not
     * collect five vouches for one trick.
     *
     * The vouch goes out **only when the rider accepted what was offered**.
     * §15 gives this one away without a tap because the filmer was holding the
     * camera -- which covers the trick they filmed and nothing else. A rider
     * is free to re-tag before accepting, and the acceptance then carries the
     * hash of a different claim; auto-signing that would have the filmer
     * testifying to a trick they never saw. The segment is still marked
     * accepted, the train view says it changed, and the vouch is the filmer's
     * to give by hand.
     */
    private suspend fun onOfferAccepted(rumor: UnsignedEvent, sender: String): WrapOutcome {
        val acceptance = OfferAccepted.parse(rumor) ?: return WrapOutcome.INVALID
        val segment = db.trainSegmentDao().byOfferId(acceptance.offerId)?.toDomain()
        val me = signers.activePubkey.value ?: return WrapOutcome.FAILED
        // The offer it answers is not on this device (yet): nothing to apply it to.
        segment ?: return WrapOutcome.NOT_YET
        if (!TrainAcceptance.accepts(acceptance, sender, me, segment)) return WrapOutcome.INVALID

        db.trainSegmentDao().upsert(
            segment.copy(
                state = TrainSegmentState.ACCEPTED,
                claimAddress = acceptance.claimAddress,
                acceptedContentHash = acceptance.claimContentHash,
                lastError = null,
            ).toEntity(),
        )
        if (TrainAcceptance.autoVouches(acceptance, segment)) onAccepted(acceptance)
        return WrapOutcome.STORED
    }

    private suspend fun onWrappedVouch(rumor: UnsignedEvent, sender: String): WrapOutcome {
        val id = rumor.id(sender)
        Vouch.revokedClaimAddress(rumor)?.let { address ->
            revokeVouch(sender, address, rumor.createdAt, id)
            return WrapOutcome.STORED
        }
        val vouch = Vouch.parse(rumor) ?: return WrapOutcome.INVALID
        return storeVouch(
            VouchStorage.toEntity(
                id = id,
                vouch = vouch,
                voucherPubkey = sender,
                createdAt = rumor.createdAt,
                eventJson = null,
                // §15: the one vouch nobody tapped a button for says so.
                role = if (FilmerVouch.isFilmerVouch(rumor)) FilmerVouch.FILMER else null,
            ),
        )
    }

    private suspend fun onPublicVouch(event: NostrEvent) {
        Vouch.revokedClaimAddress(event)?.let { address ->
            revokeVouch(event.pubkey, address, event.createdAt, event.id)
            return
        }
        val vouch = Vouch.parse(event) ?: return
        storeVouch(
            VouchStorage.toEntity(
                id = event.id,
                vouch = vouch,
                voucherPubkey = event.pubkey,
                createdAt = event.createdAt,
                eventJson = event.toCompactJson(),
                role = if (FilmerVouch.isFilmerVouch(event)) FilmerVouch.FILMER else null,
            ),
        )
    }

    /**
     * Files one vouch as its voucher's one word on that claim (review M12).
     *
     * A self-vouch counts for nothing and is not kept; a copy older than the
     * one held, or than the voucher's own revocation, is not news.
     */
    private suspend fun storeVouch(row: VouchEntity): WrapOutcome {
        if (row.voucherPubkey.equals(row.claimantPubkey, ignoreCase = true)) return WrapOutcome.INVALID
        val slot = Tombstones.vouch(row.voucherPubkey, row.claimAddress)
        if (!tombstones.stands(slot, row.createdAt, row.id)) return WrapOutcome.DUPLICATE
        val held = db.vouchDao().byVoucher(row.claimAddress, row.voucherPubkey)
        if (held.any { !Replaceable.mayReplace(row.createdAt, row.id, it.createdAt, it.id) }) return WrapOutcome.DUPLICATE
        db.vouchDao().replaceFor(row)
        pruneVouches(row.claimAddress)
        return WrapOutcome.STORED
    }

    /** A voucher taking their word back: the row goes, and stays gone against older copies. */
    private suspend fun revokeVouch(voucher: String, claimAddress: String, createdAt: Long, id: String) {
        val held = db.vouchDao().byVoucher(claimAddress, voucher)
        if (held.any { !Replaceable.mayReplace(createdAt, id, it.createdAt, it.id) }) return
        db.withTransaction {
            db.vouchDao().deleteByVoucher(claimAddress, voucher)
            tombstones.record(Tombstones.vouch(voucher, claimAddress), createdAt, id)
        }
    }

    /**
     * Keeps one claim's vouches under the cap (§14).
     *
     * On every write rather than on a timer, for `EveryoneFeedSync.prune`'s
     * reason: a background job that never runs is not a bound. The table had
     * none at all -- a relay is not obliged to honour a filter's `limit` for
     * live events, and anybody may sign a vouch naming anybody's claim
     * address, so one hostile or broken relay in the pool could grow it on a
     * rider's phone without limit. `public_feed` was bounded for exactly this
     * reason in review round 2 and this table was missed.
     */
    private suspend fun pruneVouches(claimAddress: String) {
        val me = signers.activePubkey.value ?: return
        val doomed = FeedRetention.overflowingVouches(
            db.vouchDao().stamps(claimAddress),
            me,
        )
        if (doomed.isNotEmpty()) db.vouchDao().deleteByIds(doomed)
    }

    private suspend fun store(
        claim: SkativeClaim,
        author: String,
        eventId: String?,
        eventJson: String,
        createdAt: Long,
        key: String?,
        chunkSize: Int?,
        arrivedPublic: Boolean = false,
    ): WrapOutcome {
        // The `d` tag is whatever the author put in it. It ends up as a
        // database key and in the feed's URLs, so anything that is not a plain
        // identifier is refused here rather than sanitised at each use.
        if (!isSafeClaimId(claim.id)) return WrapOutcome.INVALID
        val address = claim.address(author)
        val tombstone = db.remoteWithdrawalDao().byAddress(author, address)
        // Strictly older: on a tie the share wins, in either arrival order.
        if (tombstone != null && createdAt < tombstone.withdrawnAt) return WrapOutcome.DUPLICATE
        if (tombstone != null) db.remoteWithdrawalDao().delete(author, address)
        val existing = db.remoteClaimDao().byAddress(address)
        // The newest copy wins, and a re-delivery of an older one from a slow
        // relay must not overwrite an edit -- unless it is the gift wrap
        // carrying the content key, which is the one thing an older copy can
        // still be the only source of.
        if (!RemoteClaimMerge.replaces(existing?.createdAt, createdAt) &&
            !RemoteClaimMerge.carriesNewKey(existing?.contentKeyHex, key)
        ) {
            return WrapOutcome.DUPLICATE
        }
        db.remoteClaimDao().upsert(
            RemoteClaimRow.of(
                claim = claim,
                author = author,
                eventId = eventId,
                eventJson = eventJson,
                createdAt = createdAt,
                contentKeyHex = RemoteClaimMerge.keyToKeep(existing?.contentKeyHex, key),
                chunkSize = chunkSize ?: existing?.chunkSize,
                receivedAt = now(),
                arrivedPublic = arrivedPublic,
            ),
        )
        reports?.noteSeen(author)
        return WrapOutcome.STORED
    }

    companion object {
        private val SAFE_CLAIM_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /**
         * How many unopened wraps are kept. Over two full backlogs of the
         * gift-wrap subscription (limit 200), which is more than a rider's
         * friends send in any quiet spell that ends; the oldest go first.
         */
        const val MAX_HELD_WRAPS: Int = 500

        /** The `limit` of every gift-wrap filter: one page of the inbox (review M14). */
        const val WRAP_LIMIT: Int = 200

        /** How many further pages a refresh walks back past the first. */
        const val MAX_WRAP_PAGES: Int = 5

        /** NIP-56's report kind. */
        const val PUBLIC_REPORT_KIND: Int = 1984

        /** How far back the public-report subscription and the audience of cached authors reach. */
        const val REPORT_WINDOW_SECONDS: Long = 30L * 24 * 60 * 60

        /** How long the audience of report subscriptions must be still before they are re-opened. */
        const val REPORT_RESUBSCRIBE_DEBOUNCE_MS: Long = 750

        /** Report subscriptions kept open before they are replaced by one set over the whole audience. */
        const val MAX_REPORT_SUBSCRIPTIONS: Int = 8

        /** How far back that replacement reaches: the live edge, with room for a relay's clock and the swap. */
        const val REPORT_RESUBSCRIBE_OVERLAP_SECONDS: Long = 10L * 60

        /** `#p` values per kind 1984 filter. */
        const val REPORT_PUBKEYS_PER_FILTER: Int = 200

        /** Unanswered decrypts in a row that send a held wrap to the back of the line. */
        const val WRAP_TIMEOUTS_TO_BACK: Int = 3

        /** Unanswered decrypts after which a held wrap is let go. */
        const val WRAP_TIMEOUTS_TO_DROP: Int = 10

        /**
         * Whether a remote claim's `d` tag is a plain identifier.
         *
         * Skative's own ids are UUIDs, which this allows; anything with a path
         * separator, a dot segment, whitespace or more than 64 characters is a
         * claim this client will not mirror.
         */
        fun isSafeClaimId(id: String): Boolean = SAFE_CLAIM_ID.matches(id)
    }

    private fun RemoteClaimEntity.toDomain() = RemoteClaim(
        address = address,
        authorPubkey = authorPubkey,
        claimId = claimId,
        label = label,
        trickId = trickId,
        sport = sport,
        performed = performed,
        caption = caption,
        visibility = WireVisibility.fromTag(visibility) ?: WireVisibility.PUBLIC,
        clipHash = clipHash,
        clipUrl = clipUrl,
        imageUrl = imageUrl,
        contentHash = contentHash,
        sourceContentHash = sourceContentHashOf(eventJson),
        contentKeyHex = contentKeyHex,
        geohash = geohash,
        spotId = spotId,
        outcome = ClaimOutcome.fromTag(outcome) ?: ClaimOutcome.LANDED,
        brandIds = dev.forgesworn.skative.data.db.splitModifiers(brandIds),
        filmerPubkey = filmerPubkey,
        contentWarningU18 = contentWarningU18,
        createdAt = createdAt,
    )
}

/**
 * [SkativeClaim.sourceContentHash] of a stored claim event or rumor (§42).
 *
 * Only parsed when the JSON names a `source` at all, which almost none do,
 * so a feed of ordinary claims costs a substring search each. A row that will
 * not parse has no source: its vouches simply match its own hash, as before.
 */
internal fun u18WarningOf(eventJson: String): Boolean {
    if (!eventJson.contains("content-warning")) return false
    return runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(eventJson) as kotlinx.serialization.json.JsonObject
        val tags = (obj["tags"] as kotlinx.serialization.json.JsonArray).map { tag ->
            (tag as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        }
        tags.any { it.size >= 2 && it[0] == "content-warning" && it[1].equals("u18", ignoreCase = true) }
    }.getOrDefault(false)
}

internal fun sourceContentHashOf(eventJson: String): String? {
    if (!eventJson.contains("\"source\"")) return null
    return runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(eventJson) as kotlinx.serialization.json.JsonObject
        val tags = (obj["tags"] as kotlinx.serialization.json.JsonArray).map { tag ->
            (tag as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        }
        val rumor = dev.forgesworn.skative.protocol.UnsignedEvent(
            kind = SkativeClaim.KIND,
            createdAt = 0,
            tags = tags,
            content = "",
        )
        SkativeClaim.parse(rumor)?.sourceContentHash()
    }.getOrNull()
}
