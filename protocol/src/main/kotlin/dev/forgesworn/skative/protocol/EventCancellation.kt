package dev.forgesworn.skative.protocol

/**
 * A venue saying an event is off: kind 31000, NIP-VA, `type` =
 * `dev.skative:cancelled` (decisions v0.2 §18i.2).
 *
 * §18i's problem is that the calendar key signed the listing, so only the
 * calendar key can change or delete it, and a cancellation on the venue's own
 * website is not picked up until the next weekly run. This is the answer that
 * does not need the crawler at all: "a verified owner of the spot (§12)
 * publishes a kind 31000 attestation, `type` = `dev.skative:cancelled`, `a` =
 * the event's address, optional `reason`. The app shows the aggregated event
 * struck through with 'Cancelled by the venue' when the attester is a verified
 * owner of that spot, ranking above the crawler's copy **without touching its
 * signature**."
 *
 * That last clause is the shape of the whole thing. Nothing here edits, hides
 * or replaces the event it is about. The event stays exactly as its author
 * signed it, and this is a second, separately signed statement beside it that
 * every reader checks for themselves.
 *
 * A **direct claim**, like [SponsorAttestation] and unlike the
 * assertion-first [Vouch]: the attester originates the statement rather than
 * endorsing an assertion somebody else published, so the `a` tag carries no
 * `assertion` marker and the `type` is declared. `a` is a single-letter tag
 * either way, which is what lets the app subscribe with `#a` = the addresses
 * of the events it already holds.
 *
 * The `d` tag is `dev.skative:cancelled:<event address>`, so addressable
 * semantics give one live statement per attester per event: a venue that
 * cancels, un-cancels and cancels again replaces its own last word rather than
 * leaving three contradictory ones on the relays.
 *
 * Two notes on who signed it, both borrowed from [SponsorAttestation] for its
 * reasons. [attesterPubkey] travels on a parsed record because the single
 * thing that separates a cancellation from a stranger's opinion is whether the
 * signer is the spot's verified owner, and the caller cannot check that
 * without it. It is never written into the tags: the attester is the event's
 * own `pubkey`, and a second copy in a tag is a copy that can disagree with
 * the signature.
 */
data class EventCancellation(
    /** The `a` tag: the coordinate of the event being called off. */
    val eventAddress: String,
    /** The `reason` tag: "coach off sick", "the park has flooded". Optional, per §18i. */
    val reason: String? = null,
    /**
     * `status` = `revoked`: the venue taking the cancellation back.
     *
     * NIP-VA revokes by replacement rather than by deletion, and §18i's "it is
     * back on after all" is exactly that case. Without it the only way to
     * un-cancel would be a kind 5, which a relay is free to ignore and which
     * would leave half the readers looking at a jam that is struck through.
     */
    val revoked: Boolean = false,
    /** Display fallback for a client that has never heard of this type. */
    val summary: String? = null,
    /** Free text, which is the event content. */
    val comment: String = "",
    /**
     * Who signed it, when this came off a relay.
     *
     * Null on a record built here, because nothing has signed it yet. Only
     * [parse] fills it, only from the event's own `pubkey`, and it is never
     * published as a tag -- see the class note.
     */
    val attesterPubkey: String? = null,
) {

    /** The `d` tag: one slot per attester per event. */
    fun dTag(): String = "$TYPE:$eventAddress"

    /** The addressable coordinate `31000:<attester>:dev.skative:cancelled:<event address>`. */
    fun address(attesterPubkey: String): String = "$KIND:${attesterPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        // No `assertion` marker: the venue originates this statement, it does
        // not endorse one. The tag is still `a`, so `#a` finds it.
        add(listOf("a", eventAddress))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        // `reason` is NIP-VA's own tag for it, so it reads the same whether or
        // not the statement is a revocation.
        reason?.trim()?.takeIf { it.isNotEmpty() }?.let { add(listOf("reason", it)) }
        summary?.takeIf { it.isNotBlank() }?.let { add(listOf("summary", it)) }
        if (revoked) add(listOf("status", NipVa.STATUS_REVOKED))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = comment)

    /**
     * Whether the statement stands.
     *
     * Note what is *not* here: whether [attesterPubkey] is a verified owner of
     * the spot the event is at. That is the app's, computed at read time
     * against the ownership claims of §12, because a park that verifies
     * tomorrow should have its cancellation from last week believed and this
     * record has no business holding either answer.
     */
    val stands: Boolean get() = !revoked

    companion object {
        /** NIP-VA attestations: the kind [Vouch] and [SponsorAttestation] also use. */
        const val KIND: Int = SkativeKinds.EVENT_CANCELLED

        /**
         * The NIP-VA `type` §18i names, verbatim.
         *
         * Namespaced, because "this event is off" means something only inside
         * Skative -- NIP-VA reserves unprefixed types as shared vocabulary.
         */
        const val TYPE: String = "dev.skative:cancelled"

        fun parse(event: NostrEvent): EventCancellation? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content, event.pubkey)

        fun parse(rumor: UnsignedEvent): EventCancellation? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /**
         * Never throws. Returns null when the event is not a cancellation at
         * all -- the wrong `type`, no `a` naming a calendar event, or a `d`
         * whose slot names a different event from the `a` does, which would let
         * one attestation occupy another event's slot.
         *
         * The `a` has to parse as a NIP-52 calendar coordinate. A kind 31000
         * that says `type` = cancelled over a spot record or a claim is not a
         * cancelled event, and treating it as one would let a `#a` subscription
         * strike something out that is not even an event.
         */
        fun parseTags(
            tags: List<List<String>>,
            content: String,
            attesterPubkey: String? = null,
        ): EventCancellation? = try {
            val attestation = NipVa.parse(KIND, attesterPubkey.orEmpty(), 0, tags, content)
            val address = tags
                .filter { it.size >= 2 && it[0] == "a" }
                .map { it[1] }
                .firstOrNull { SkativeEvent.parseAddress(it) != null }
            val slot = attestation?.dTag
            if (attestation == null || attestation.tagValue("type") != TYPE || address == null) {
                null
            } else if (slot != null && !slot.equals("$TYPE:$address", ignoreCase = true)) {
                null
            } else {
                EventCancellation(
                    eventAddress = address,
                    reason = attestation.reason?.trim()?.takeIf { it.isNotEmpty() },
                    revoked = attestation.revoked,
                    summary = attestation.summary,
                    comment = content,
                    attesterPubkey = attesterPubkey?.takeIf { HEX64.matches(it) }?.normaliseHex(),
                )
            }
        } catch (_: Exception) {
            null
        }

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    }
}
