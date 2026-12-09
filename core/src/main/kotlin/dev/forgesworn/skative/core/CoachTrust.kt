package dev.forgesworn.skative.core

/**
 * The four §21d types, as this module names them.
 *
 * Repeated here rather than imported, exactly as [EventCancellation] repeats
 * the shape of its wire form: `core` is a pure JVM module with no dependency
 * on `protocol`, and the wire types live there. `dev.forgesworn.skative.
 * protocol.CoachAttestations` is the other half, and a test in `app` holds the
 * two to each other.
 */
object CoachAttestationTypes {
    const val COACHES_AT: String = "dev.skative:coaches-at"
    const val COACHED_BY: String = "dev.skative:coached-by"
    const val QUALIFIED: String = "dev.skative:qualified"
    const val DBS: String = "dev.skative:dbs"
}

/**
 * One thing somebody has said about a coach (decisions-v0.2 §21d), flattened.
 *
 * Four wire types, one domain shape, because everything downstream asks the
 * same three questions of all four: what is it, who is it about, and **who
 * signed it**. The last is not optional and is never a tag -- it is the
 * event's own pubkey, and it is the entire difference between a certificate
 * and a stranger's opinion.
 */
data class CoachAttestation(
    /** One of [CoachAttestationTypes]. */
    val type: String,
    /** Who it is about, lower-case hex. */
    val coachPubkey: String,
    /** Who signed it, lower-case hex. */
    val issuerPubkey: String,
    /** Where, for the two types that name a place. */
    val spotId: String? = null,
    /** The awarding body, for a qualification. */
    val body: String? = null,
    val level: String? = null,
    /** NIP-40 expiry in unix seconds, for a qualification that lapses. */
    val expiration: Long? = null,
    /** The DBS certificate's date, `YYYY-MM-DD`. */
    val date: String? = null,
    /** Seconds since the epoch, as the attestation was published. */
    val createdAt: Long = 0,
)

/**
 * What a coach's listing is allowed to say, and on whose word (§21d).
 *
 * Every rule here is a rule about the **signer**, decided at read time and
 * never stored on the record -- the same shape as [EventCancellations] and
 * [SpotEvent.official], and for the same reason: a venue that verifies
 * tomorrow retro-vouches for the coach it attested last week, and a venue that
 * loses its claim stops vouching for anybody, without a single event being
 * republished.
 *
 * The three sentences a listing may print, and what each needs:
 *
 * - **"Coaches at Asylum · attested by the venue"** -- a `coaches-at` whose
 *   issuer is a verified owner of Asylum. An issuer who is not gets nothing;
 *   not a weaker sentence, nothing, because "somebody says this coach works
 *   here" is what the coach's own listing already says;
 * - **"Coached 14 riders here"** -- a count of distinct riders, never a list.
 *   Names are for friends, and [coachedRiders] is what a screen asks for them;
 * - **"Qualified: Skateboard GB Level 2"** and **"DBS checked 15 Jan 2026"**
 *   -- only from a pinned verifier ([isPinnedVerifier]), only while unrevoked
 *   and unexpired. §21d: never self-declared. That is enforced here by the
 *   plainest means available -- a coach's own attestation about themselves is
 *   dropped by the same test that drops a stranger's.
 */
object CoachTrust {

    /**
     * The spots [coachPubkey] is attested at by a **verified owner** of each.
     *
     * [ownersBySpot] maps a spot id to the pubkeys verified as owning it, the
     * same map [EventCancellations] takes. A revoked attestation never reaches
     * here -- the store drops it -- but an attestation from somebody who is no
     * longer an owner does, and is refused now rather than when it arrived.
     */
    fun venuesAttesting(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        ownersBySpot: Map<String, List<String>>,
    ): List<String> {
        val coach = coachPubkey.trim().lowercase()
        if (coach.isEmpty()) return emptyList()
        return attestations
            .filter { it.type == CoachAttestationTypes.COACHES_AT }
            .filter { it.coachPubkey.equals(coach, ignoreCase = true) }
            .filter { attestation ->
                val spot = attestation.spotId ?: return@filter false
                ownersBySpot[spot].orEmpty().any { it.equals(attestation.issuerPubkey, ignoreCase = true) }
            }
            .mapNotNull { it.spotId }
            .distinct()
    }

    /** The coaches a verified owner of [spotId] has attested work there (§21d, "Coaching here"). */
    fun coachesAttestedAt(
        spotId: String,
        attestations: List<CoachAttestation>,
        ownersBySpot: Map<String, List<String>>,
    ): List<String> {
        val wanted = spotId.trim()
        if (wanted.isEmpty()) return emptyList()
        val owners = ownersBySpot[wanted].orEmpty()
        if (owners.isEmpty()) return emptyList()
        return attestations
            .filter { it.type == CoachAttestationTypes.COACHES_AT }
            .filter { it.spotId.equals(wanted, ignoreCase = true) }
            .filter { attestation -> owners.any { it.equals(attestation.issuerPubkey, ignoreCase = true) } }
            .map { it.coachPubkey.lowercase() }
            .distinct()
    }

    /**
     * How many riders say [coachPubkey] coached them, optionally at one spot.
     *
     * Distinct **riders**, not attestations: the `d` tag already gives one
     * live statement per rider, coach and place, but a rider who was coached
     * at three parks would otherwise be counted three times under a sentence
     * that says "riders".
     */
    fun coachedRiderCount(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        spotId: String? = null,
    ): Int = coachedRiderKeys(coachPubkey, attestations, spotId).size

    /**
     * The riders themselves, for a caller that may name them.
     *
     * §21d: "names only to friends". This returns the keys; deciding who may
     * see a name is the screen's, because only it knows the rider's friends --
     * and a function here that took a friend list would be a function somebody
     * could call with an empty one and get a list of strangers' keys out of.
     * They are keys either way; nothing here turns one into a name.
     */
    fun coachedRiders(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        spotId: String? = null,
    ): List<String> = coachedRiderKeys(coachPubkey, attestations, spotId).sorted()

    private fun coachedRiderKeys(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        spotId: String?,
    ): Set<String> {
        val coach = coachPubkey.trim()
        if (coach.isEmpty()) return emptySet()
        val wanted = spotId?.trim()?.takeIf { it.isNotEmpty() }
        return attestations
            .filter { it.type == CoachAttestationTypes.COACHED_BY }
            .filter { it.coachPubkey.equals(coach, ignoreCase = true) }
            .filter { wanted == null || it.spotId.equals(wanted, ignoreCase = true) }
            // A coach cannot say a rider was coached by them, whatever the
            // rider's key says: the statement is the rider's to make.
            .filterNot { it.issuerPubkey.equals(coach, ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.issuerPubkey.lowercase() }
    }

    /**
     * The award a listing may print, or null (§21d).
     *
     * Three conditions, and losing any one of them means printing nothing
     * rather than something weaker: the signer is a pinned verifier, the
     * award has not lapsed, and there is one at all. Newest wins where a
     * verifier has re-issued, and where two pinned verifiers disagree, because
     * the last thing checked is the current answer.
     */
    fun qualification(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        isPinnedVerifier: (String) -> Boolean,
        nowSeconds: Long,
    ): CoachAttestation? = attestations
        .filter { it.type == CoachAttestationTypes.QUALIFIED }
        .filter { it.coachPubkey.equals(coachPubkey.trim(), ignoreCase = true) }
        .filter { isPinnedVerifier(it.issuerPubkey) }
        .filter { it.expiration == null || it.expiration > nowSeconds }
        .maxByOrNull { it.createdAt }

    /** The DBS a listing may print, or null. Date only, and only from a pinned verifier (§21d). */
    fun dbs(
        coachPubkey: String,
        attestations: List<CoachAttestation>,
        isPinnedVerifier: (String) -> Boolean,
    ): CoachAttestation? = attestations
        .filter { it.type == CoachAttestationTypes.DBS }
        .filter { it.coachPubkey.equals(coachPubkey.trim(), ignoreCase = true) }
        .filter { isPinnedVerifier(it.issuerPubkey) }
        .filter { !it.date.isNullOrBlank() }
        .maxByOrNull { it.createdAt }

    /**
     * Whether [pubkey] may attest that a coach works at [spotId] (§21d).
     *
     * A verified owner of that spot, and nobody else. Not the coach: a coach
     * attesting that they coach somewhere is the self-declaration the whole
     * mechanism exists to replace.
     */
    fun mayAttestCoachesAt(pubkey: String, spotId: String, ownersBySpot: Map<String, List<String>>): Boolean {
        if (pubkey.isBlank() || spotId.isBlank()) return false
        return ownersBySpot[spotId].orEmpty().any { it.equals(pubkey, ignoreCase = true) }
    }

    /** "Qualified: Skateboard GB Level 2", or null when there is nothing to print. */
    fun qualificationLine(attestation: CoachAttestation?): String? {
        val body = attestation?.body?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val level = attestation.level?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull("Qualified: $body", level).joinToString(" ")
    }

    /** "DBS checked 2026-01-15", or null. The date is the whole of it (§21d). */
    fun dbsLine(attestation: CoachAttestation?): String? {
        val date = attestation?.date?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return "DBS checked $date"
    }

    /**
     * "Coached 14 riders here", "Coached one rider here", or null for none.
     *
     * Null rather than "coached 0 riders", because a coach nobody has said
     * anything about yet is a new listing, not a bad one.
     */
    fun coachedLine(count: Int, here: Boolean): String? = when {
        count <= 0 -> null
        count == 1 -> if (here) "Coached one rider here" else "Coached one rider"
        else -> if (here) "Coached $count riders here" else "Coached $count riders"
    }
}
