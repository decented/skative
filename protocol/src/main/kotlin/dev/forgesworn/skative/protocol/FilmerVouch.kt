package dev.forgesworn.skative.protocol

/**
 * The vouch a filmer owes a rider the moment the rider accepts a clip offer
 * (decisions v0.2 §15).
 *
 * The filmer was there, holding the camera: they witnessed the trick in
 * person, and the app issues the kind 31000 vouch automatically rather than
 * asking them to confirm something they have already proved by filming it.
 * That makes it the one vouch in Skative nobody taps a button for, so the two
 * things that keep it honest are worth naming:
 *
 * - it is an **ordinary [Vouch]**, not a new shape. This adds exactly one tag,
 *   `role` = `filmer`, and leaves the rest of the tag set to [Vouch.toTags] --
 *   so anything that reads vouches, including another client that has never
 *   heard of trains, reads this one with no special case. The `role` tag says
 *   *how* the witness came to be there, which is the only thing a reader could
 *   want that the method does not already say;
 * - it binds to [OfferAccepted.claimContentHash], the hash of the claim the
 *   **rider** actually published, not to what the offer described. If the
 *   rider re-tagged the trick before accepting, the filmer's statement follows
 *   the claim -- and [OfferAccepted.matches] is how the train view notices.
 *
 * The vouch is gift-wrapped to the rider, because the claim it names is
 * Private (§4: the clip reaches only the rider's device until they choose
 * otherwise), and a public attestation would publish the existence of a
 * private claim.
 */
object FilmerVouch {

    /** The tag §15 asks for, saying which part the witness played. */
    const val ROLE_TAG: String = "role"

    /** Its one value here: the person who shot the clip. */
    const val FILMER: String = "filmer"

    /**
     * The vouch [acceptance] earns, or null if it does not name a claim.
     *
     * The claimant is read from the claim's own coordinate rather than taken
     * separately: the address says whose claim it is, and a second copy could
     * disagree with it -- which [Vouch.parse] would reject anyway, having no
     * way to tell which half was lying.
     */
    fun forAcceptance(
        acceptance: OfferAccepted,
        summary: String? = null,
        comment: String = "",
    ): Vouch? {
        val rider = acceptance.riderPubkey ?: return null
        return Vouch(
            claimAddress = acceptance.claimAddress,
            claimantPubkey = rider,
            claimContentHash = acceptance.claimContentHash,
            // The filmer was behind the camera. Nothing else is claimed: a
            // filmer is not asserting the trick was clean, only that they saw
            // it happen.
            method = VouchMethod.WITNESSED_IN_PERSON,
            summary = summary,
            comment = comment,
        )
    }

    /** [Vouch.toTags] with `role` = `filmer` added, `client` left last. */
    fun toTags(vouch: Vouch): List<List<String>> = buildList {
        vouch.toTags().forEach { tag ->
            if (tag.firstOrNull() == "client") add(listOf(ROLE_TAG, FILMER))
            add(tag)
        }
    }

    /** The rumor to gift-wrap to the rider. */
    fun toUnsigned(vouch: Vouch, createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = Vouch.KIND, createdAt = createdAt, tags = toTags(vouch), content = vouch.comment)

    /** The rumor for [acceptance] in one step, or null if it names no claim. */
    fun rumorFor(
        acceptance: OfferAccepted,
        createdAt: Long = System.currentTimeMillis() / 1000,
        summary: String? = null,
        comment: String = "",
    ): UnsignedEvent? = forAcceptance(acceptance, summary, comment)?.let { toUnsigned(it, createdAt) }

    /**
     * Whether this vouch was issued by the filmer, as opposed to a friend who
     * happened to be watching. A display distinction only -- both are
     * witnessed-in-person, and neither counts for more.
     */
    fun isFilmerVouch(event: NostrEvent): Boolean = isFilmerVouch(event.kind, event.tags)

    fun isFilmerVouch(rumor: UnsignedEvent): Boolean = isFilmerVouch(rumor.kind, rumor.tags)

    private fun isFilmerVouch(kind: Int, tags: List<List<String>>): Boolean =
        kind == Vouch.KIND && tags.any { it.size >= 2 && it[0] == ROLE_TAG && it[1] == FILMER }
}
