package dev.forgesworn.skative.protocol

/**
 * The repeatable `brand` tag and its `brandname` companion, on claims, trains
 * and NIP-71 videos (decisions v0.2 §17).
 *
 * Pure functions over a tag list rather than fields on [SkativeClaim], for the
 * reasons [BuiltBy] gives: a claim, a train's video and a spot record all
 * carry these, and a caller holding only the tags of an event off a relay
 * should be able to ask the question without rebuilding the whole record.
 *
 * **Tagging a brand is not riding for one.** §17 keeps the two visually
 * distinct -- "Tagged brands" against "Rides for" -- and they are different
 * kinds of statement: a tag is the rider saying whose board is in the clip,
 * which nobody has to corroborate, while "rides for" is
 * [SponsorshipResolver]'s answer and needs a brand's own word. Nothing in this
 * object contributes to that answer.
 *
 * One shape decision worth stating. The name travels *inside* the tag that
 * names the brand -- `["brandname", "<brand id>", "<name>"]` -- rather than as
 * a bare parallel list of names. Two parallel repeatable tags line up only for
 * as long as nothing drops one of them, and when they stop lining up the
 * failure is silent and shows as one brand's name against another brand's
 * clips. Keying the name by the id makes that impossible. A bare
 * `["brandname", "<name>"]` from another client is still read where there is
 * exactly one brand tagged, because then there is exactly one thing it can
 * mean.
 */
object BrandTags {

    /** The repeatable tag naming a brand by its directory id. */
    const val BRAND: String = "brand"

    /** The brand's display name, for clients without the directory. */
    const val BRAND_NAME: String = "brandname"

    /** What [parse] found: the ids in published order, and the names given for them. */
    data class Brands(
        val brandIds: List<String> = emptyList(),
        val names: Map<String, String> = emptyMap(),
    ) {
        fun nameFor(brandId: String): String? = names[brandId]
    }

    /**
     * The tags for a claim tagging [brandIds], with whatever display names the
     * tag step had for them in [names].
     *
     * Blank ids are dropped and repeats collapsed, so a caller can hand over
     * whatever a form produced. A name for a brand that is not being tagged is
     * not published: it would be a name with nothing to belong to.
     */
    fun tagsFor(brandIds: List<String>, names: Map<String, String> = emptyMap()): List<List<String>> = buildList {
        brandIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { id ->
            add(listOf(BRAND, id))
            names[id]?.trim()?.takeIf { it.isNotEmpty() }?.let { add(listOf(BRAND_NAME, id, it)) }
        }
    }

    /** Reads both tags out of an event's tag list. Never throws. */
    fun parse(tags: List<List<String>>): Brands {
        val ids = tags.filter { it.size >= 2 && it[0] == BRAND }
            .map { it[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val named = tags.filter { it.size >= 3 && it[0] == BRAND_NAME }
            .mapNotNull { tag ->
                val id = tag[1].trim()
                val name = tag[2].trim()
                // A name for a brand the event never tagged is dropped: it
                // describes something that is not there, and keeping it would
                // let a stray tag put a name on the screen with no brand
                // behind it.
                if (id in ids && name.isNotEmpty()) id to name else null
            }

        val bare = tags.filter { it.size == 2 && it[0] == BRAND_NAME }
            .map { it[1].trim() }
            .filter { it.isNotEmpty() }
        val inferred = if (named.isEmpty() && ids.size == 1 && bare.size == 1) listOf(ids[0] to bare[0]) else emptyList()

        return Brands(brandIds = ids, names = (named + inferred).toMap())
    }
}

/** How a sponsorship was proved (decisions v0.2 §17). */
enum class SponsorshipProof {
    /**
     * A kind 31000 [SponsorAttestation] signed by the brand's verified owner.
     * Revocable, and it survives the brand's website going down.
     */
    ATTESTATION,

    /**
     * The brand's `/.well-known/skative.json` listing the rider. Re-fetched
     * daily by anything that displays it, so it stops being true the day the
     * brand stops saying it.
     */
    WELL_KNOWN,
}

/** One "rides for" that Skative is willing to put on a screen. */
data class Sponsorship(
    val riderPubkey: String,
    val brandId: String,
    /** One of [SponsorAttestation.LEVELS], or null. */
    val level: String? = null,
    /** `YYYY-MM`. Only an attestation carries one; the well-known file has no field for it. */
    val since: String? = null,
    val proof: SponsorshipProof,
)

/**
 * Turning what the relays and the brands' own domains gave us into the
 * sponsorships a rider's profile may display (decisions v0.2 §17).
 *
 * The rule this exists to enforce is one sentence of §17 -- "a rider's own
 * statement is never displayed as sponsorship" -- and everything here is
 * downstream of it. A rider's [RidesForClaim] is not an input to this function
 * at all, which is deliberate: it cannot contribute to the answer, so it is
 * not given the chance to. A [SponsorAttestation] the rider signed about
 * themselves is an input, because it arrives off the same relay subscription
 * as everybody else's, and it is refused for the ordinary reason -- the rider
 * is not the brand's verified owner.
 *
 * The two proofs of §17, and what each one needs:
 *
 * - **[SponsorshipProof.ATTESTATION]** needs the attestation's *signer* to be
 *   the verified owner of the brand it names. Not the sender, not a `p` tag, not
 *   an issuer field somebody wrote into the event: [SponsorAttestation.issuerPubkey],
 *   which only [SponsorAttestation.parse] fills and only from the event's own
 *   pubkey. Where a brand has no verified owner -- unclaimed, or claimed and
 *   not yet checked against §12's flow -- there is nothing to compare against
 *   and no attestation about it can resolve, however plausible its signer;
 * - **[SponsorshipProof.WELL_KNOWN]** needs the rider to be in the `sponsored`
 *   array of the document fetched from *that brand's own domain*. It needs no
 *   verified owner, because control of the domain is the proof, and the
 *   caller's map is keyed by the brand it fetched each document for.
 *
 * Where both exist for one brand the answer is one sponsorship, named as the
 * attestation: it is the signed one, it is the revocable one, and it is the
 * one that carries `since`.
 *
 * Revocation beats everything, including a well-known file that still lists
 * the rider. A revocation is the owner correcting themselves, while a file is
 * a copy that may not have caught up -- and between showing a sponsorship that
 * has been withdrawn and hiding one that has not, hiding is the error that
 * costs a rider a badge for a day rather than a brand its name against
 * somebody they have parted with. Expiry is treated differently, because it is
 * a term ending rather than a correction: a lapsed attestation simply stops
 * counting, and the brand's own file stands on its own.
 */
object SponsorshipResolver {

    /**
     * Every sponsorship [riderPubkey] can be shown with, in brand id order.
     *
     * @param attestations kind 31000 sponsorship attestations this device
     *   holds, parsed. Those about other riders are ignored, so a caller may
     *   pass everything it has.
     * @param wellKnownByBrand each brand's `/.well-known/skative.json`, keyed
     *   by the brand id it was fetched for. §17 has these re-fetched daily;
     *   what is in the map is what the device believes today.
     * @param verifiedOwners the pubkey §12's ownership flow verified for each
     *   brand. A brand missing from this map has no owner as far as this
     *   device is concerned.
     */
    fun resolve(
        riderPubkey: String,
        attestations: List<SponsorAttestation>,
        wellKnownByBrand: Map<String, WellKnownSponsored> = emptyMap(),
        verifiedOwners: Map<String, String> = emptyMap(),
        now: Long = System.currentTimeMillis() / 1000,
    ): List<Sponsorship> {
        val rider = riderPubkey.trim()
        if (rider.isEmpty()) return emptyList()

        val mine = attestations.filter { it.riderPubkey.hexEquals(rider) && ownsBrand(it, verifiedOwners) }
        // Brand ids are compared folded throughout, because the two sides come
        // from different places: the id in an attestation is whatever the
        // owner typed into their tag, and the key of the well-known map is
        // whatever the directory holds. An exact comparison is a revocation
        // that misses its own brand's file and a rider who keeps a withdrawn
        // badge -- which is the one outcome the revocation rule exists to
        // prevent.
        val revokedBrands = mine.filter { it.revoked }.map { it.brandId.lowercase() }.toSet()

        val attested = mine
            .filter { it.isValid(now) }
            .associateBy { it.brandId }
            .mapValues { (_, attestation) ->
                Sponsorship(
                    riderPubkey = rider.normaliseHex(),
                    brandId = attestation.brandId,
                    level = attestation.level,
                    since = attestation.since,
                    proof = SponsorshipProof.ATTESTATION,
                )
            }
        val attestedBrands = attested.keys.map { it.lowercase() }.toSet()

        val listed = wellKnownByBrand
            .filterKeys { it.lowercase() !in revokedBrands && it.lowercase() !in attestedBrands }
            .mapNotNull { (brandId, document) ->
                document.entryFor(rider, brandId)?.let { entry ->
                    Sponsorship(
                        riderPubkey = rider.normaliseHex(),
                        brandId = brandId,
                        level = entry.level,
                        proof = SponsorshipProof.WELL_KNOWN,
                    )
                }
            }

        return (attested.values + listed).sortedBy { it.brandId }
    }

    /**
     * Whether the brand's verified owner is who signed [attestation].
     *
     * An unsigned record -- one built locally and never published -- has no
     * issuer and can never satisfy this, which is the point: a statement
     * nobody has signed is nobody's statement.
     */
    private fun ownsBrand(attestation: SponsorAttestation, verifiedOwners: Map<String, String>): Boolean {
        val issuer = attestation.issuerPubkey ?: return false
        val owner = verifiedOwners.entries
            .firstOrNull { it.key.equals(attestation.brandId, ignoreCase = true) }
            ?.value ?: return false
        return issuer.hexEquals(owner)
    }
}
