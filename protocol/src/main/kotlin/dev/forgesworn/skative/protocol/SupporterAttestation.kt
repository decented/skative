package dev.forgesworn.skative.protocol

/**
 * The supporter badge: a kind 31000 NIP-VA attestation issued by the Skative
 * project key, per decisions v0.2 §13 and §13a.
 *
 * A **direct claim**, not the assertion-first form [Vouch] uses: nobody
 * publishes "I supported Skative" for the project to countersign. The project
 * key originates the statement, names the business in `p`, and points at the
 * proof -- the kind 9735 zap receipt of §13a -- in `receipt`. So the badge is
 * checkable in two independent ways: trust the project key and read this
 * event, or ignore the project entirely and verify the receipt yourself with
 * [ZapReceipts]. The attestation exists because relays drop old receipts, and
 * because it can be revoked; the receipt exists so the badge is not a matter
 * of taking anyone's word.
 *
 * The `d` tag is `dev.skative:supporter:<business pubkey>`, so addressable
 * semantics give one badge per business and the newest contribution replaces
 * the last (§13: "one attestation per contribution, the newest displayed").
 *
 * Two notes on the shape:
 *
 * - the `type` is namespaced (`dev.skative:supporter`) because NIP-VA reserves
 *   bare types as shared vocabulary and this one carries meaning only Skative
 *   defines. That puts a colon inside the `<type>` half of the `d` tag, which
 *   [NipVa.Attestation.isValid] declines to bless; validity for a badge is
 *   therefore [isValid] here, which knows the type is ours;
 * - this record does not carry the issuer. The issuer is the event's `pubkey`,
 *   and a caller must check it against the pinned project key -- an attestation
 *   is only ever as good as who signed it, and burying that check inside a
 *   parser would let it be forgotten at a call site.
 */
data class SupporterAttestation(
    /** The `p` tag: the business being badged, lower-case hex. */
    val businessPubkey: String,
    /** The `spot` tag: the claimed listing the badge shows on. */
    val spotId: String? = null,
    /** The `amount` tag, in whole sats. §13a: any amount, tiers come later. */
    val amountSats: Long? = null,
    /** The `period` tag, `YYYY-MM`: which month the contribution was for. */
    val period: String? = null,
    /** The `receipt` tag: the id of the kind 9735 zap receipt that proves it. */
    val receiptId: String? = null,
    /** `status` = `revoked`. NIP-VA revokes by replacement, never by deletion. */
    val revoked: Boolean = false,
    val reason: String? = null,
    /** Display fallback for a client that does not know what this is. */
    val summary: String? = null,
    /** NIP-40 expiry, in unix seconds. Absent means the badge does not lapse. */
    val expiration: Long? = null,
    /** Free text, which is the event content. */
    val comment: String = "",
) {

    /** The `d` tag: one slot per business, per issuer. */
    fun dTag(): String = "$TYPE:${businessPubkey.normaliseHex()}"

    /** The addressable coordinate `31000:<issuer>:dev.skative:supporter:<business>`. */
    fun address(issuerPubkey: String): String = "$KIND:${issuerPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("p", businessPubkey.normaliseHex()))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        spotId?.takeIf { it.isNotBlank() }?.let { add(listOf("spot", it)) }
        amountSats?.takeIf { it >= 0 }?.let { add(listOf("amount", it.toString())) }
        period?.takeIf { PERIOD.matches(it) }?.let { add(listOf("period", it)) }
        receiptId?.takeIf { EVENT_ID.matches(it) }?.let { add(listOf("receipt", it.normaliseHex())) }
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
     * Whether the badge should be shown at [nowSeconds].
     *
     * Revocation first, because NIP-VA requires it to be checked before an
     * attestation is treated as valid, then expiry. Note what is *not* here:
     * whether the signer is the project key, and whether the receipt is real.
     * Both are the caller's, and both need things this record does not hold.
     */
    fun isValid(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = when {
        revoked -> false
        expiration != null && expiration <= nowSeconds -> false
        else -> true
    }

    companion object {
        /**
         * NIP-VA attestations, the same kind [Vouch] uses -- [SkativeKinds]
         * names it [SkativeKinds.SUPPORTER] so a call site can say which of
         * the statements that kind carries it means.
         */
        const val KIND: Int = SkativeKinds.SUPPORTER

        /**
         * The NIP-VA `type`. Namespaced, because a supporter badge means
         * something only inside Skative -- NIP-VA reserves unprefixed types as
         * shared vocabulary.
         */
        const val TYPE: String = "dev.skative:supporter"

        private val PERIOD = Regex("^\\d{4}-(0[1-9]|1[0-2])$")
        private val EVENT_ID = Regex("^[0-9a-fA-F]{64}$")

        fun parse(event: NostrEvent): SupporterAttestation? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): SupporterAttestation? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /**
         * Never throws. Returns null when the event is not a supporter badge at
         * all -- the wrong `type`, no subject, or a `d` tag whose slot names a
         * different business from the `p` tag, which would let a badge for one
         * shop overwrite the badge for another.
         */
        fun parseTags(tags: List<List<String>>, content: String): SupporterAttestation? = try {
            val attestation = NipVa.parse(KIND, "", 0, tags, content)
            if (attestation == null || attestation.tagValue("type") != TYPE) {
                null
            } else {
                val business = attestation.subject?.takeIf { EVENT_ID.matches(it) }?.normaliseHex()
                val slot = attestation.dTag
                if (business == null || (slot != null && !slot.equals("$TYPE:$business", ignoreCase = true))) {
                    null
                } else {
                    SupporterAttestation(
                        businessPubkey = business,
                        spotId = attestation.tagValue("spot")?.takeIf { it.isNotEmpty() },
                        amountSats = attestation.tagValue("amount")?.toLongOrNull()?.takeIf { it >= 0 },
                        period = attestation.tagValue("period")?.takeIf { PERIOD.matches(it) },
                        receiptId = attestation.tagValue("receipt")
                            ?.takeIf { EVENT_ID.matches(it) }?.normaliseHex(),
                        revoked = attestation.revoked,
                        reason = attestation.reason,
                        summary = attestation.summary,
                        expiration = attestation.expiration,
                        comment = content,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
