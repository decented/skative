package dev.forgesworn.skative.data

import dev.forgesworn.skative.data.db.BrandWellKnownEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SponsorAttestationEntity
import dev.forgesworn.skative.data.db.SponsorRequestEntity
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SponsorAttestation
import dev.forgesworn.skative.protocol.SponsorRequest
import dev.forgesworn.skative.protocol.SponsorshipResolver
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.WellKnownSponsored
import dev.forgesworn.skative.protocol.normaliseHex
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** One "rides for" as a screen shows it: the brand, and how sure we are. */
data class SponsorshipView(
    val riderPubkey: String,
    val brandId: String,
    val level: String? = null,
    val since: String? = null,
    /** ATTESTATION or WELL_KNOWN. */
    val proof: String,
)

/**
 * "Rides for", as this device holds it (decisions-v0.2 §17).
 *
 * The evidence is two things and neither of them is the rider: kind 31000
 * attestations signed by a brand's **verified owner**, and the `sponsored`
 * array of a brand's own `/.well-known/skative.json`. What is stored is what
 * [SponsorshipResolver] made of them, cached in `sponsorships` for the same
 * reason the badge is cached in `supporters`: a feed of forty author lines
 * must not re-run the rule forty times per scroll.
 *
 * The one thing this class is careful never to become is a second opinion. It
 * holds the attestations, hands them to the resolver, and writes the answer.
 * A rider's own `dev.skative:rides-for` is not an input to the resolver at
 * all -- it cannot contribute to the answer, so it is never given the chance
 * to -- and this file has no path that would let it.
 *
 * The attestations are held in memory *and* on disk, and the second half of
 * that is the correction to an earlier design that kept only the first.
 *
 * The resolved rows are durable, so when the attestations behind them were
 * only a relay subscription that refilled on each launch, a device came back
 * from a cold start displaying sponsorships it no longer held the proof of --
 * and one that had expired, or that a brand had revoked while the phone was
 * off, stayed on the screen until some unrelated event happened to touch that
 * rider. Now [load] reads the evidence back before anything is displayed and
 * re-runs the rule over it, so the answer on screen is never older than the
 * evidence this device can actually show for it.
 */
class SponsorshipRepository(
    private val db: SkativeDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val lock = Mutex()

    /** The newest attestation in each `issuer|brand|rider` slot, and the event it came from. */
    private val attestations = LinkedHashMap<String, Held>()

    private data class Held(
        val attestation: SponsorAttestation,
        val eventId: String?,
        val createdAt: Long,
    )

    // ---- reading ---------------------------------------------------------

    /** Every sponsorship this device holds, keyed by lower-case rider pubkey. */
    fun observeAll(): Flow<Map<String, List<SponsorshipView>>> =
        db.sponsorshipDao().observeAll().map { rows ->
            rows.map { it.toView() }.groupBy { it.riderPubkey }
        }

    fun observeForRider(pubkey: String): Flow<List<SponsorshipView>> =
        db.sponsorshipDao().observeForRider(pubkey.lowercase()).map { rows -> rows.map { it.toView() } }

    /** A brand's team: everybody a proof says rides for it (§17's "Team"). */
    fun observeTeam(brandId: String): Flow<List<SponsorshipView>> =
        db.sponsorshipDao().observeForBrand(brandId).map { rows -> rows.map { it.toView() } }

    /**
     * The spot ids a brand's own domain names as stockists (§17's `stockists`).
     *
     * Read out of the cached document rather than stored as a column of its
     * own: the file is the brand's word in one piece, and a second copy of
     * one of its arrays would be a second thing to keep in step.
     */
    fun observeVerifiedStockists(brandId: String): Flow<List<String>> =
        db.brandWellKnownDao().observeAll().map { rows ->
            rows.firstOrNull { it.brandId.equals(brandId, ignoreCase = true) }
                ?.let { WellKnownSponsored.parse(it.json).stockists }
                .orEmpty()
        }

    /** The requests a brand's verified owner has received (§17). */
    fun observeRequests(brandId: String): Flow<List<SponsorRequestEntity>> =
        db.sponsorRequestDao().observeForBrand(brandId)

    /** Which brands have a document old enough to read again, given the brands worth asking about. */
    suspend fun brandsToRefetch(brandIds: Collection<String>): List<String> {
        val cached = db.brandWellKnownDao().all().associateBy { it.brandId.lowercase() }
        val at = now()
        return brandIds.distinct().filter { Sponsorships.needsRefetch(cached[it.lowercase()]?.fetchedAt, at) }
    }

    // ---- the wire --------------------------------------------------------

    /**
     * One kind 31000 off a relay.
     *
     * Untrusted in the ordinary way: it is parsed, kept in the slot its
     * *signer* owns, and then handed to the resolver, which is the only thing
     * that decides whether the signer is the brand's verified owner. A
     * revocation lands on the same slot -- same issuer, same brand, same rider
     * -- and so replaces what it revokes rather than sitting beside it.
     */
    suspend fun ingestAttestation(event: NostrEvent) {
        val attestation = SponsorAttestation.parse(event) ?: return
        val rider = attestation.riderPubkey
        val slot = Sponsorships.slotOf(attestation, event.pubkey)
        val accepted = lock.withLock {
            val existing = attestations[slot]
            if (!Sponsorships.replaces(existing?.createdAt, event.createdAt)) {
                false
            } else {
                attestations[slot] = Held(attestation, event.id, event.createdAt)
                true
            }
        }
        if (!accepted) return
        // Written down as well as held: see the class note. A failure here is
        // survivable -- this launch still resolves -- so it must not cost the
        // rider the badge the event just proved.
        runCatching { store(slot, attestation, event.id, event.createdAt, event.tags, event.content) }
        resolve(rider)
    }

    /**
     * Reads the evidence back from disk and re-runs §17's rule over all of it.
     *
     * Called once, before anything is displayed. Two things happen and both
     * matter: a sponsorship whose attestation is still on disk survives an
     * offline launch, and a sponsorship whose attestation has expired -- or
     * that was revoked by a replacement this device stored last time -- is
     * taken off the screen at the top of the launch rather than whenever a
     * relay next mentions that rider.
     *
     * Rows the evidence no longer supports go in the same pass: [resolveAll]
     * rewrites every rider this device holds a row about, and a rider with no
     * surviving proof resolves to no rows.
     */
    suspend fun load() {
        val stored = runCatching { db.sponsorAttestationDao().all() }.getOrNull().orEmpty()
        val held = stored.mapNotNull { row ->
            val tags = runCatching { json.decodeFromString(TAGS, row.tagsJson) }.getOrNull() ?: return@mapNotNull null
            val attestation = SponsorAttestation.parseTags(tags, row.content, row.issuerPubkey)
                ?: return@mapNotNull null
            row.slot to Held(attestation, row.eventId, row.createdAt)
        }
        lock.withLock {
            held.forEach { (slot, entry) ->
                val existing = attestations[slot]
                if (Sponsorships.replaces(existing?.createdAt, entry.createdAt)) attestations[slot] = entry
            }
        }
        resolveAll()
    }

    private suspend fun store(
        slot: String,
        attestation: SponsorAttestation,
        eventId: String?,
        createdAt: Long,
        tags: List<List<String>>,
        content: String,
    ) {
        val dao = db.sponsorAttestationDao()
        dao.upsert(
            SponsorAttestationEntity(
                slot = slot,
                eventId = eventId,
                issuerPubkey = attestation.issuerPubkey.orEmpty(),
                riderPubkey = attestation.riderPubkey,
                brandId = attestation.brandId,
                createdAt = createdAt,
                tagsJson = json.encodeToString(TAGS, tags),
                content = content,
            ),
        )
        pruneAttestations()
    }

    /**
     * A relay decides how many attestations arrive; this device decides how
     * many it keeps.
     *
     * Chunked because the slots come off a relay. SQLite binds one host
     * variable per element of an `IN` list and refuses past its limit, so an
     * unbounded `DELETE ... IN` is one that throws exactly when the table has
     * finally grown enough to need it -- which is to say, only on the device
     * of whoever a stranger decided to flood.
     *
     * [keep] is a parameter so the loop can be exercised without writing
     * [MAX_HELD] rows to prove it.
     */
    internal suspend fun pruneAttestations(keep: Int = MAX_HELD) {
        val dao = db.sponsorAttestationDao()
        dao.slotsBeyond(keep).chunked(DELETE_CHUNK).forEach { dao.deleteSlots(it) }
    }

    /**
     * A brand's `/.well-known/skative.json`, as fetched.
     *
     * Stored verbatim so a later build can read a field this one ignores, and
     * stamped even when the document is empty: a brand whose file has gone
     * gives an empty document, and *that* is what has to be believed today
     * rather than yesterday's copy.
     *
     * Everybody the old document mentioned is re-resolved alongside everybody
     * the new one does, or a rider dropped from the file would keep their
     * badge until something else happened to touch them.
     */
    suspend fun cacheWellKnown(brandId: String, json: String?) {
        val previous = db.brandWellKnownDao().byId(brandId)
        val before = previous?.let { WellKnownSponsored.parse(it.json).sponsored.map { rider -> rider.pubkey } }.orEmpty()
        val document = WellKnownSponsored.parse(json)
        db.brandWellKnownDao().upsert(
            BrandWellKnownEntity(brandId = brandId, fetchedAt = now(), json = json.orEmpty()),
        )
        val affected = (before + document.sponsored.map { it.pubkey } + db.sponsorshipDao().all()
            .filter { it.brandId.equals(brandId, ignoreCase = true) }
            .map { it.riderPubkey })
            .distinct()
        val evidence = readEvidence()
        affected.forEach { resolve(it, evidence) }
    }

    /**
     * One kind 30586 rumor, unwrapped: a rider asking to ride for a brand.
     *
     * Written only when this device's rider is the brand's **verified owner**.
     * A gift wrap can be addressed to anybody, so without that check the list
     * would be a stranger's inbox rather than a brand's, and the ownership is
     * checked here rather than when the list is drawn so nothing unowned is
     * ever stored at all.
     */
    suspend fun ingestRequest(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val request = SponsorRequest.parse(rumor) ?: return false
        if (!request.brandOwnerPubkey.equals(me, ignoreCase = true)) return false
        val owners = db.spotOwnerDao().forSpot(request.brandId).map { it.pubkey.lowercase() }
        if (me.lowercase() !in owners) return false
        db.sponsorRequestDao().insert(
            SponsorRequestEntity(
                id = rumor.id(sender),
                brandId = request.brandId,
                riderPubkey = sender.normaliseHex(),
                note = request.note,
                // The rumor's own clock: NIP-59 backdates the seal and the
                // wrap but never the rumor, so it is the only honest one here.
                createdAt = rumor.createdAt,
                state = STATE_PENDING,
                receivedAt = now(),
            ),
        )
        return true
    }

    suspend fun setRequestState(id: String, state: String) = db.sponsorRequestDao().setState(id, state)

    suspend fun request(id: String): SponsorRequestEntity? = db.sponsorRequestDao().byId(id)

    // ---- resolving -------------------------------------------------------

    /**
     * Re-runs §17's rule for one rider and writes what it says.
     *
     * The whole answer for that rider is written at once -- their old rows go
     * and the new ones land in one transaction -- because a resolve is a
     * complete statement. Anything less and a revoked sponsorship would
     * survive as a row nothing ever came back to delete.
     */
    suspend fun resolve(riderPubkey: String) = resolve(riderPubkey, readEvidence())

    /**
     * The two whole-table reads §17's rule needs, read once (§17).
     *
     * Every brand's `/.well-known` document and every verified owner is the
     * same answer for every rider in a batch, and re-reading and re-parsing
     * both for each one turned a well-known fetch into a table scan per rider
     * it mentions -- on the main-ish path a relay message arrives on.
     */
    private data class Evidence(
        val documents: Map<String, WellKnownSponsored>,
        val owners: Map<String, String>,
    )

    private suspend fun readEvidence(): Evidence = Evidence(
        documents = db.brandWellKnownDao().all().associate { it.brandId to WellKnownSponsored.parse(it.json) },
        owners = db.spotOwnerDao().allOwners().associate { it.spotId to it.pubkey },
    )

    private suspend fun resolve(riderPubkey: String, evidence: Evidence) {
        val rider = riderPubkey.trim().takeIf { it.isNotEmpty() } ?: return
        val held = lock.withLock { attestations.values.toList() }
        val mine = held.filter { it.attestation.riderPubkey.equals(rider, ignoreCase = true) }
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider,
            attestations = mine.map { it.attestation },
            wellKnownByBrand = evidence.documents,
            verifiedOwners = evidence.owners,
            now = now() / 1000,
        )
        val proofEventIds = mine.mapNotNull { held -> held.eventId?.let { held.attestation.brandId to it } }.toMap()
        val rows = Sponsorships.rows(rider, resolved, proofEventIds, now())
        db.withTransaction {
            db.sponsorshipDao().deleteForRider(rider.normaliseHex())
            if (rows.isNotEmpty()) db.sponsorshipDao().upsertAll(rows)
        }
    }

    /** Re-runs the rule for everybody this device holds an attestation or a row about. */
    suspend fun resolveAll() {
        val riders = (
            lock.withLock { attestations.values.map { it.attestation.riderPubkey } } +
                db.sponsorshipDao().all().map { it.riderPubkey }
            ).distinct()
        val evidence = readEvidence()
        riders.forEach { resolve(it, evidence) }
    }

    private fun dev.forgesworn.skative.data.db.SponsorshipEntity.toView() = SponsorshipView(
        riderPubkey = riderPubkey,
        brandId = brandId,
        level = level,
        since = since,
        proof = proof,
    )

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val TAGS = ListSerializer(ListSerializer(String.serializer()))

        /** As many slots as one `DELETE ... IN` may name; see [store]. */
        private const val DELETE_CHUNK = 400

        /** How many attestations this device is willing to hold on a relay's say-so. */
        const val MAX_HELD: Int = 2_000

        /** Aliases of [Sponsorships]'s, so a call site reads naturally and there is one spelling. */
        const val STATE_PENDING: String = Sponsorships.STATE_PENDING
        const val STATE_APPROVED: String = Sponsorships.STATE_APPROVED
        const val STATE_IGNORED: String = Sponsorships.STATE_IGNORED
    }
}
