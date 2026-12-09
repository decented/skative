package dev.forgesworn.skative.protocol

/**
 * A brand saying "this rider rides for us": kind 31000, NIP-VA, `type` =
 * `dev.skative:sponsor` (decisions v0.2 §17).
 *
 * A **direct claim**, like [SupporterAttestation] and unlike the
 * assertion-first [Vouch]: the brand originates the statement and names the
 * rider in `p`. That direction is the whole point of §17 -- "sponsorship
 * proof, brand-side only", and "a rider's own statement is never displayed as
 * sponsorship". A rider's [RidesForClaim] is a pointer for other clients to
 * follow, never a proof, and nothing in this file will turn one into a proof.
 *
 * The `d` tag is `dev.skative:sponsor:<brand id>:<rider pubkey>`, so
 * addressable semantics give one live statement per brand-and-rider pair: a
 * brand that promotes a rider from flow to am replaces its own last word
 * rather than publishing a second, contradictory one, and a brand with a team
 * of thirty has thirty slots rather than one that they overwrite in turn.
 *
 * Two notes on the shape, both about who signed it:
 *
 * - unlike [SupporterAttestation], this record *does* carry
 *   [issuerPubkey]. The supporter badge has exactly one legitimate signer --
 *   the pinned project key -- so leaving the issuer off a badge forces every
 *   call site to fetch the pinned key and check. A sponsorship's legitimate
 *   signer is different for every brand, is discovered at runtime through
 *   §12's ownership flow, and is the single thing that separates a proof from
 *   somebody's opinion. [SponsorshipResolver] cannot do its job without it, so
 *   it travels with the record and is filled in only by [parse];
 * - it is never written into the tags. The issuer is the event's `pubkey`, and
 *   a second copy in a tag is a copy that can disagree with the signature. A
 *   record built locally therefore has a null issuer, and a null issuer never
 *   resolves to a displayed sponsorship.
 */
data class SponsorAttestation(
    /** The `p` tag: the rider being named, lower-case hex. */
    val riderPubkey: String,
    /** The `brand` tag: the brand's spot id, `brand:<slug>` in the seed. */
    val brandId: String,
    /** The `level` tag: one of [LEVELS], or null. §17: flow, am, pro, team. */
    val level: String? = null,
    /** The `since` tag, `YYYY-MM`. §17 asks for the month, never the day. */
    val since: String? = null,
    /** `status` = `revoked`. NIP-VA revokes by replacement, never by deletion. */
    val revoked: Boolean = false,
    val reason: String? = null,
    /** Display fallback for a client that does not know what this is. */
    val summary: String? = null,
    /** NIP-40 expiry, in unix seconds. Absent means the deal does not lapse. */
    val expiration: Long? = null,
    /** Free text, which is the event content. */
    val comment: String = "",
    /**
     * Who signed it, when this came off a relay.
     *
     * Null on a record built here, because nothing has signed it yet. Only
     * [parse] fills it, only from the event's own `pubkey`, and it is never
     * published as a tag -- see the class note.
     */
    val issuerPubkey: String? = null,
) {

    /** The `d` tag: one slot per brand and rider, per issuer. */
    fun dTag(): String = "$TYPE:$brandId:${riderPubkey.normaliseHex()}"

    /** The addressable coordinate `31000:<owner>:dev.skative:sponsor:<brand>:<rider>`. */
    fun address(ownerPubkey: String): String = "$KIND:${ownerPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("p", riderPubkey.normaliseHex()))
        add(listOf("brand", brandId))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        level?.takeIf { it.isNotBlank() }?.let { add(listOf("level", it)) }
        since?.takeIf { SINCE.matches(it) }?.let { add(listOf("since", it)) }
        summary?.takeIf { it.isNotBlank() }?.let { add(listOf("summary", it)) }
        expiration?.let { add(listOf("expiration", it.toString())) }
        if (revoked) {
            add(listOf("status", NipVa.STATUS_REVOKED))
            reason?.takeIf { it.isNotBlank() }?.let { add(listOf("reason", it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = comment)

    /**
     * Whether the statement is live at [nowSeconds].
     *
     * Revocation first, as NIP-VA requires, then expiry. Note what is *not*
     * here: whether [issuerPubkey] is the brand's verified owner. That is
     * [SponsorshipResolver]'s, because answering it needs the ownership
     * results of §12, which this record has no business holding.
     */
    fun isValid(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = when {
        revoked -> false
        expiration != null && expiration <= nowSeconds -> false
        else -> true
    }

    companion object {
        /** NIP-VA attestations, the kind [Vouch] and [SupporterAttestation] also use. */
        const val KIND: Int = SkativeKinds.ATTESTATION

        /**
         * The NIP-VA `type`. Namespaced, because a sponsorship means something
         * only inside Skative -- NIP-VA reserves unprefixed types as shared
         * vocabulary.
         */
        const val TYPE: String = "dev.skative:sponsor"

        /** §17's four levels. Anything else is dropped rather than displayed. */
        val LEVELS: List<String> = listOf("flow", "am", "pro", "team")

        private val SINCE = Regex("^\\d{4}-(0[1-9]|1[0-2])$")
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        fun parse(event: NostrEvent): SponsorAttestation? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content, event.pubkey)

        fun parse(rumor: UnsignedEvent): SponsorAttestation? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /**
         * Never throws. Returns null when the event is not a sponsorship at
         * all -- the wrong `type`, no brand, no rider, or a `d` tag whose slot
         * names a different pair from the tags do, which would let one brand's
         * statement occupy another's slot.
         *
         * Lenient about everything else: an unrecognised `level` and a
         * malformed `since` are dropped, because a sponsorship missing a chip
         * is worth more to a rider than no sponsorship at all.
         */
        fun parseTags(
            tags: List<List<String>>,
            content: String,
            issuerPubkey: String? = null,
        ): SponsorAttestation? = try {
            val attestation = NipVa.parse(KIND, issuerPubkey.orEmpty(), 0, tags, content)
            val brand = attestation?.tagValue("brand")?.trim()?.takeIf { it.isNotEmpty() }
            val rider = attestation?.subject?.takeIf { HEX64.matches(it) }?.normaliseHex()
            val slot = attestation?.dTag
            if (attestation == null || attestation.tagValue("type") != TYPE || brand == null || rider == null) {
                null
            } else if (slot != null && !slot.equals("$TYPE:$brand:$rider", ignoreCase = true)) {
                null
            } else {
                SponsorAttestation(
                    riderPubkey = rider,
                    brandId = brand,
                    level = attestation.tagValue("level")?.trim()?.lowercase()?.takeIf { it in LEVELS },
                    since = attestation.tagValue("since")?.takeIf { SINCE.matches(it) },
                    revoked = attestation.revoked,
                    reason = attestation.reason,
                    summary = attestation.summary,
                    expiration = attestation.expiration,
                    comment = content,
                    issuerPubkey = issuerPubkey?.takeIf { HEX64.matches(it) }?.normaliseHex(),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
