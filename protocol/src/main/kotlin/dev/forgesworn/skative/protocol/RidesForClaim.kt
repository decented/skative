package dev.forgesworn.skative.protocol

/**
 * A rider saying "I ride for this brand": kind 31000, NIP-VA, `type` =
 * `dev.skative:rides-for` (decisions v0.2 §17).
 *
 * **This is not proof of anything and Skative never displays it as such.**
 * §17 is explicit -- sponsorship is brand-side only, and "a rider's own
 * statement is never displayed as sponsorship". The claim exists for one
 * narrow reason: it is a pointer. A rider publishes it so that any client,
 * Skative or otherwise, knows which brand to go looking for a matching
 * [SponsorAttestation] or `/.well-known/skative.json` entry from. Skative
 * shows it only once that match is found, which is
 * [SponsorshipResolver]'s decision and not this file's.
 *
 * So this type is deliberately thin. It has no `level`, because a level is the
 * brand's to grant; it has no `p`, because the only person it is about is
 * whoever signed it; and it has no `isValid`, because there is no state in
 * which an unmatched self-claim becomes displayable.
 *
 * The `d` tag is `dev.skative:rides-for:<brand id>`, so a rider has one live
 * claim per brand and re-publishing replaces it.
 */
data class RidesForClaim(
    /** The `brand` tag: the brand's spot id, `brand:<slug>` in the seed. */
    val brandId: String,
    /** Free text, which is the event content. */
    val note: String = "",
    /**
     * Who published it, when this came off a relay.
     *
     * Null on a record built here. There is no `p` tag to read it from and
     * there never will be: a self-claim is about its own author by
     * construction, and a tag saying otherwise would be a rider making a
     * statement about somebody else.
     */
    val riderPubkey: String? = null,
) {

    /** The `d` tag: one slot per brand, per rider. */
    fun dTag(): String = "$TYPE:$brandId"

    /** The addressable coordinate `31000:<rider>:dev.skative:rides-for:<brand>`. */
    fun address(riderPubkey: String): String = "$KIND:${riderPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("brand", brandId))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        /** NIP-VA attestations, the same kind the brand's own statement uses. */
        const val KIND: Int = SkativeKinds.ATTESTATION

        /**
         * The NIP-VA `type`. Distinct from [SponsorAttestation.TYPE] on
         * purpose: the two statements travel on one kind, and the type is the
         * only thing that keeps "I ride for Zero" from being read as "Zero
         * says this rider rides for us".
         */
        const val TYPE: String = "dev.skative:rides-for"

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        fun parse(event: NostrEvent): RidesForClaim? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content, event.pubkey)

        fun parse(rumor: UnsignedEvent): RidesForClaim? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /**
         * Never throws. Returns null for the wrong `type`, a missing brand, or
         * a `d` tag naming a brand the `brand` tag does not -- which would let
         * a claim about one brand occupy the slot of another.
         */
        fun parseTags(
            tags: List<List<String>>,
            content: String,
            riderPubkey: String? = null,
        ): RidesForClaim? = try {
            val attestation = NipVa.parse(KIND, riderPubkey.orEmpty(), 0, tags, content)
            val brand = attestation?.tagValue("brand")?.trim()?.takeIf { it.isNotEmpty() }
            val slot = attestation?.dTag
            if (attestation == null || attestation.tagValue("type") != TYPE || brand == null) {
                null
            } else if (slot != null && !slot.equals("$TYPE:$brand", ignoreCase = true)) {
                null
            } else {
                RidesForClaim(
                    brandId = brand,
                    note = content,
                    riderPubkey = riderPubkey?.takeIf { HEX64.matches(it) }?.normaliseHex(),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
