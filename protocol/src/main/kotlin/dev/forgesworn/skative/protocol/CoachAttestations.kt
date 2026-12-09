package dev.forgesworn.skative.protocol

/**
 * The four things somebody else can say about a coach (decisions-v0.2 §21d).
 *
 * All four are kind 31000 NIP-VA, all four are revocable by re-publishing the
 * same `d` with `status` = `revoked`, and **none of them is a certificate**.
 * What makes them worth anything is entirely who signed them, which is why not
 * one of these types carries the issuer in a tag: the issuer is the event's
 * `pubkey`, filled in only by [parse], and a second copy in a tag is a copy
 * that can disagree with the signature.
 *
 * - [CoachesAt] — the **venue's** word that a coach works there. Only counted
 *   when the signer is a verified owner of that spot (§12).
 * - [CoachedBy] — a **rider's** word that they were coached. Counted, never
 *   named to strangers.
 * - [CoachQualification] and [CoachDbs] — the **pinned verifier's** word that
 *   they have seen a certificate. §21d: "Never self-declared: a listing shows
 *   a qualification or a DBS only from the verifier, or nothing." Nothing in
 *   this file decides that; [SkativeVerifiers] does, and the resolver in
 *   `core` asks it.
 *
 * The last two are issued by `tools/verify/verify.mjs`, and their tag shapes
 * here match `tools/verify/builders.mjs` tag for tag. Two of those tags are
 * load-bearing and easy to get wrong:
 *
 * - expiry travels as **`expiration`, unix seconds** (NIP-40), because that is
 *   the only expiry [NipVa] reads. The human `expires` date is published
 *   beside it and nothing acts on it;
 * - withdrawal travels as a **re-published record with `status` = `revoked`**,
 *   not as a kind 5. A deletion asks relays to forget an event; it does not
 *   tell a device that has already stored it to stop believing it.
 */
object CoachAttestations {

    /** The venue saying a coach works there (§21d). */
    const val TYPE_COACHES_AT: String = "dev.skative:coaches-at"

    /** A rider saying they were coached (§21d). */
    const val TYPE_COACHED_BY: String = "dev.skative:coached-by"

    /** The verifier saying they have seen an award (§21d). */
    const val TYPE_QUALIFIED: String = "dev.skative:qualified"

    /** The verifier saying they have seen a DBS certificate and its date (§21d). */
    const val TYPE_DBS: String = "dev.skative:dbs"

    /** All four, for the `#l` a relay filter narrows on. */
    val TYPES: List<String> = listOf(TYPE_COACHES_AT, TYPE_COACHED_BY, TYPE_QUALIFIED, TYPE_DBS)

    /** The two only a pinned verifier may be believed about (§21d). */
    val VERIFIER_ONLY_TYPES: List<String> = listOf(TYPE_QUALIFIED, TYPE_DBS)

    /** Which of the four a kind 31000 is, or null when it is none of them. */
    fun typeOf(attestation: NipVa.Attestation?): String? =
        attestation?.tagValue("type")?.takeIf { it in TYPES }

    /** Which of the four an event is, or null. Never throws. */
    fun typeOf(event: NostrEvent): String? =
        if (event.kind != NipVa.KIND) null else typeOf(NipVa.parse(event))

    internal val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** `YYYY-MM-DD`, the only date shape either verifier attestation carries. */
    internal val DATE = Regex("^\\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\\d|3[01])$")
}

/**
 * "This coach works here", signed by the venue (decisions-v0.2 §21d).
 *
 * Issued by a **verified owner of the spot**, not by the coach: that is the
 * whole content of it. "Not employment" -- a public park's verified owner, or
 * a shop that hosts sessions, can say it about somebody they do not pay.
 *
 * The `d` tag is `dev.skative:coaches-at:<spot>:<coach>`, so addressable
 * semantics give one live statement per venue-and-coach pair: a park with six
 * coaches has six slots, and a park that changes its mind replaces its own
 * last word rather than publishing a second, contradictory one.
 *
 * [issuerPubkey] is null on a record built here, because nothing has signed it
 * yet, and a null issuer never resolves to anything displayed.
 */
data class CoachesAt(
    /** The `p` tag: the coach, lower-case hex. */
    val coachPubkey: String,
    /** The `spot` tag: where. */
    val spotId: String,
    /** `status` = `revoked`. NIP-VA revokes by replacement, never by deletion. */
    val revoked: Boolean = false,
    val reason: String? = null,
    /** Free text, which is the event content. */
    val note: String = "",
    /** Who signed it. Filled only by [parse], from the event's own `pubkey`. */
    val issuerPubkey: String? = null,
) {

    fun dTag(): String = "${CoachAttestations.TYPE_COACHES_AT}:$spotId:${coachPubkey.normaliseHex()}"

    fun address(issuer: String): String = "${NipVa.KIND}:${issuer.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", CoachAttestations.TYPE_COACHES_AT))
        add(listOf("p", coachPubkey.normaliseHex()))
        add(listOf("spot", spotId))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", CoachAttestations.TYPE_COACHES_AT, NipVa.LABEL_NAMESPACE))
        if (revoked) {
            add(listOf("status", NipVa.STATUS_REVOKED))
            reason?.takeIf { it.isNotBlank() }?.let { add(listOf("reason", it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        fun parse(event: NostrEvent): CoachesAt? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event), event.pubkey)

        fun parse(attestation: NipVa.Attestation?, issuerPubkey: String? = null): CoachesAt? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != CoachAttestations.TYPE_COACHES_AT) return null
            val spot = attestation.tagValue("spot")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val coach = attestation.subject?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex()
                ?: return null
            // A `d` naming a different pair from the tags would let one venue's
            // statement occupy another's slot, which is how a record about
            // Asylum ends up displayed on Rampworx's page.
            val slot = attestation.dTag
            if (slot != null && !slot.equals("${CoachAttestations.TYPE_COACHES_AT}:$spot:$coach", ignoreCase = true)) {
                return null
            }
            return CoachesAt(
                coachPubkey = coach,
                spotId = spot,
                revoked = attestation.revoked,
                reason = attestation.reason,
                note = attestation.content,
                issuerPubkey = issuerPubkey?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex(),
            )
        }
    }
}

/**
 * "This coach coached me, here", signed by the rider (decisions-v0.2 §21d).
 *
 * Shown as a count -- "coached 14 riders here" -- and by name only to friends,
 * because a list of everybody who has had a lesson is a list of children in
 * some cases, and Skative does not publish one.
 *
 * The `d` tag is `dev.skative:coached-by:<coach>:<spot>`, so one rider has one
 * live statement per coach and place: a rider who takes ten lessons at the
 * same park counts once, which is the honest reading of "coached N riders".
 */
data class CoachedBy(
    /** The `p` tag: the coach, lower-case hex. */
    val coachPubkey: String,
    /** The `spot` tag: where the lesson was. */
    val spotId: String,
    val revoked: Boolean = false,
    val reason: String? = null,
    /** Free text, which is the event content. */
    val note: String = "",
    /** Who signed it -- the rider. Filled only by [parse]. */
    val issuerPubkey: String? = null,
) {

    fun dTag(): String = "${CoachAttestations.TYPE_COACHED_BY}:${coachPubkey.normaliseHex()}:$spotId"

    fun address(issuer: String): String = "${NipVa.KIND}:${issuer.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", CoachAttestations.TYPE_COACHED_BY))
        add(listOf("p", coachPubkey.normaliseHex()))
        add(listOf("spot", spotId))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", CoachAttestations.TYPE_COACHED_BY, NipVa.LABEL_NAMESPACE))
        if (revoked) {
            add(listOf("status", NipVa.STATUS_REVOKED))
            reason?.takeIf { it.isNotBlank() }?.let { add(listOf("reason", it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        fun parse(event: NostrEvent): CoachedBy? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event), event.pubkey)

        fun parse(attestation: NipVa.Attestation?, issuerPubkey: String? = null): CoachedBy? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != CoachAttestations.TYPE_COACHED_BY) return null
            val spot = attestation.tagValue("spot")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val coach = attestation.subject?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex()
                ?: return null
            val slot = attestation.dTag
            if (slot != null && !slot.equals("${CoachAttestations.TYPE_COACHED_BY}:$coach:$spot", ignoreCase = true)) {
                return null
            }
            return CoachedBy(
                coachPubkey = coach,
                spotId = spot,
                revoked = attestation.revoked,
                reason = attestation.reason,
                note = attestation.content,
                issuerPubkey = issuerPubkey?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex(),
            )
        }
    }
}

/**
 * "I have seen this coach's certificate" (decisions-v0.2 §21d, §21e).
 *
 * Issued **only** by a pinned verifier key ([SkativeVerifiers]), by hand, from
 * `tools/verify/verify.mjs qualified`, after the owner has looked at the
 * award itself. The `content` says what was checked and when, and travels with
 * the record, so anyone reading it later can see what standard it was issued
 * to.
 *
 * Never self-declared. A coach publishing this about themselves parses
 * perfectly well and is displayed by nothing: the check is the resolver's, and
 * it is a check on the signer.
 *
 * [expiration] is NIP-40's, in unix seconds, and is the one the app acts on.
 * [expires] is the same day written out for a human reading the raw event.
 */
data class CoachQualification(
    /** The `p` tag: the coach, lower-case hex. */
    val coachPubkey: String,
    /** The awarding body: Skateboard GB, British Cycling. */
    val body: String,
    val level: String,
    /** NIP-40 `expiration`, unix seconds. Null when the award does not lapse. */
    val expiration: Long? = null,
    /** The human `expires`, `YYYY-MM-DD`. Display only; [expiration] is what expires. */
    val expires: String? = null,
    val revoked: Boolean = false,
    val reason: String? = null,
    /** What the verifier checked, and when. The event content. */
    val checked: String = "",
    /** Who signed it. Filled only by [parse]; a null issuer is never displayed. */
    val issuerPubkey: String? = null,
) {

    fun dTag(): String = "${CoachAttestations.TYPE_QUALIFIED}:${coachPubkey.normaliseHex()}"

    /**
     * Whether the award still stands at [nowSeconds].
     *
     * Revocation first, as NIP-VA requires, then expiry. What is *not* here is
     * whether the issuer is a pinned verifier -- that is the resolver's, and
     * folding it in would make it possible to forget.
     */
    fun isValid(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = when {
        revoked -> false
        expiration != null && expiration <= nowSeconds -> false
        else -> true
    }

    /** The tags `tools/verify/builders.mjs` writes, in the order it writes them. */
    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", CoachAttestations.TYPE_QUALIFIED))
        add(listOf("p", coachPubkey.normaliseHex()))
        add(listOf("body", body))
        add(listOf("level", level))
        expiration?.let { add(listOf("expiration", it.toString())) }
        expires?.takeIf { CoachAttestations.DATE.matches(it) }?.let { add(listOf("expires", it)) }
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", CoachAttestations.TYPE_QUALIFIED, NipVa.LABEL_NAMESPACE))
        if (revoked) {
            add(listOf("status", NipVa.STATUS_REVOKED))
            reason?.takeIf { it.isNotBlank() }?.let { add(listOf("reason", it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = checked)

    companion object {
        fun parse(event: NostrEvent): CoachQualification? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event), event.pubkey)

        fun parse(attestation: NipVa.Attestation?, issuerPubkey: String? = null): CoachQualification? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != CoachAttestations.TYPE_QUALIFIED) return null
            val coach = attestation.subject?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex()
                ?: return null
            val body = attestation.tagValue("body")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val level = attestation.tagValue("level")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val slot = attestation.dTag
            if (slot != null && !slot.equals("${CoachAttestations.TYPE_QUALIFIED}:$coach", ignoreCase = true)) {
                return null
            }
            return CoachQualification(
                coachPubkey = coach,
                body = body,
                level = level,
                // Through NipVa, so there is one reader of NIP-40 in this
                // module rather than a second one that could drift from it.
                expiration = attestation.expiration,
                expires = attestation.tagValue("expires")?.takeIf { CoachAttestations.DATE.matches(it) },
                revoked = attestation.revoked,
                reason = attestation.reason,
                checked = attestation.content,
                issuerPubkey = issuerPubkey?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex(),
            )
        }
    }
}

/**
 * "I have seen this coach's DBS certificate, dated" (decisions-v0.2 §21d).
 *
 * Date only. No body, no level, no expiry: §21d is explicit about it, and the
 * reason is that a DBS check is a photograph of one day and everything else a
 * listing might say about it would be an inference. Like [CoachQualification],
 * issued only by a pinned verifier and displayed only from one.
 */
data class CoachDbs(
    /** The `p` tag: the coach, lower-case hex. */
    val coachPubkey: String,
    /** The `date` tag, `YYYY-MM-DD`: when the certificate the verifier saw was issued. */
    val date: String,
    val revoked: Boolean = false,
    val reason: String? = null,
    /** What the verifier checked, and when. The event content. */
    val checked: String = "",
    val issuerPubkey: String? = null,
) {

    fun dTag(): String = "${CoachAttestations.TYPE_DBS}:${coachPubkey.normaliseHex()}"

    fun isValid(): Boolean = !revoked

    /** The tags `tools/verify/builders.mjs` writes, in the order it writes them. */
    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", CoachAttestations.TYPE_DBS))
        add(listOf("p", coachPubkey.normaliseHex()))
        add(listOf("date", date))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", CoachAttestations.TYPE_DBS, NipVa.LABEL_NAMESPACE))
        if (revoked) {
            add(listOf("status", NipVa.STATUS_REVOKED))
            reason?.takeIf { it.isNotBlank() }?.let { add(listOf("reason", it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = checked)

    companion object {
        fun parse(event: NostrEvent): CoachDbs? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event), event.pubkey)

        fun parse(attestation: NipVa.Attestation?, issuerPubkey: String? = null): CoachDbs? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != CoachAttestations.TYPE_DBS) return null
            val coach = attestation.subject?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex()
                ?: return null
            // A DBS with an unreadable date is a DBS the screen cannot state,
            // and "DBS checked" with no date is exactly the vague reassurance
            // §21d refuses to print.
            val date = attestation.tagValue("date")?.trim()?.takeIf { CoachAttestations.DATE.matches(it) }
                ?: return null
            val slot = attestation.dTag
            if (slot != null && !slot.equals("${CoachAttestations.TYPE_DBS}:$coach", ignoreCase = true)) return null
            return CoachDbs(
                coachPubkey = coach,
                date = date,
                revoked = attestation.revoked,
                reason = attestation.reason,
                checked = attestation.content,
                issuerPubkey = issuerPubkey?.takeIf { CoachAttestations.HEX64.matches(it) }?.normaliseHex(),
            )
        }
    }
}
