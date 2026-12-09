package dev.forgesworn.skative.protocol

/**
 * NIP-VA (kind 31000 attestations), the generic layer.
 *
 * Skative uses exactly one attestation type -- the vouch, in [Vouch] -- but
 * parses the generic form, because a claim's attestations arrive from relays
 * and may have been written by any client that speaks the NIP. This object is
 * checked against the reference vectors from `nostr-attestations`.
 *
 * Two shapes exist. **Assertion-first**: the subject publishes their own claim
 * and the attestor references it with an `e`/`a` tag carrying the `assertion`
 * marker; the type is inherited from what is referenced. **Direct claim**: the
 * attestor originates the statement and names a `type`. Skative's vouches are
 * assertion-first over a kind 30580 claim, with an explicit `type` for
 * relay-side filtering -- the NIP's hybrid form.
 */
object NipVa {

    const val KIND: Int = SkativeKinds.VOUCH

    /** The `assertion` marker, at index 3 of an `e` or `a` tag. */
    const val ASSERTION_MARKER: String = "assertion"

    /** The NIP-32 label namespace attestations are discoverable under. */
    const val LABEL_NAMESPACE: String = "nip-va"

    /**
     * The type inherited by a pure assertion-first attestation, and the one
     * value a `type` tag may never carry.
     */
    const val TYPE_ASSERTION: String = "assertion"

    const val STATUS_REVOKED: String = "revoked"

    /** One parsed kind 31000 event. */
    data class Attestation(
        val kind: Int,
        val pubkey: String,
        val createdAt: Long,
        /** The `type` tag, or [TYPE_ASSERTION] when the type is inherited. */
        val type: String,
        /** The `d` tag's portion after the first colon, or null if it has none. */
        val identifier: String?,
        /** The `p` tag: absent for a self-declaration. */
        val subject: String?,
        /** The event id referenced with the `assertion` marker, if any. */
        val assertionId: String? = null,
        /** The addressable coordinate referenced with the `assertion` marker, if any. */
        val assertionAddress: String? = null,
        /** The relay hint on whichever assertion reference is present. */
        val assertionRelay: String? = null,
        val summary: String? = null,
        val expiration: Long? = null,
        val validFrom: Long? = null,
        val validTo: Long? = null,
        val request: String? = null,
        val schema: String? = null,
        val occurredAt: Long? = null,
        val revoked: Boolean = false,
        val reason: String? = null,
        val tags: List<List<String>> = emptyList(),
        val content: String = "",
    ) {
        /** The `d` tag as published. */
        val dTag: String? get() = tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)

        fun tagValue(name: String): String? = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

        /**
         * Whether the record conforms to the NIP well enough to be acted on.
         *
         * Separate from parsing on purpose: a client should still be able to
         * display a nonconformant attestation, and refusing to parse it would
         * make that impossible.
         */
        fun isValid(): Boolean = when {
            kind != KIND -> false
            dTag.isNullOrEmpty() -> false
            // `assertion` is reserved: it is what an inherited type is called,
            // so declaring it explicitly says nothing and hides the real type.
            tagValue("type") == TYPE_ASSERTION -> false
            tagValue("type")?.let { !isWellFormedType(it) } == true -> false
            // Either a declared type or something to inherit one from.
            tagValue("type") == null && assertionId == null && assertionAddress == null -> false
            assertionId != null && assertionAddress != null -> false
            validFrom != null && validTo != null && validTo <= validFrom -> false
            else -> true
        }

        /** Whether this attestation is live at [nowSeconds]. */
        fun isActive(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = when {
            revoked -> false
            expiration != null && expiration <= nowSeconds -> false
            validFrom != null && nowSeconds < validFrom -> false
            validTo != null && nowSeconds >= validTo -> false
            else -> true
        }
    }

    /** Parses a signed attestation. Returns null for a non-31000 event; never throws. */
    fun parse(event: NostrEvent): Attestation? =
        if (event.kind != KIND) null else parse(event.kind, event.pubkey, event.createdAt, event.tags, event.content)

    fun parse(kind: Int, pubkey: String, createdAt: Long, tags: List<List<String>>, content: String): Attestation? = try {
        fun first(name: String): String? = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
        fun number(name: String): Long? = first(name)?.toLongOrNull()

        val assertionTag = tags.firstOrNull {
            (it.getOrNull(0) == "e" || it.getOrNull(0) == "a") && it.getOrNull(3) == ASSERTION_MARKER
        }
        val d = first("d")

        Attestation(
            kind = kind,
            pubkey = pubkey,
            createdAt = createdAt,
            type = first("type") ?: TYPE_ASSERTION,
            // The d tag is `<type>:<identifier>` or `assertion:<ref>`; the first
            // colon is the delimiter and the rest, colons and all, is the
            // identifier. A d tag with no colon has no identifier at all.
            identifier = d?.substringAfter(':', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() },
            subject = first("p"),
            assertionId = assertionTag?.takeIf { it[0] == "e" }?.getOrNull(1),
            assertionAddress = assertionTag?.takeIf { it[0] == "a" }?.getOrNull(1),
            assertionRelay = assertionTag?.getOrNull(2)?.takeIf { it.isNotEmpty() },
            summary = first("summary"),
            expiration = number("expiration"),
            validFrom = number("valid_from"),
            validTo = number("valid_to"),
            request = first("request"),
            schema = first("schema"),
            occurredAt = number("occurred_at"),
            revoked = first("status") == STATUS_REVOKED,
            reason = first("reason"),
            tags = tags,
            content = content,
        )
    } catch (_: Exception) {
        null
    }

    /**
     * Whether a `type` tag is one NIP-VA allows.
     *
     * Two shapes are legal. An **unprefixed** type is shared vocabulary --
     * `vouch`, `ownership` -- and is what most attestations carry. A
     * **namespaced** type, `<namespace>:<name>`, is what a client defines for
     * itself, which is what Skative's supporter badge
     * ([SupporterAttestation.TYPE], `dev.skative:supporter`) is.
     *
     * This used to refuse any colon at all, which made every badge this app
     * issues nonconformant by its own reckoning while the NIP was asking for
     * exactly that spelling. What is genuinely reserved is [TYPE_ASSERTION],
     * because it is the name of an *inherited* type: declaring it says nothing
     * and hides the real one. So it is refused as a whole type and as a
     * namespace, and beyond that a namespaced type has to be two non-empty
     * halves and no more -- `dev:skative:supporter` is not a namespace and a
     * name, it is somebody guessing.
     */
    fun isWellFormedType(type: String): Boolean {
        if (type.isEmpty() || type == TYPE_ASSERTION) return false
        if (!type.contains(':')) return true
        val parts = type.split(':')
        if (parts.size != 2) return false
        if (parts[0].isEmpty() || parts[1].isEmpty()) return false
        return parts[0] != TYPE_ASSERTION
    }

    /** The `d` tag for an assertion-first attestation over [reference]. */
    fun assertionDTag(reference: String): String = "$TYPE_ASSERTION:$reference"

    /** The `a` tag with the assertion marker, positionally aligned per NIP-10. */
    fun assertionATag(address: String, relayHint: String? = null): List<String> =
        listOf("a", address, relayHint.orEmpty(), ASSERTION_MARKER)

    /** The `e` tag with the assertion marker. */
    fun assertionETag(eventId: String, relayHint: String? = null): List<String> =
        listOf("e", eventId, relayHint.orEmpty(), ASSERTION_MARKER)
}
