package dev.forgesworn.skative.protocol

/** How the voucher knows the trick was landed. Decisions v0.2 sections 2 and 6. */
enum class VouchMethod(val tagValue: String) {
    /** They watched the clip. Requires the claim to be Friends or Public. */
    WATCHED_VIDEO("watched-video"),

    /** They were there. Works with no upload at all, which is why it is in the MVP. */
    WITNESSED_IN_PERSON("witnessed-in-person"),
    ;

    companion object {
        fun fromTag(value: String?): VouchMethod? = entries.firstOrNull { it.tagValue == value }
    }
}

/**
 * A vouch: kind 31000, Skative's profile of NIP-VA.
 *
 * Assertion-first with an explicit type, the NIP's hybrid form. The claimant
 * publishes the claim; the voucher references it with an `a` tag carrying the
 * `assertion` marker and adds `type` = `vouch` so relays can filter on it.
 *
 * Two Skative-specific tags carry the binding decisions v0.2 section 3 asks
 * for: `hash` is the claim's [SkativeClaim.contentHash] at the moment of
 * vouching, and `method` says how the voucher knows. Editing the trick,
 * context, modifiers, date or clip of a claim changes its hash and so orphans
 * every vouch that named the old one -- which is the intended behaviour, not a
 * failure mode.
 *
 * MVP vouches are positive-only (section 2 resolution 4): a friend who
 * disagrees simply does not vouch. There is no negative attestation here.
 */
data class Vouch(
    /** The `30580:<pubkey>:<d>` coordinate of the claim being vouched for. */
    val claimAddress: String,
    /** The claimant, as the `p` tag. */
    val claimantPubkey: String,
    /** The claim's content hash at the moment of vouching. */
    val claimContentHash: String,
    val method: VouchMethod,
    /** `clean` = true: landed clean, no bail, no roll-away wobble. */
    val clean: Boolean = false,
    /** Relay hint on the `a` tag; empty string keeps the marker's position. */
    val relayHint: String? = null,
    /** Display fallback for clients that do not know what a vouch is. */
    val summary: String? = null,
    /** Optional free text, which is the event content. */
    val comment: String = "",
    /**
     * NIP-VA's validity window, in epoch seconds, exactly as the voucher
     * wrote it. All three are usually absent -- a vouch is normally somebody
     * saying "I saw this" forever -- but a witness who says "for this season"
     * means it, and a client that shows the vouch afterwards is putting words
     * in their mouth. See [isActive].
     */
    val expiration: Long? = null,
    val validFrom: Long? = null,
    val validTo: Long? = null,
) {

    /** Whether the voucher's word still stands at [nowSeconds]. */
    fun isActive(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = when {
        expiration != null && expiration <= nowSeconds -> false
        validFrom != null && nowSeconds < validFrom -> false
        validTo != null && nowSeconds >= validTo -> false
        else -> true
    }
    /**
     * The `d` tag.
     *
     * NIP-VA: when a `type` tag and an assertion reference are both present the
     * `d` tag MUST use the assertion-first form. This is a **deviation from the
     * brief**, which asked for `vouch:<claim-address>`; that form would make
     * the event nonconformant with the NIP decisions v0.2 section 6 names.
     * [parse] accepts both so nothing published under the other reading is
     * lost.
     */
    fun dTag(): String = NipVa.assertionDTag(claimAddress)

    /** Addressable semantics give one vouch per voucher per claim. */
    fun address(voucherPubkey: String): String = "$KIND:${voucherPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("p", claimantPubkey))
        add(NipVa.assertionATag(claimAddress, relayHint))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        add(listOf("method", method.tagValue))
        add(listOf("hash", claimContentHash))
        if (clean) add(listOf("clean", "true"))
        expiration?.let { add(listOf("expiration", it.toString())) }
        validFrom?.let { add(listOf("valid_from", it.toString())) }
        validTo?.let { add(listOf("valid_to", it.toString())) }
        summary?.let { add(listOf("summary", it)) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = comment)

    /**
     * Whether this vouch still stands for [claim] as published by
     * [claimantPubkey].
     *
     * Both halves matter: the address says which claim, and the hash says which
     * *version* of it. A vouch whose hash no longer matches has been orphaned
     * by an edit and must not be counted (decisions v0.2 section 3).
     *
     * The address is compared through its parts rather than as a string: the
     * pubkey in it is hex, and hex is compared case-insensitively everywhere
     * in this protocol ([hexEquals]). The `d` half is an opaque identifier and
     * is compared exactly.
     */
    fun standsFor(claim: SkativeClaim, claimPubkey: String = claimantPubkey): Boolean =
        sameAddress(claimAddress, claim.address(claimPubkey)) &&
            // Its own hash, or its declared §42 source's -- and the address
            // check above is what confines the latter to this one claim.
            claim.acceptsVouchHash(claimContentHash)

    private fun sameAddress(a: String, b: String): Boolean {
        val left = SkativeClaim.parseAddress(a)
        val right = SkativeClaim.parseAddress(b)
        // Neither side parseable as a claim coordinate: nothing to normalise,
        // so the strings are all there is to go on.
        if (left == null || right == null) return a == b
        return left.first == right.first &&
            left.second.hexEquals(right.second) &&
            left.third == right.third
    }

    companion object {
        const val KIND: Int = SkativeKinds.VOUCH

        /** The NIP-VA `type` value. Shared vocabulary, so no namespace prefix. */
        const val TYPE: String = "vouch"

        /**
         * Returns null for anything that is not a well-formed Skative vouch.
         * Never throws: vouches arrive from relays.
         */
        fun parse(event: NostrEvent): Vouch? = if (event.kind != KIND) null else parse(NipVa.parse(event))

        /** The same, for a vouch delivered as a NIP-59 rumor on a non-public claim. */
        fun parse(rumor: UnsignedEvent): Vouch? =
            if (rumor.kind != KIND) {
                null
            } else {
                parse(NipVa.parse(rumor.kind, "", rumor.createdAt, rumor.tags, rumor.content))
            }

        private fun parse(attestation: NipVa.Attestation?): Vouch? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != TYPE) return null

            // The claim address comes from the assertion-marked `a` tag, which
            // is the reference the NIP defines. The d tag is a derived label
            // and is not trusted for it.
            val address = attestation.assertionAddress ?: return null
            val claimant = attestation.subject ?: return null
            val hash = attestation.tagValue("hash") ?: return null
            if (!SHA256_HEX.matches(hash)) return null
            val method = VouchMethod.fromTag(attestation.tagValue("method")) ?: return null
            val (kind, addressPubkey, addressD) = SkativeClaim.parseAddress(address) ?: return null
            if (kind != SkativeClaim.KIND) return null
            // The `p` tag says who is being vouched for; the `a` tag says which
            // claim. If they disagree the event credits one person's trick to
            // another, so it is not a vouch at all.
            if (!claimant.hexEquals(addressPubkey)) return null
            // The `d` must name the same claim. Addressable replacement is
            // keyed on `d`, so a vouch free to choose any `d` was a voucher
            // free to hold as many live vouches for one claim as they liked.
            if (!sameAddress(attestation.dTag?.let { addressFromDTag(it) }, address)) return null
            if (attestation.revoked) return null

            return Vouch(
                // Normalised, like the two fields either side of it. The `a`
                // tag is hex the sender chose the case of, and
                // [SkativeClaim.address] builds its half lower-case, so a
                // vouch off an interop client that upper-cases its pubkey
                // stood for nothing at all -- dropped in silence, with no
                // counter and nothing on screen. Only the pubkey is touched:
                // the claim's `d` is an opaque identifier, not hex.
                claimAddress = "$kind:$addressPubkey:$addressD",
                claimantPubkey = claimant.normaliseHex(),
                claimContentHash = hash.normaliseHex(),
                method = method,
                clean = attestation.tagValue("clean") == "true",
                relayHint = attestation.assertionRelay,
                summary = attestation.summary,
                comment = attestation.content,
                // Kept rather than checked here: parsing must not depend on
                // what time it is, or the same event would parse today and
                // fail to parse tomorrow. Whoever counts or lists a vouch
                // asks [isActive] with the clock in hand.
                expiration = attestation.expiration,
                validFrom = attestation.validFrom,
                validTo = attestation.validTo,
            )
        }

        /**
         * The claim a **revoked** vouch takes back, normalised as [parse]
         * normalises it, or null when the event is not a vouch revocation.
         *
         * [parse] returns null for a revocation, which is right for counting
         * and was the whole of what the app did with one: the vouch it
         * answered stayed on every device that had it. NIP-VA revokes by
         * republishing the same `d` with `status` = `revoked`, and such an
         * event need not carry the method or hash again, so only the `d` (or
         * the assertion reference) is read.
         */
        fun revokedClaimAddress(event: NostrEvent): String? =
            if (event.kind != KIND) null else revokedClaimAddress(NipVa.parse(event))

        /** The same, for a revocation delivered as a NIP-59 rumor. */
        fun revokedClaimAddress(rumor: UnsignedEvent): String? =
            if (rumor.kind != KIND) {
                null
            } else {
                revokedClaimAddress(NipVa.parse(rumor.kind, "", rumor.createdAt, rumor.tags, rumor.content))
            }

        private fun revokedClaimAddress(attestation: NipVa.Attestation?): String? {
            if (attestation == null || !attestation.revoked) return null
            if (attestation.tagValue("type") != TYPE) return null
            val address = attestation.assertionAddress ?: attestation.dTag?.let { addressFromDTag(it) } ?: return null
            val (kind, pubkey, d) = SkativeClaim.parseAddress(address) ?: return null
            if (kind != SkativeClaim.KIND) return null
            return "$kind:${pubkey.normaliseHex()}:$d"
        }

        private fun sameAddress(a: String?, b: String): Boolean {
            if (a == null) return false
            val left = SkativeClaim.parseAddress(a) ?: return false
            val right = SkativeClaim.parseAddress(b) ?: return false
            return left.first == right.first && left.second.hexEquals(right.second) && left.third == right.third
        }

        /**
         * Accepts either d-tag reading -- `assertion:<address>` per the NIP, or
         * `vouch:<address>` -- and returns the address.
         */
        fun addressFromDTag(dTag: String): String? = when {
            dTag.startsWith("${NipVa.TYPE_ASSERTION}:") -> dTag.substringAfter(':')
            dTag.startsWith("$TYPE:") -> dTag.substringAfter(':')
            else -> null
        }?.takeIf { it.isNotEmpty() }

        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    }
}
