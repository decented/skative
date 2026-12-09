package dev.forgesworn.skative.protocol

/**
 * "Offer accepted": kind 30584, gift-wrapped from the rider back to the filmer
 * (decisions v0.2 §15).
 *
 * The rider's Accept downloads the clip, decrypts it with the key material in
 * the [ClipOffer], and creates a Private claim of their own. This is the one
 * message that goes back: the offer it answers, the claim that came of it, and
 * that claim's [SkativeClaim.contentHash]. Decline sends nothing at all, so
 * silence is the only thing a declined offer ever tells the filmer -- which is
 * deliberate, because a rider who does not want a clip of themselves in
 * circulation should not have to say so.
 *
 * The hash is here so the filmer's automatic witnessed-in-person vouch
 * ([FilmerVouch]) can be issued without fetching the claim, which is just as
 * well: the claim is Private and the filmer cannot read it. It also lets the
 * filmer see, via [matches], that the rider re-tagged the trick before
 * accepting -- the vouch then binds to what the rider actually claimed, which
 * is the honest thing for a witness statement to do.
 *
 * [parse] never throws: acceptances arrive from relays.
 */
data class OfferAccepted(
    /** The `d` tag: the [ClipOffer.id] being answered. */
    val offerId: String,
    /** `a`: the `30580:<rider>:<d>` coordinate of the claim the rider made. */
    val claimAddress: String,
    /** `hash`: that claim's [SkativeClaim.contentHash] as accepted. */
    val claimContentHash: String,
    /** `p`: the filmer, who is the recipient of the wrap. */
    val filmerPubkey: String,
    /** Optional free text, which is the event content. */
    val comment: String = "",
) {
    /**
     * The rider, read from [claimAddress].
     *
     * Not a field of its own: the claim's coordinate already names its author,
     * and a second copy could disagree with it. Null when the address is not a
     * claim coordinate at all.
     */
    val riderPubkey: String?
        get() = SkativeClaim.parseAddress(claimAddress)
            ?.takeIf { it.first == SkativeClaim.KIND }
            ?.second

    /** The addressable coordinate `30584:<rider>:<offer id>`: one answer per offer. */
    fun address(pubkey: String): String = "$KIND:${pubkey.normaliseHex()}:$offerId"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", offerId))
        add(listOf("a", claimAddress))
        add(listOf("hash", claimContentHash))
        add(listOf("p", filmerPubkey.normaliseHex()))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap back to the filmer. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = comment)

    /**
     * Whether this answers [offer] with the claim the offer described.
     *
     * False when the rider changed a canonical field -- the trick, the
     * context, the modifiers, the date, the blob -- before accepting. That is
     * allowed and is not an error; it just means the filmer is vouching for
     * something other than what they offered, which the train view should say
     * out loud rather than paper over.
     */
    fun matches(offer: ClipOffer): Boolean =
        offerId == offer.id && claimContentHash.hexEquals(offer.contentHash())

    companion object {
        /** Kind 30584, addressable, per decisions v0.2 §15. The number is [SkativeKinds.OFFER_ACCEPTED]'s. */
        const val KIND: Int = SkativeKinds.OFFER_ACCEPTED

        /** Returns null for anything that is not a well-formed acceptance. Never throws. */
        fun parse(event: NostrEvent): OfferAccepted? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        /** The same, for the acceptance as it arrives: a NIP-59 rumor. */
        fun parse(rumor: UnsignedEvent): OfferAccepted? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): OfferAccepted? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val offerId = first("d")
            val address = first("a")?.takeIf {
                SkativeClaim.parseAddress(it)?.first == SkativeClaim.KIND
            }
            val hash = first("hash")?.takeIf { SHA256_HEX.matches(it) }
            val filmer = first("p")?.takeIf { SHA256_HEX.matches(it) }

            if (offerId == null || address == null || hash == null || filmer == null) {
                null
            } else {
                OfferAccepted(
                    offerId = offerId,
                    claimAddress = address,
                    claimContentHash = hash.normaliseHex(),
                    filmerPubkey = filmer.normaliseHex(),
                    comment = content,
                )
            }
        } catch (_: Exception) {
            null
        }

        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    }
}
