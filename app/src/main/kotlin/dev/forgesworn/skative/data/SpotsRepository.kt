package dev.forgesworn.skative.data

import android.content.res.AssetManager
import androidx.room.withTransaction
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotAuthorTier
import dev.forgesworn.skative.core.SpotBrands
import dev.forgesworn.skative.core.SpotBuilders
import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.core.SpotMerge
import dev.forgesworn.skative.core.SpotRecord
import dev.forgesworn.skative.core.SpotSeedLoader
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SpotFlagEntity
import dev.forgesworn.skative.data.db.SpotFlagReplyEntity
import dev.forgesworn.skative.data.db.SpotOwnerEntity
import dev.forgesworn.skative.data.db.SpotPhotoEntity
import dev.forgesworn.skative.data.db.SpotRecordEntity
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.Publisher
import dev.forgesworn.skative.social.SpotWire
import dev.forgesworn.skative.protocol.NipVa
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.OwnershipClaim
import dev.forgesworn.skative.protocol.OwnershipStatus
import dev.forgesworn.skative.protocol.OwnershipVerifier
import dev.forgesworn.skative.protocol.SkativeSpot
import dev.forgesworn.skative.protocol.SkativeVerifiers
import dev.forgesworn.skative.protocol.VerifierAttestation
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.SpotFlag
import dev.forgesworn.skative.protocol.OwnershipResult
import dev.forgesworn.skative.protocol.SpotFlagReason
import dev.forgesworn.skative.protocol.SpotFlagReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID

/** What a spot's owner has to publish, and where, to prove it is theirs (§12). */
data class ClaimInstructions(val domain: String, val url: String, val json: String)

/** An owner's answer to a flag, as the spot screen shows it. */
data class SpotFlagReplyView(
    val id: String,
    val flagEventId: String,
    val note: String,
    val authorPubkey: String,
    val createdAt: Long,
    val pending: Boolean,
)

/** Somebody who has proved a spot is theirs (§12). */
data class SpotOwner(
    val pubkey: String,
    /** `domain` or `verifier`. */
    val method: String,
    val domain: String? = null,
    /** Milliseconds, as this device verified it. */
    val verifiedAt: Long,
)

/**
 * The two directions of §17's `carries` link for one spot.
 *
 * [carries] is what a shop's page shows ("Stocks") and [stockedBy] what a
 * brand's does ("Stocked by"); exactly one of them is ever non-empty for a
 * given record, and both come out of the same scan of the directory.
 */
data class SpotBrandLinks(
    val carries: List<Spot> = emptyList(),
    val stockedBy: List<Spot> = emptyList(),
)

/**
 * The two directions of the `builtBy` link for one spot (§13).
 *
 * [builtBy] is what a park's detail shows and [builtParks] what a builder's
 * does, and exactly one of them is ever non-empty for a given record -- but
 * both are read from the same scan of the directory, so they travel together.
 */
data class SpotBuilderLinks(
    val builtBy: List<Spot> = emptyList(),
    val builtParks: List<Spot> = emptyList(),
)

/**
 * Both directions of §21a's coach link, from one scan of the directory.
 *
 * [covers] is what a coach's own listing names; [coachesHere] is every coach
 * whose listing names *this* spot. Exactly one is ever populated for a given
 * record, and neither is an attestation -- both are the coach's own word.
 */
data class SpotCoachLinks(
    val covers: List<Spot> = emptyList(),
    val coachesHere: List<Spot> = emptyList(),
)

/** A flag as the spot screen shows it. */
data class SpotFlagView(
    val id: String,
    val spotId: String,
    val reason: SpotFlagReason,
    val note: String,
    val authorPubkey: String,
    val createdAt: Long,
    /** Not yet on a relay: queued, or the rider is offline. */
    val pending: Boolean,
)

/**
 * The spots and parks directory (decisions-v0.2 §12).
 *
 * Three sources feed one table. The APK's asset files seed it; the rider's own
 * edits and new spots go in locally and out as kind 30581; other people's
 * records arrive over the wire. Which of those the screen shows for a given
 * spot is [SpotMerge]'s decision and nothing else's -- this class's job is to
 * keep the three in the same place and never to lose the rider's own work.
 *
 * The one invariant worth stating: a row the rider has edited is theirs. A
 * seed upgrade skips it ([SpotSeedPlan]) and an incoming record only replaces
 * it if the merge says the record wins, which for the rider's own edits it
 * never does.
 */
class SpotsRepository(
    private val db: SkativeDatabase,
    private val assets: AssetManager,
    private val signers: SignerProvider,
    private val friends: FriendsRepository,
    private val publisher: Publisher,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * How a `.well-known/skative.json` is fetched (§12).
     *
     * A lambda so the verification rule can be exercised without a network and
     * without pointing a test at somebody's real domain.
     */
    private val fetchWellKnown: suspend (String) -> String? = WellKnownFetch.overHttp(),
    /**
     * Where the shared directory flow lives (see [observeSpots]).
     *
     * The app's own scope, so the sharing outlives any one screen; its own
     * scope by default so a test can construct this without one.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /**
     * Whether this identity may publish a spot record, a flag, a reply to
     * one or an ownership claim (§4, §21c): all are public, signed, and place
     * a rider at a named spot. Read at the tap here and again by the publisher at the send,
     * exactly as an RSVP is. Defaults to "yes" for a test and a local identity.
     */
    private val publicPublishing: Flow<Boolean> = flowOf(true),
) {

    /** Refuses before anything is written, so a dependant's screen says why. */
    private suspend fun requirePublicPublishing() {
        if (!publicPublishing.first()) throw IllegalStateException(EventsRepository.GUARDIAN_CLOSED_MESSAGE)
    }

    private val ingestLock = Mutex()
    private val tombstones = Tombstones(db, now)

    // ---- reading ---------------------------------------------------------

    /**
     * The whole directory, decoded once for everybody watching it.
     *
     * Six screens' worth of flows are built on this one -- the brands, the
     * businesses, both sides of the brand/shop link, the builder link, the map
     * -- and each of them used to open its own query and decode every row on
     * a seeded phone, which is thousands, on every write to any of them. One
     * `shareIn` and they share the scan.
     *
     * `replay = 1` rather than a [kotlinx.coroutines.flow.StateFlow]: a state
     * flow needs an initial value, and the only honest one here is an empty
     * directory, which would flash "no spots" at a rider whose phone has two
     * thousand. A replayed cache hands a late subscriber the real list if
     * there is one and makes it wait for the query if there is not, which is
     * what the unshared flow did.
     *
     * `WhileSubscribed` with a grace period so a rotation or a tab change does
     * not tear the query down and rebuild it -- and `replayExpirationMillis =
     * 0` so that when it *does* stop, the cached list goes with it. A replay
     * kept past the end of the query is a list nothing is updating any more,
     * and the callers that take `first()` off this would have been handed
     * yesterday's directory without ever asking the database.
     */
    private val sharedSpots: Flow<List<Spot>> =
        db.spotDao().observeAll()
            .map { rows -> rows.map { it.toDomain() } }
            .shareIn(
                scope,
                SharingStarted.WhileSubscribed(stopTimeoutMillis = SHARE_STOP_MS, replayExpirationMillis = 0),
                replay = 1,
            )

    fun observeSpots(): Flow<List<Spot>> = sharedSpots

    /**
     * One spot, with the photos this device will load for it.
     *
     * Only `https` photos, and only those the rider, a friend, a verified
     * owner or the shipped catalogue put there: opening a spot loads every
     * photo on it, and a photo URL any stranger can attach to any park is a
     * way of learning who opened it, and when, from their IP address.
     */
    fun observeSpot(id: String): Flow<Spot?> =
        db.spotDao().observeById(id).combine(db.spotPhotoDao().observeForSpot(id)) { row, photos ->
            if (row == null) return@combine null
            val trusted = trustedAuthors(id)
            row.toDomain(
                photos
                    .filter { isFetchable(it.url) && (it.authorPubkey == null || it.authorPubkey.lowercase() in trusted) }
                    .map { it.url },
            )
        }

    /**
     * The spot's calendar feed, if this device should fetch it on open.
     *
     * The same rule as [observeSpot]'s photos: an `https` URL from the
     * rider's own edit, the shipped catalogue, or a record by the rider, a
     * friend or a verified owner. Anybody may publish a record for any spot
     * and the merge may let a stranger's win -- for opening hours, that is the
     * point -- but fetching a stranger's URL the moment the spot opens tells
     * them who looked.
     */
    suspend fun fetchableCalendarUrl(spotId: String): String? {
        val row = db.spotDao().byId(spotId) ?: return null
        val url = row.calendarUrl?.trim()?.takeIf { isFetchable(it) } ?: return null
        if (row.editedLocally) return url
        val winner = resolve(spotId).winner ?: return url
        if (winner.tier == SpotAuthorTier.ANYONE) return null
        return url.takeIf { winner.spot.calendarUrl?.trim() == url }
    }

    private suspend fun trustedAuthors(spotId: String): Set<String> = buildSet {
        signers.activePubkey.value?.takeIf { it.isNotBlank() }?.let { add(it.lowercase()) }
        runCatching { friends.friends() }.getOrDefault(emptyList()).forEach { add(it.pubkey.lowercase()) }
        db.spotOwnerDao().forSpot(spotId).forEach { add(it.pubkey.lowercase()) }
    }

    private fun isFetchable(url: String): Boolean = url.trim().startsWith("https://", ignoreCase = true)

    fun observeFlags(spotId: String): Flow<List<SpotFlagView>> =
        db.spotFlagDao().observeForSpot(spotId).map { rows -> rows.map { it.toView() } }

    /** Every flag anyone has raised, newest first: the list screen's "Flagged near you". */
    fun observeRecentFlags(): Flow<List<SpotFlagView>> =
        db.spotFlagDao().observeRecent().map { rows -> rows.map { it.toView() } }

    fun observePhotos(spotId: String): Flow<List<String>> =
        db.spotPhotoDao().observeForSpot(spotId).map { rows -> rows.map { it.url } }

    /** How many spots came from the shipped seed. Shown in Settings → About. */
    fun observeSeededCount(): Flow<Int> = db.spotDao().observeSeededCount()

    /** How many of those are shops, which ship in a file of their own (§12). */
    fun observeSeededShopCount(): Flow<Int> =
        db.spotDao().observeSeededCountOfKind(SpotVocabulary.KIND_SHOP)

    /** How many are builders and suppliers, which ship in a third file (§13). */
    fun observeSeededBusinessCount(): Flow<Int> =
        db.spotDao().observeSeededCountOfKinds(
            listOf(SpotVocabulary.KIND_BUILDER, SpotVocabulary.KIND_SUPPLIER),
        )

    /** How many are brand listings, which ship in a fourth file (§17). */
    fun observeSeededBrandCount(): Flow<Int> =
        db.spotDao().observeSeededCountOfKind(SpotVocabulary.KIND_BRAND)

    /** Every brand listing on the device, for the pickers and the directory (§17). */
    fun observeBrands(): Flow<List<Spot>> =
        observeSpots().map { spots -> SpotBrands.brands(spots) }

    /**
     * Both sides of the brand/shop link for one spot, in one pass (§17).
     *
     * One flow rather than two, for [observeBuilderLinks]'s reason: a shop
     * wants the brands it stocks and a brand wants the shops that stock it,
     * and both come out of the same scan of the directory.
     *
     * [near] is the rider's own geohash and never leaves this call: it decides
     * the order of the "Stocked by" list and is not written anywhere.
     */
    fun observeBrandLinks(spotId: String, near: String? = null): Flow<SpotBrandLinks> =
        observeSpots().map { spots ->
            val spot = spots.firstOrNull { it.id == spotId }
            SpotBrandLinks(
                carries = spot?.let { SpotBrands.carriedBy(spots, it) }.orEmpty(),
                stockedBy = if (spot != null && SpotBrands.isBrand(spot.kind)) {
                    SpotBrands.stockedBy(spots, spotId, near)
                } else {
                    emptyList()
                },
            )
        }

    /**
     * Writes an unclaimed brand listing for a name the rider typed (§17).
     *
     * Local only, and deliberately: minting a listing is not the same as
     * publishing a 30581 about it, and a rider tagging "my mate's board
     * company" on a private clip has not asked to put a record on the relays.
     * The listing goes out with the first record anybody actually edits.
     *
     * A no-op when the id already exists, whatever it currently says: the
     * point is a row for the id to resolve against, not a rewrite of a brand
     * somebody else has curated.
     */
    suspend fun ensureBrandListing(brandId: String, name: String): Spot? {
        if (!isSafeSpotId(brandId)) return null
        db.spotDao().byId(brandId)?.let { return it.toDomain() }
        val listing = Spot(
            id = brandId,
            name = name.trim(),
            kind = SpotVocabulary.KIND_BRAND,
            onlineOnly = true,
            source = SpotVocabulary.SOURCE_USER,
            status = SpotVocabulary.STATUS_UNKNOWN,
        )
        db.spotDao().upsert(listing.toEntity())
        return listing
    }

    /**
     * Both sides of the builder link for one spot, in one pass (§13).
     *
     * One flow rather than two, because both answers come out of the same
     * scan of the directory and a screen showing a park wants the builders
     * while a screen showing a builder wants the parks -- subscribing twice
     * would map two and a half thousand rows twice on every change.
     *
     * In memory, like every other spot question in this app: a `LIKE` over a
     * comma-joined column would be a second implementation of a rule
     * [SpotBuilders] already owns.
     */
    fun observeBuilderLinks(spotId: String): Flow<SpotBuilderLinks> =
        observeSpots().map { spots ->
            val spot = spots.firstOrNull { it.id == spotId }
            SpotBuilderLinks(
                builtBy = spot?.let { SpotBuilders.buildersOf(spots, it) }.orEmpty(),
                builtParks = if (spot != null && SpotBuilders.isBusiness(spot.kind)) {
                    SpotBuilders.builtParks(spots, spotId)
                } else {
                    emptyList()
                },
            )
        }

    /**
     * Both directions of the coach link (§21a), the shape
     * [observeBuilderLinks] uses and for the same reasons: one scan of the
     * directory, in memory, over a rule [SpotCoaches] owns.
     */
    fun observeCoachLinks(spotId: String): Flow<SpotCoachLinks> =
        observeSpots().map { spots ->
            val spot = spots.firstOrNull { it.id == spotId }
            SpotCoachLinks(
                covers = if (spot != null && SpotCoaches.isCoach(spot.kind)) {
                    SpotCoaches.coveredSpots(spots, spot)
                } else {
                    emptyList()
                },
                // Every spot, not only a park: §21d lets a shop that hosts
                // sessions say a coach works there, and a coach may cover a
                // street spot they have permission for.
                coachesHere = if (spot == null || SpotCoaches.isCoach(spot.kind)) {
                    emptyList()
                } else {
                    SpotCoaches.coveringSpot(spots, spotId)
                },
            )
        }

    /**
     * Every verified owner on the device, as spot id to pubkeys.
     *
     * The shape `EventCancellations` and `CoachTrust` both take: "is the
     * signer a verified owner of the place this is about" is asked of a
     * screenful of records at a time, and the table is a handful of rows.
     */
    fun observeOwnersBySpot(): Flow<Map<String, List<String>>> =
        db.spotOwnerDao().observeAllOwners().map { rows ->
            rows.groupBy({ it.spotId }, { it.pubkey.lowercase() })
        }

    /** Every builder and supplier on the device, for the edit screen's picker (§13). */
    fun observeBusinesses(): Flow<List<Spot>> =
        observeSpots().map { spots -> spots.filter { SpotBuilders.isBusiness(it.kind) } }

    suspend fun spot(id: String): Spot? =
        db.spotDao().byId(id)?.toDomain(db.spotPhotoDao().forSpot(id).map { it.url })

    /** The geohashes worth subscribing to: the spots this rider edits or skates at. */
    suspend fun riderRegions(): List<String> = db.spotDao().riderRegionGeohashes()

    /** Every version of this spot anyone has published, newest first, with whose it is. */
    suspend fun history(spotId: String): List<SpotRecord> = resolve(spotId).history

    /**
     * The answers to this spot's flags, oldest first so a thread reads downwards.
     *
     * Only those signed by a verified owner of the spot: the screen labels
     * every one "Owner's reply", and a kind 1985 answer is something anybody
     * can sign. The rows are kept whoever wrote them, because ownership is
     * proved on its own schedule and is checked here, at read time.
     */
    fun observeFlagReplies(spotId: String): Flow<List<SpotFlagReplyView>> =
        db.spotFlagReplyDao().observeForSpot(spotId).combine(db.spotOwnerDao().observeForSpot(spotId)) { rows, owners ->
            val verified = owners.map { it.pubkey.lowercase() }.toSet()
            rows.filter { it.authorPubkey.lowercase() in verified }.map {
                SpotFlagReplyView(
                    id = it.id,
                    flagEventId = it.flagEventId,
                    note = it.note,
                    authorPubkey = it.authorPubkey,
                    createdAt = it.createdAt,
                    pending = it.eventId == null,
                )
            }
        }

    /** Who has proved this spot is theirs, if anyone (§12). */
    fun observeOwners(spotId: String): Flow<List<SpotOwner>> =
        db.spotOwnerDao().observeForSpot(spotId).map { rows ->
            rows.map { SpotOwner(it.pubkey, it.method, it.domain, it.verifiedAt) }
        }

    /** Every spot id anybody has proved is theirs, for §17's daily well-known pass. */
    suspend fun ownedSpotIds(): Set<String> =
        db.spotOwnerDao().allOwners().map { it.spotId }.toSet()

    /**
     * Each owned spot's verified domain: the one the §12 flow fetched and
     * found the owner's key in. Never the spot record's `website`, which any
     * stranger's newer record can change. A spot owned only on a verifier's
     * word has no domain here.
     */
    suspend fun verifiedOwnerDomains(): Map<String, String> =
        db.spotOwnerDao().allOwners()
            .filter { it.method == OwnershipClaim.METHOD_DOMAIN && !it.domain.isNullOrBlank() }
            .sortedBy { it.verifiedAt }
            .associate { it.spotId to it.domain!! }

    suspend fun owners(spotId: String): List<SpotOwner> =
        db.spotOwnerDao().forSpot(spotId).map { SpotOwner(it.pubkey, it.method, it.domain, it.verifiedAt) }

    /**
     * The website this spot is allowed to be claimed against, as of
     * [beforeCreatedAt] (§12).
     *
     * This is the whole security of the domain method, and [OwnershipDomains]
     * is where the rule is written down and tested. The short version: the
     * shipped seed, or an already-verified owner's earlier record, and nothing
     * else. "Anybody else's earlier record" was not enough -- two keys defeat
     * it between them.
     */
    suspend fun websiteBefore(spotId: String, beforeCreatedAt: Long, claimant: String): String? =
        OwnershipDomains.accepted(
            seedWebsite = loadSeedSpot(spotId)?.website,
            records = db.spotRecordDao().forSpot(spotId).map {
                OwnershipDomains.Record(
                    authorPubkey = it.authorPubkey,
                    createdAt = it.createdAt,
                    website = it.toRecord()?.spot?.website,
                )
            },
            verifiedOwners = db.spotOwnerDao().forSpot(spotId).map { it.pubkey }.toSet(),
            beforeCreatedAt = beforeCreatedAt,
            claimant = claimant,
        )

    /**
     * The spots this rider has a stake in: ones they have edited, and ones
     * they have landed a clip at (§13).
     *
     * What the Events subscription asks for on top of the regions: a jam at
     * the rider's local park matters wherever they happen to be today, and a
     * region filter would stop hearing about it the moment they drove home.
     */
    suspend fun claimedSpotIds(limit: Int = OWNERSHIP_SPOT_LIMIT): List<String> =
        db.spotDao().riderSpotIds(limit)

    /** The same spots, as the precision-8 geohashes an Events filter can ask for. */
    suspend fun claimedSpotGeohashes(limit: Int = OWNERSHIP_SPOT_LIMIT): List<String> =
        db.spotDao().riderSpotGeohashes(limit)

    /** The spot ids inside the regions the Spots subscription already watches. */
    suspend fun spotIdsInRegions(regions: List<String>, limit: Int = OWNERSHIP_SPOT_LIMIT): List<String> =
        if (regions.isEmpty()) emptyList() else db.spotDao().idsInRegions(regions, limit)

    // ---- writing ---------------------------------------------------------

    /**
     * Saves the rider's edit and queues the kind 30581 that says so.
     *
     * The local row is written first and marked [editedLocally] so no seed
     * upgrade and no incoming record can walk over it; the record row under
     * the rider's own pubkey goes in at the same time so the merge sees the
     * edit immediately rather than when the relay answers.
     */
    suspend fun saveEdit(spot: Spot): String {
        val author = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        val existing = db.spotDao().byId(spot.id)
        val updated = spot.copy(updatedAt = now() / 1000, updatedBy = author)
        db.withTransaction {
            db.spotDao().upsert(updated.toEntity(seedVersion = existing?.seedVersion, editedLocally = true))
            db.spotRecordDao().upsert(
                SpotRecordEntity(
                    spotId = spot.id,
                    authorPubkey = author,
                    eventId = null,
                    eventJson = SpotWire.toRecord(updated).toUnsigned(updated.updatedAt).toRumorJson(author).toString(),
                    createdAt = updated.updatedAt,
                    receivedAt = now(),
                ),
            )
        }
        publisher.publishSpot(spot.id)
        return spot.id
    }

    /** A brand new spot the rider added, with a fresh UUID for a `d` tag. */
    suspend fun createSpot(spot: Spot): String {
        val id = spot.id.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        return saveEdit(spot.copy(id = id))
    }

    /**
     * Flags a spot: a NIP-32 label, not an edit (§12).
     *
     * The row lands immediately with [SpotFlagView.pending] set, because a
     * rider standing at a padlocked gate should see their flag on the screen
     * whether or not there is signal in the car park.
     */
    suspend fun flag(spotId: String, reason: SpotFlagReason, note: String): String {
        val author = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        val id = UUID.randomUUID().toString()
        // The `a` tag names the record the rider is looking at. For a seeded
        // spot nobody has published, there is no author to name and the rider
        // becomes it -- the flag still resolves to the right spot id, which is
        // what every reader keys on.
        val recordAuthor = resolve(spotId).winner?.author ?: author
        db.spotFlagDao().upsert(
            SpotFlagEntity(
                id = id,
                spotId = spotId,
                spotAddress = "${SkativeSpot.KIND}:$recordAuthor:$spotId",
                authorPubkey = author,
                reason = reason.tagValue,
                note = note,
                createdAt = now() / 1000,
            ),
        )
        publisher.publishSpotFlag(id)
        return id
    }

    /**
     * Answers a flag (§12).
     *
     * Only useful on a flag that has been published -- a reply points at an
     * event id, and a flag still sitting in somebody's outbox has none -- so
     * the caller is expected to have one. Written locally first, like every
     * other publish, so the words are on the screen before the relay has been
     * asked.
     */
    suspend fun replyToFlag(spotId: String, flagEventId: String, note: String): String {
        val trimmed = note.trim()
        require(trimmed.isNotEmpty()) { "a reply with nothing in it is not a reply" }
        requirePublicPublishing()
        val id = UUID.randomUUID().toString()
        db.spotFlagReplyDao().upsert(
            SpotFlagReplyEntity(
                id = id,
                spotId = spotId,
                flagEventId = flagEventId,
                authorPubkey = signers.requirePubkey().lowercase(),
                note = trimmed,
                createdAt = now() / 1000,
            ),
        )
        publisher.publishSpotFlagReply(id)
        return id
    }

    /**
     * Claims a spot by domain, checks the claim, and publishes it if it holds
     * (§12).
     *
     * The check happens before anything is published, so a rider who has not
     * uploaded the file yet is told so rather than putting an unverifiable
     * assertion about somebody else's park on a relay. The domain is not the
     * rider's to choose: it comes from what the spot already said, which is
     * what [websiteBefore] enforces.
     */
    suspend fun claimOwnership(spotId: String): OwnershipResult {
        val me = signers.requirePubkey().lowercase()
        // A claim is a signed public statement tying the rider to a named
        // park, so it is gated like a spot record (§4, §21c).
        requirePublicPublishing()
        val known = websiteBefore(spotId, now() / 1000 + 1, me)
        val domain = known?.let { OwnershipClaim.normaliseDomain(it) }.orEmpty()
        val claim = OwnershipClaim(spotId = spotId, domain = domain)
        val result = OwnershipVerifier.verify(claim, me, known, fetchWellKnown)
        if (result.status == OwnershipStatus.VERIFIED) {
            recordOwner(spotId, me, OwnershipClaim.METHOD_DOMAIN, claim.domain)
            publisher.publishSpotOwnership(spotId, claim.domain)
        }
        return result
    }

    /** The `.well-known` file a spot's owner has to host, and where to put it. */
    suspend fun claimInstructions(spotId: String): ClaimInstructions? {
        val me = signers.requirePubkey().lowercase()
        val website = websiteBefore(spotId, now() / 1000 + 1, me) ?: return null
        val domain = OwnershipClaim.normaliseDomain(website).takeIf { it.isNotBlank() } ?: return null
        return ClaimInstructions(
            domain = domain,
            url = OwnershipClaim(spotId = spotId, domain = domain).wellKnownUrl(),
            json = """
                {
                  "pubkeys": ["$me"],
                  "spots": ["$spotId"]
                }
            """.trimIndent(),
        )
    }

    /**
     * Takes back the rider's own published record for this spot.
     *
     * Withdrawing is about what other people can read, not about forgetting
     * where the park is -- but leaving the rider's edited values in place
     * while clearing `editedLocally` used to mean a future seed upgrade would
     * silently overwrite them with no warning at the moment that stopped being
     * the rider's asserted version. [SpotWithdrawPlan] makes that immediate
     * instead: a seeded spot goes back to what the seed currently says, and a
     * spot the rider created (nothing to go back to) keeps its edit and its
     * `editedLocally` flag.
     */
    suspend fun withdrawRecord(spotId: String) {
        val author = signers.requirePubkey().lowercase()
        if (db.spotRecordDao().byAuthor(spotId, author) == null) return
        // The seed file is read before the transaction opens: it is an asset
        // parse of a few thousand rows and it has no business inside a write.
        val restored = db.spotDao().byId(spotId)?.let { row ->
            val current = row.toDomain(db.spotPhotoDao().forSpot(spotId).map { it.url })
            val seedSpot = if (current.isSeeded) loadSeedSpot(spotId) else null
            val (spot, editedLocally) = SpotWithdrawPlan.restore(current, seedSpot)
            spot.toEntity(seedVersion = row.seedVersion, editedLocally = editedLocally)
        }
        ingestLock.withLock {
            db.withTransaction {
                restored?.let { db.spotDao().upsert(it) }
                // And the rider's own record goes now, in the same breath.
                //
                // It used to wait for a relay to accept the kind 5, which can
                // be a car park away or never. In between, any kind 30581 for
                // this spot arriving from anyone re-ran the merge over
                // `spot_records` -- the rider's withdrawn record included --
                // and SELF wins, so the row was rewritten to exactly the
                // values they had just taken back. The same window left
                // `hasOwnRecord` true, so the screen offered Withdraw again
                // and queued a second deletion.
                //
                // The deletion request carries the spot id in its own payload
                // and needs nothing from this row, the same shape `removeFlag`
                // uses below.
                db.spotRecordDao().delete(spotId, author)
            }
        }
        publisher.withdrawSpot(spotId)
    }

    /** The current seed file's version of a spot id, or null when no seed file carries it. */
    private fun loadSeedSpot(spotId: String): Spot? {
        val seeds = SEED_FILES.mapNotNull { name ->
            runCatching {
                assets.open("catalogue/spots/$name").bufferedReader().use { it.readText() }
            }.getOrNull()?.let { SpotSeedLoader.parse(it) }
        }
        return SpotSeedLoader.merge(seeds).firstOrNull { it.id == spotId }
    }

    /**
     * Takes back a flag.
     *
     * The row goes at once and the deletion request carries the event id in
     * its own payload -- the same shape as unpublishing a claim, and for the
     * same reason: a rider who taps Withdraw and still sees the flag taps it
     * again, and queues the job twice.
     */
    suspend fun removeFlag(flagId: String) {
        signers.requirePubkey()
        val row = db.spotFlagDao().byId(flagId) ?: return
        db.spotFlagDao().delete(flagId)
        row.eventId?.let { publisher.withdrawSpotFlag(flagId, it) }
    }

    /** Whether the rider has published a record of their own for this spot. */
    suspend fun hasOwnRecord(spotId: String): Boolean =
        db.spotRecordDao().byAuthor(spotId, signers.activePubkey.value.orEmpty().lowercase()) != null

    /** Queues a photo for Blossom, in the clear: a park is a public place (§12). */
    suspend fun addPhoto(spotId: String, file: File): String =
        publisher.uploadSpotPhoto(spotId, file.absolutePath)

    // ---- the wire --------------------------------------------------------

    /** One kind 30581 off a relay. Untrusted: anything that does not parse is dropped. */
    suspend fun ingestRecord(event: NostrEvent) {
        val record = SkativeSpot.parse(event) ?: return
        if (!isSafeSpotId(record.id)) return
        ingestLock.withLock {
            val existing = db.spotRecordDao().byAuthor(record.id, event.pubkey.lowercase())
            // Addressable: a re-delivery of an older copy is not an edit.
            if (existing != null && existing.createdAt >= event.createdAt) return@withLock
            db.spotRecordDao().upsert(
                SpotRecordEntity(
                    spotId = record.id,
                    authorPubkey = event.pubkey.lowercase(),
                    eventId = event.id,
                    eventJson = event.toCompactJson(),
                    createdAt = event.createdAt,
                    receivedAt = now(),
                ),
            )
            record.images.filter { isFetchable(it) }.forEach { url ->
                db.spotPhotoDao().upsert(
                    SpotPhotoEntity(
                        spotId = record.id,
                        url = url,
                        sha256 = null,
                        authorPubkey = event.pubkey.lowercase(),
                        addedAt = now(),
                    ),
                )
            }
            applyWinner(record.id)
        }
    }

    /**
     * One kind 1985 off a relay: a flag, or an answer to one.
     *
     * The reply is checked for first, because a reply carries an `e` tag and
     * no `l` value -- reading it as a flag would put an owner's "we fixed the
     * gate" on every reader's screen as another complaint.
     */
    suspend fun ingestFlag(event: NostrEvent) {
        SpotFlagReply.parse(event)?.let { reply ->
            val spotId = reply.spotId()?.takeIf { isSafeSpotId(it) } ?: return
            ingestLock.withLock {
                db.spotFlagReplyDao().upsert(
                    SpotFlagReplyEntity(
                        id = event.id,
                        spotId = spotId,
                        flagEventId = reply.flagEventId,
                        authorPubkey = event.pubkey.lowercase(),
                        note = reply.note,
                        createdAt = event.createdAt,
                        eventId = event.id,
                    ),
                )
            }
            return
        }
        val flag = SpotFlag.parse(event) ?: return
        val spotId = flag.spotId() ?: return
        if (!isSafeSpotId(spotId)) return
        ingestLock.withLock {
            db.spotFlagDao().upsert(
                SpotFlagEntity(
                    id = event.id,
                    spotId = spotId,
                    spotAddress = flag.spotAddress,
                    authorPubkey = event.pubkey.lowercase(),
                    reason = flag.reason.tagValue,
                    note = flag.note,
                    createdAt = event.createdAt,
                    eventId = event.id,
                    eventJson = event.toCompactJson(),
                ),
            )
        }
    }

    /**
     * One kind 31000 off a relay: an ownership claim, or a verifier's word for
     * one (§12).
     *
     * A domain claim is re-verified here rather than taken at face value --
     * the event says "I own this and my domain is X", and only fetching X's
     * well-known file makes that worth anything. The check is quiet on every
     * failure: an unverifiable claim leaves the spot exactly as it was, with
     * no owner, which is the honest outcome and not an error anybody needs to
     * see.
     */
    suspend fun ingestOwnership(event: NostrEvent) {
        val attestation = NipVa.parse(event) ?: return
        // NIP-VA revokes by replacement, never by deletion: the same author
        // publishes the same attestation with `status` = `revoked`. Nothing
        // acted on that, so an owner who gave a park up -- or who was found
        // not to own it -- stayed the verified owner here forever, with their
        // record still winning the merge. OwnershipClaim.parse returns null
        // for a revocation, so it has to be read before that.
        if (attestation.revoked) {
            revokeOwnership(attestation, event.pubkey, event.createdAt, event.id)
            return
        }
        OwnershipClaim.parse(attestation)?.let { claim ->
            if (!isSafeSpotId(claim.spotId)) return
            if (db.spotDao().byId(claim.spotId) == null) return
            val known = websiteBefore(claim.spotId, event.createdAt, event.pubkey)
            val result = runCatching {
                OwnershipVerifier.verify(claim, event.pubkey, known, fetchWellKnown)
            }.getOrNull() ?: return
            if (result.status != OwnershipStatus.VERIFIED) return
            recordOwner(claim.spotId, event.pubkey, OwnershipClaim.METHOD_DOMAIN, claim.domain, event.createdAt, event.id)
            return
        }
        VerifierAttestation.parse(attestation)?.let { verified ->
            // A verifier attestation is only worth the signer: an unpinned
            // pubkey saying somebody owns a park is a stranger with an opinion.
            if (!SkativeVerifiers.isPinned(event.pubkey)) return
            if (!isSafeSpotId(verified.spotId)) return
            recordOwner(verified.spotId, verified.ownerPubkey, VerifierAttestation.TYPE, null, event.createdAt, event.id)
        }
    }

    /**
     * Takes an owner off a spot, on their own word or a pinned verifier's.
     *
     * Only the pubkey that *is* the owner may revoke a domain claim, and only
     * a pinned verifier may revoke the attestation they issued -- otherwise a
     * revocation would be a way to unseat somebody else's ownership by
     * publishing one event.
     *
     * **And only a revocation newer than the claim it answers (§12.)** NIP-VA
     * revokes by replacement, so the two are versions of one addressable
     * record and the newest wins in whichever direction it points -- the rule
     * `CoachesRepository.ingest` holds a coach attestation to and
     * `EventsRepository.ingestCancellation` holds a cancellation to. Without
     * it, an owner who gave a park up in January and re-verified in March lost
     * it again the next time any relay replayed the January event, and with it
     * their record's place in the merge, the trust their venue lends coach
     * attestations, and their §18i cancellations -- until the March claim
     * happened to be re-delivered *and* the well-known fetch succeeded again.
     */
    private suspend fun revokeOwnership(attestation: NipVa.Attestation, author: String, createdAt: Long, eventId: String?) {
        val spotId = attestation.tagValue("spot")?.takeIf { isSafeSpotId(it) } ?: return
        val owner = OwnershipDomains.revokedOwner(
            type = attestation.tagValue("type"),
            subject = attestation.subject,
            author = author,
            authorIsPinnedVerifier = SkativeVerifiers.isPinned(author),
        ) ?: return
        val type = attestation.tagValue("type") ?: return
        ingestLock.withLock {
            val existing = db.spotOwnerDao().owner(spotId, owner.lowercase())
            if (existing != null && createdAt < existing.claimedAt) return@withLock
            // Remembered, so the claim it answers cannot come back on the
            // next relay that replays it (see [recordOwner]).
            tombstones.record(Tombstones.spotOwner(spotId, owner) + "|$type", createdAt, eventId)
            db.spotOwnerDao().delete(spotId, owner.lowercase())
            applyWinner(spotId)
        }
    }

    /**
     * Writes a verified owner and lets the merge pick their record up.
     *
     * [claimedAt] is the claim's own `created_at` in seconds, which is what a
     * later revocation is weighed against. The rider's own fresh claim passes
     * this device's clock, which is the only answer there is at the moment it
     * is made and is what will be on the event when it goes out.
     *
     * Weighed like every other addressable write: a claim older than the one
     * held is not news, and a claim no newer than its own revocation stays
     * revoked. Without that, a relay that missed an owner giving a park up
     * re-delivered the old claim and seated them again.
     */
    suspend fun recordOwner(
        spotId: String,
        pubkey: String,
        method: String,
        domain: String?,
        claimedAt: Long = now() / 1000,
        eventId: String? = null,
    ) {
        val type = if (method == OwnershipClaim.METHOD_DOMAIN) OwnershipClaim.TYPE else method
        ingestLock.withLock {
            if (!tombstones.stands(Tombstones.spotOwner(spotId, pubkey) + "|$type", claimedAt, eventId)) return@withLock
            val existing = db.spotOwnerDao().owner(spotId, pubkey.lowercase())
            if (existing != null && existing.claimedAt > claimedAt) return@withLock
            db.spotOwnerDao().upsert(
                SpotOwnerEntity(
                    spotId = spotId,
                    pubkey = pubkey.lowercase(),
                    method = method,
                    domain = domain,
                    verifiedAt = now(),
                    claimedAt = claimedAt,
                ),
            )
            applyWinner(spotId)
        }
    }

    /**
     * Writes the winning record into the `spots` row.
     *
     * The rider's own edited row is the one exception: if the merge picks
     * somebody else's record over it, the row is left alone. That can only
     * happen when the rider has an edit that has not been published yet, and
     * silently replacing it with a stranger's copy is the one outcome that
     * loses work.
     */
    private suspend fun applyWinner(spotId: String) {
        val resolution = resolve(spotId)
        val winner = resolution.winner ?: return
        val existing = db.spotDao().byId(spotId)
        // The rider's own unpublished edit is protected from strangers, but not
        // from the verified owner: the park saying what its prices are beats a
        // note the rider made last summer, and an owner who is wrong can be
        // flagged like anybody else.
        if (existing?.editedLocally == true &&
            winner.tier != SpotAuthorTier.SELF &&
            winner.tier != SpotAuthorTier.OWNER
        ) {
            return
        }
        db.spotDao().upsert(
            winner.spot.toEntity(
                seedVersion = existing?.seedVersion,
                editedLocally = existing?.editedLocally ?: false,
            ),
        )
    }

    private suspend fun resolve(spotId: String) = SpotMerge.resolve(
        records = db.spotRecordDao().forSpot(spotId).mapNotNull { it.toRecord() },
        self = signers.activePubkey.value.orEmpty(),
        friends = friends.friends().map { it.pubkey }.toSet(),
        verifiedOwners = db.spotOwnerDao().forSpot(spotId).map { it.pubkey }.toSet(),
    )

    // ---- seeding ---------------------------------------------------------

    /**
     * Loads the shipped seed files, once per install or upgrade.
     *
     * The parse is a megabyte of JSON, so it happens off the main thread and
     * only when the install stamp says the APK has changed under it -- or when
     * the table has no seeded rows at all, which covers a restore from a
     * backup made before spots existed.
     */
    suspend fun ensureSeeded(installStamp: Long, preferences: SpotPreferences) = withContext(Dispatchers.IO) {
        runCatching { migrateLegacySpotNames() }
        val loaded = preferences.seededInstall()
        if (loaded == installStamp && db.spotDao().count() > 0) return@withContext
        val seeds = SEED_FILES.mapNotNull { name ->
            runCatching {
                assets.open("catalogue/spots/$name").bufferedReader().use { it.readText() }
            }.getOrNull()?.let { SpotSeedLoader.parse(it) }
        }
        val version = seeds.mapNotNull { it.version }.maxOrNull()
        val existing = db.spotDao().seedState().map {
            SpotSeedPlan.Existing(
                id = it.id,
                seedVersion = it.seedVersion,
                editedLocally = it.editedLocally,
                hasRecord = it.hasRecord,
            )
        }
        val plan = SpotSeedPlan.upserts(SpotSeedLoader.merge(seeds), version, existing)
        plan.chunked(SEED_CHUNK).forEach { chunk ->
            db.spotDao().upsertAll(chunk.map { it.spot.toEntity(seedVersion = it.seedVersion) })
        }
        preferences.setSeededInstall(installStamp)
        // The repair half of the same rule. A row an earlier build's seed pass
        // already walked over is put back to whatever the merge says, so a
        // phone that has been through one of those upgrades is not left with
        // OpenStreetMap's copy of a park the owner has since corrected.
        runCatching {
            existing.filter { it.hasRecord }.forEach { row ->
                ingestLock.withLock { applyWinner(row.id) }
            }
        }
    }

    /**
     * Turns the free-text spot names of every session that predates §12 into
     * real spots.
     *
     * Before this, "the bank behind Tesco" was a string on the session. Those
     * sessions have to keep working -- a schema change does not get to lose
     * where somebody skated -- so each distinct name becomes the rider's own
     * street spot with no location, and the claims in that session point at it.
     */
    suspend fun migrateLegacySpotNames() {
        val sessions = db.sessionDao().withSpotName()
            .map { LegacySpotNames.Session(it.id, it.spotName, it.spotId) }
        if (sessions.none { it.spotId == null }) return
        val existing = db.spotDao().all().map { it.toDomain() }
        val fixes = LegacySpotNames.plan(sessions, existing) { UUID.randomUUID().toString() }
        db.withTransaction {
            fixes.forEach { fix ->
                fix.newSpot?.let { db.spotDao().upsert(it.toEntity()) }
                db.sessionDao().byId(fix.sessionId)?.let { session ->
                    db.sessionDao().upsert(session.copy(spotId = fix.spotId))
                }
                db.claimDao().forSession(fix.sessionId)
                    .filter { it.spotId == null }
                    .forEach { db.claimDao().setSpotId(it.id, fix.spotId) }
            }
        }
    }

    // ---- helpers ---------------------------------------------------------

    /**
     * A stored record back as a domain one.
     *
     * The JSON is read as an unsigned template rather than as a signed event,
     * because the same column holds both: a record off a relay carries a
     * signature and the rider's own, written the moment they tapped Save,
     * does not have one yet.
     */
    private fun SpotRecordEntity.toRecord(): SpotRecord? {
        val parsed = runCatching {
            UnsignedEvent.fromJson(Json.parseToJsonElement(eventJson).jsonObject)
        }.getOrNull()?.let { SkativeSpot.parse(it) } ?: return null
        return SpotRecord(
            spot = SpotWire.toSpot(parsed, authorPubkey, createdAt),
            author = authorPubkey,
            createdAt = createdAt,
            eventId = eventId,
        )
    }

    private fun SpotFlagEntity.toView() = SpotFlagView(
        id = id,
        spotId = spotId,
        reason = SpotFlagReason.fromTag(reason) ?: SpotFlagReason.OUTDATED,
        note = note,
        authorPubkey = authorPubkey,
        createdAt = createdAt,
        pending = eventId == null,
    )

    companion object {
        /**
         * The seed files the APK ships, in the order a duplicate id should be
         * resolved: later wins, so the hand-curated classics have the last
         * word over anything generated.
         *
         * `gb-shops-osm.json` (§12's shops) is generated separately from this
         * build and may not be in the APK yet. A file that is not there is not
         * an error -- every read here is a `runCatching` -- so naming it early
         * costs nothing and means the shops appear the moment the file lands.
         */
        val SEED_FILES: List<String> = listOf(
            "gb-osm.json",
            "gb-shops-osm.json",
            "builders-gb.json",
            // §17's brands. After the shops, because a shop's `carries` names
            // brand ids and the ids have to resolve to listings; before the
            // classics, which keep the last word over anything generated.
            "brands-gb.json",
            // §21a's coaches. After the parks, because a coach's `covers`
            // names spot ids and the ids have to resolve to listings for
            // "Coaching here" to have anything to draw.
            "coaches-gb.json",
            "classic-gb.json",
        )

        /** SQLite takes 999 bound arguments; a spot is twenty-odd columns. */
        private const val SEED_CHUNK = 200

        /** As many spots as one filter should be asked to carry. */
        private const val OWNERSHIP_SPOT_LIMIT = 200

        /**
         * How long the shared directory query stays open with nobody watching.
         *
         * Long enough to cover a rotation or a hop between the tab's segments,
         * short enough that a backgrounded app is not holding a Room observer
         * open for a table it is not showing.
         */
        private const val SHARE_STOP_MS = 5_000L

        private val SAFE_SPOT_ID = Regex("^[A-Za-z0-9_:.-]{1,96}$")

        /**
         * Whether a `d` tag off the wire is a plain spot id.
         *
         * A seeded id is `osm:way:123456` and a new one is a UUID, so colons
         * belong; a path separator, a dot segment or whitespace does not. The
         * id ends up as a database key and in a nav route, and the same rule
         * exists for claims for the same reason.
         */
        fun isSafeSpotId(id: String): Boolean =
            SAFE_SPOT_ID.matches(id) && !id.contains("..") && !id.contains('/')
    }
}


/**
 * Where the domain behind an ownership claim may come from (§12).
 *
 * §12 says the domain "must come from the seed or from a record older than the
 * claim, never from the claimant's own record". Read literally that is any
 * *other* pubkey's earlier record -- and two keys defeat it between them: key
 * A publishes a kind 30581 for somebody's park naming a domain A controls, and
 * a day later key B publishes an ownership claim against it. Neither is the
 * claimant of the other's record, so the `.well-known` file at A's domain
 * verifies B as the owner of a park neither has anything to do with.
 *
 * A stranger's record is not evidence about a domain. Anyone may publish a
 * 30581 for any spot id -- §12 says so in as many words -- which is exactly
 * what makes it useless as an authority. Two sources are evidence:
 *
 * - **the seed shipped in the APK**, which came from OpenStreetMap and is not
 *   anybody's to rewrite over the air; and
 * - **a record by somebody already verified as an owner of this spot**, which
 *   is what lets a real owner move their site to a new domain.
 *
 * Pure, because the two-key scenario is exactly the thing a test should be
 * able to state without a database.
 */
object OwnershipDomains {

    /** One kind 30581 as this rule needs it. */
    data class Record(val authorPubkey: String, val createdAt: Long, val website: String?)

    /**
     * Whose ownership row a revoked attestation removes, or null for one that
     * removes nothing.
     *
     * NIP-VA revokes by replacement -- the same author republishes with
     * `status` = `revoked` -- and the question is whose word that is. A
     * `type` = `ownership` self-attestation is the owner taking their own
     * claim back, so it can only unseat its own author. A `type` = `verifier`
     * revocation is a pinned verifier withdrawing what *they* vouched for, so
     * it names its subject. Anything else unseats nobody: a revocation that
     * could name a stranger would be a way to take a park off its owner by
     * publishing one event.
     */
    fun revokedOwner(
        type: String?,
        subject: String?,
        author: String,
        authorIsPinnedVerifier: Boolean,
    ): String? = when (type) {
        OwnershipClaim.TYPE -> author.takeIf { it.isNotBlank() }
        VerifierAttestation.TYPE -> subject?.takeIf { it.isNotBlank() && authorIsPinnedVerifier }
        else -> null
    }

    fun accepted(
        seedWebsite: String?,
        records: List<Record>,
        verifiedOwners: Set<String>,
        beforeCreatedAt: Long,
        claimant: String,
    ): String? {
        seedWebsite?.takeIf { it.isNotBlank() }?.let { return it }
        val owners = verifiedOwners.map { it.lowercase() }.toSet()
        return records
            .filter { it.createdAt < beforeCreatedAt }
            .filterNot { it.authorPubkey.equals(claimant, ignoreCase = true) }
            .filter { it.authorPubkey.lowercase() in owners }
            .sortedByDescending { it.createdAt }
            .firstNotNullOfOrNull { it.website?.takeIf { url -> url.isNotBlank() } }
    }
}
