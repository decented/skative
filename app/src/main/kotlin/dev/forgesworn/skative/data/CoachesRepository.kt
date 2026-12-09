package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.CoachAttestation
import dev.forgesworn.skative.core.CoachAttestationTypes
import dev.forgesworn.skative.data.db.CoachAttestationEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.CoachAttestations
import dev.forgesworn.skative.protocol.CoachDbs
import dev.forgesworn.skative.protocol.CoachQualification
import dev.forgesworn.skative.protocol.CoachedBy
import dev.forgesworn.skative.protocol.CoachesAt
import dev.forgesworn.skative.protocol.NipVa
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Replaceable
import dev.forgesworn.skative.social.Publisher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What has been said about coaches, kept and handed on (decisions-v0.2 §21d).
 *
 * This file **stores and publishes**. It decides nothing about whether an
 * attestation counts: that is `CoachTrust`'s, at read time, against the
 * ownership table and the pinned verifier list, both of which change under a
 * stored record's feet. The one exception is on the way *out* --
 * [attestCoachesAt] refuses to queue a venue attestation from somebody who is
 * not a verified owner, because putting one on a relay that no other device
 * would believe is a way of lying to the rider who pressed the button.
 *
 * A revocation (§21d: "all revocable") arrives as the same `d` republished
 * with `status` = `revoked`, and takes the row out. That is why nothing in
 * this app reads a kind 5 for an attestation, and why `tools/verify` withdraws
 * by re-publishing.
 */
class CoachesRepository(
    private val db: SkativeDatabase,
    private val publisher: Publisher,
    private val signers: SignerProvider,
    private val spots: SpotsRepository,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val tombstones = Tombstones(db, now)

    /** Everything this device holds, as the domain shape `CoachTrust` reads. */
    fun observeAttestations(): Flow<List<CoachAttestation>> =
        db.coachAttestationDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    suspend fun attestations(): List<CoachAttestation> = db.coachAttestationDao().all().map { it.toDomain() }

    /** The coaches this device has heard anything about, for the subscription's `#p`. */
    suspend fun knownCoachPubkeys(): List<String> = db.coachAttestationDao().coachPubkeys()

    /**
     * Files one kind 31000, whichever of §21d's four types it is.
     *
     * Quiet about everything it does not recognise: this is fed straight off a
     * relay subscription, and a stranger's malformed record must cost nothing.
     * A record that *is* one of the four is stored whether or not this device
     * will ever display it -- see [CoachAttestationEntity].
     */
    suspend fun ingest(event: NostrEvent) {
        if (event.kind != NipVa.KIND) return
        val attestation = NipVa.parse(event) ?: return
        val type = CoachAttestations.typeOf(attestation) ?: return
        val issuer = event.pubkey.lowercase()

        val parsed: Triple<String, String, Boolean>? = when (type) {
            CoachAttestationTypes.COACHES_AT ->
                CoachesAt.parse(attestation, issuer)?.let { Triple(it.coachPubkey, it.spotId, it.revoked) }

            CoachAttestationTypes.COACHED_BY ->
                CoachedBy.parse(attestation, issuer)?.let { Triple(it.coachPubkey, it.spotId, it.revoked) }

            CoachAttestationTypes.QUALIFIED ->
                CoachQualification.parse(attestation, issuer)?.let { Triple(it.coachPubkey, "", it.revoked) }

            CoachAttestationTypes.DBS ->
                CoachDbs.parse(attestation, issuer)?.let { Triple(it.coachPubkey, "", it.revoked) }

            else -> null
        }
        val (coach, spot, revoked) = parsed ?: return
        val slot = slotOf(issuer, type, coach, spot)
        // Addressable: the newest wins, in whichever direction it points. A
        // relay that replays an old revocation after a coach has been
        // re-issued must not undo the re-issue -- the same rule
        // `EventsRepository.ingestCancellation` holds a `status` = `revoked`
        // event to.
        //
        // And a revocation leaves a tombstone: deleting the row alone left
        // nothing to weigh the next copy against, so a relay that missed the
        // revocation re-delivered the older event and "DBS checked" came back.
        val existing = db.coachAttestationDao().all().firstOrNull { it.slot == slot }
        if (revoked) {
            if (existing == null || Replaceable.mayReplace(event.createdAt, event.id, existing.createdAt, existing.eventId)) {
                db.coachAttestationDao().deleteSlot(slot)
                tombstones.record(Tombstones.coach(slot), event.createdAt, event.id)
            }
            return
        }
        if (!tombstones.stands(Tombstones.coach(slot), event.createdAt, event.id)) return
        if (existing != null && !Replaceable.mayReplace(event.createdAt, event.id, existing.createdAt, existing.eventId)) return
        db.coachAttestationDao().upsert(
            CoachAttestationEntity(
                slot = slot,
                eventId = event.id,
                issuerPubkey = issuer,
                type = type,
                coachPubkey = coach,
                spotId = spot,
                createdAt = event.createdAt,
                tagsJson = encodeTags(event.tags),
                content = event.content,
            ),
        )
        trim()
    }

    /**
     * A venue's verified owner saying a coach works there (§21d).
     *
     * Refused outright when the rider is not a verified owner of that spot.
     * The refusal is not security -- a determined person can sign whatever
     * they like with their own key, and every reader checks the signer anyway
     * -- it is honesty: the button is only offered to an owner, and a path
     * that queued one regardless would put a record on a relay that this app
     * itself would then decline to display.
     */
    suspend fun attestCoachesAt(coachPubkey: String, spotId: String, note: String = "") {
        val me = signers.activePubkey.value.orEmpty().lowercase()
        require(me.isNotBlank()) { "sign in before vouching for a coach" }
        val owners = spots.owners(spotId).map { it.pubkey.lowercase() }
        require(owners.any { it == me }) { "only a verified owner of this spot can say who coaches here" }
        val record = CoachesAt(coachPubkey = coachPubkey.lowercase(), spotId = spotId, note = note.trim())
        writeLocally(record.toTags(), CoachAttestationTypes.COACHES_AT, me, coachPubkey, spotId, note)
        publisher.publishCoachAttestation(
            type = CoachAttestations.TYPE_COACHES_AT,
            coachPubkey = coachPubkey,
            spotId = spotId,
            note = note.trim(),
            authorPubkey = me,
        )
    }

    /**
     * A rider saying a coach coached them, at a spot (§21d).
     *
     * Anybody may say this about anybody -- it is the rider's own word, and it
     * is displayed as a count and not as a certificate. What stops it being
     * worth forging is that a coach cannot say it about themselves
     * (`CoachTrust` drops a self-issued one) and that one rider counts once.
     */
    suspend fun attestCoachedBy(coachPubkey: String, spotId: String, note: String = "") {
        val me = signers.requirePubkey().lowercase()
        require(!me.equals(coachPubkey, ignoreCase = true)) { "a coach cannot say they coached themselves" }
        val record = CoachedBy(coachPubkey = coachPubkey.lowercase(), spotId = spotId, note = note.trim())
        writeLocally(record.toTags(), CoachAttestationTypes.COACHED_BY, me, coachPubkey, spotId, note)
        publisher.publishCoachAttestation(
            type = CoachAttestations.TYPE_COACHED_BY,
            coachPubkey = coachPubkey,
            spotId = spotId,
            note = note.trim(),
            authorPubkey = me,
        )
    }

    /**
     * Whether the rider has already said this coach coached them here, so a
     * screen offers the action once rather than every time.
     */
    suspend fun hasSaidCoachedMe(coachPubkey: String, spotId: String): Boolean {
        val me = signers.activePubkey.value.orEmpty().lowercase()
        if (me.isBlank()) return false
        val slot = slotOf(me, CoachAttestationTypes.COACHED_BY, coachPubkey.lowercase(), spotId)
        return db.coachAttestationDao().all().any { it.slot == slot }
    }

    /**
     * The row written before the relay is asked, so the screen changes under
     * the rider's thumb rather than a second later.
     *
     * The event id is null until the outbox job has actually sent it, which is
     * the same shape every other optimistic write in this app has.
     */
    private suspend fun writeLocally(
        tags: List<List<String>>,
        type: String,
        issuer: String,
        coachPubkey: String,
        spotId: String,
        note: String,
    ) {
        db.coachAttestationDao().upsert(
            CoachAttestationEntity(
                slot = slotOf(issuer, type, coachPubkey.lowercase(), spotId),
                eventId = null,
                issuerPubkey = issuer,
                type = type,
                coachPubkey = coachPubkey.lowercase(),
                spotId = spotId,
                createdAt = now() / 1000,
                tagsJson = encodeTags(tags),
                content = note.trim(),
            ),
        )
    }

    private suspend fun trim() {
        val beyond = db.coachAttestationDao().slotsBeyond(MAX_ROWS)
        if (beyond.isNotEmpty()) db.coachAttestationDao().deleteSlots(beyond)
    }

    private fun encodeTags(tags: List<List<String>>): String =
        JsonArray(tags.map { tag -> JsonArray(tag.map { JsonPrimitive(it) }) }).toString()

    private fun decodeTags(text: String): List<List<String>> = try {
        (json.parseToJsonElement(text) as? JsonArray)
            ?.mapNotNull { tag -> (tag as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
            .orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * The row as `CoachTrust` reads it.
     *
     * The type-specific fields are re-parsed from the stored tags rather than
     * kept as columns: they differ per type, they are only ever read together
     * with the rest of the record, and a column that is null for three types
     * out of four is a column that invites a query nobody should write.
     */
    private fun CoachAttestationEntity.toDomain(): CoachAttestation {
        val tags = decodeTags(tagsJson)
        val parsed = NipVa.parse(NipVa.KIND, issuerPubkey, createdAt, tags, content)
        val qualification = if (type == CoachAttestationTypes.QUALIFIED) {
            CoachQualification.parse(parsed, issuerPubkey)
        } else {
            null
        }
        val dbs = if (type == CoachAttestationTypes.DBS) CoachDbs.parse(parsed, issuerPubkey) else null
        return CoachAttestation(
            type = type,
            coachPubkey = coachPubkey,
            issuerPubkey = issuerPubkey,
            spotId = spotId.takeIf { it.isNotBlank() },
            body = qualification?.body,
            level = qualification?.level,
            expiration = qualification?.expiration,
            date = dbs?.date,
            createdAt = createdAt,
        )
    }

    companion object {
        /** `<issuer>|<type>|<coach>|<spot>`: one live word per issuer, type, coach and place. */
        fun slotOf(issuer: String, type: String, coachPubkey: String, spotId: String): String =
            "${issuer.lowercase()}|$type|${coachPubkey.lowercase()}|$spotId"

        /**
         * As many rows as a device should hold.
         *
         * Attestations arrive for the coaches this device asked about, so the
         * table is naturally small -- but a relay is a stranger, and an
         * unbounded table filled by one is a table somebody else decides the
         * size of.
         */
        const val MAX_ROWS: Int = 2_000
    }
}
