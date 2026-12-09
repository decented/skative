package dev.forgesworn.skative.protocol

/**
 * What this device can honestly say about one pubkey's support of the project
 * (decisions v0.2 §13, §13a).
 *
 * [totalSats] is cumulative, because §13a says tiers may be introduced later
 * without changing any event: the number is recorded now so the decision can
 * be taken later against real data rather than guessed at now.
 */
data class SupporterStatus(
    val pubkey: String,
    /** Cumulative sats, deduplicated by receipt. */
    val totalSats: Long = 0,
    /** How many distinct verified receipts this device has seen. */
    val receiptCount: Int = 0,
    /** The project key has published a live attestation for this pubkey. */
    val attested: Boolean = false,
    /** The project key has published one and revoked it, or let it expire. */
    val revoked: Boolean = false,
    /** Seconds since the epoch: the newest proof this device holds. */
    val lastSupportedAt: Long? = null,
) {

    /**
     * Whether the badge is shown.
     *
     * The project's attestation wins when there is one, in both directions:
     * present and live is a badge even with no receipts on this relay (which
     * is exactly what the attestation is *for* -- relays drop old events), and
     * present and revoked is no badge even with receipts, because revocation
     * is the only correction the project can issue after the fact.
     *
     * With no attestation at all, a verified receipt is enough. §13a calls
     * that "client-side first" and means it: a rider can check somebody's
     * badge without trusting Skative about anything.
     */
    val isSupporter: Boolean get() = if (revoked) false else attested || receiptCount > 0
}

/**
 * Computing supporter badges from what the relays gave us (§13, §13a).
 *
 * Two independent sources, in a deliberate order.
 *
 * The **receipt** (kind 9735) is the honest one: signed by the payer's
 * Lightning provider, embedding the payer's own signed request, checkable by
 * anybody against the provider's key without trusting Skative. [ZapReceipt]
 * does that check; this groups what survives it by payer.
 *
 * The **attestation** (kind 31000, `dev.skative:supporter`) is the durable
 * one: issued by the project key, addressable so the newest replaces the last,
 * and revocable. It exists because relays drop old receipts and because a
 * badge issued in error has to be withdrawable.
 *
 * Two things this refuses to do, both about not overclaiming:
 *
 * - an attestation signed by anybody but the pinned project key is ignored
 *   entirely. An attestation is worth exactly its signer;
 * - a receipt is only counted for the pubkey that signed the embedded zap
 *   *request*, never the `P` tag alone. The `P` tag is a convenience the
 *   provider echoes; the signature is the fact.
 */
object Supporters {

    /**
     * The badge state for every pubkey either source mentions.
     *
     * @param receipts kind 9735 events, as they arrived. Anything that is not
     *   a valid receipt to [projectPubkey] is dropped silently -- a relay
     *   sending noise is the normal case, not an error.
     * @param attestations kind 31000 events. Only those signed by
     *   [projectPubkey] are read.
     * @param trustedProviderPubkeys the LNURL provider keys the caller will
     *   believe. **Null trusts any signer**, which is the right setting for a
     *   badge that grants nothing and the wrong one for anything that does.
     */
    fun compute(
        receipts: List<NostrEvent>,
        attestations: List<NostrEvent>,
        projectPubkey: String = SkativeProject.PROJECT_PUBKEY_HEX,
        trustedProviderPubkeys: Set<String>? = null,
        now: Long = System.currentTimeMillis() / 1000,
    ): Map<String, SupporterStatus> {
        val verified = receipts
            .mapNotNull { ZapReceipt.verify(it, projectPubkey, trustedProviderPubkeys, now) as? ZapVerdict.Valid }
            .distinctBy { it.receiptId.lowercase() }
            .groupBy { it.payerPubkey.lowercase() }

        // Addressable, so the project's newest word about a business is its
        // only word about it. An older copy off a slower relay must not
        // resurrect a badge that has since been revoked.
        val badged = attestations
            .filter { it.pubkey.hexEquals(projectPubkey) }
            .mapNotNull { event -> SupporterAttestation.parse(event)?.let { it to event.createdAt } }
            .groupBy { it.first.businessPubkey.lowercase() }
            .mapValues { (_, theirs) -> theirs.maxBy { it.second } }

        val everyone = verified.keys + badged.keys
        return everyone.associateWith { pubkey ->
            val theirReceipts = verified[pubkey].orEmpty()
            val attestation = badged[pubkey]?.first
            val live = attestation?.isValid(now)
            SupporterStatus(
                pubkey = pubkey,
                // The attestation's own figure is the project's record and may
                // cover receipts these relays no longer carry, so the larger of
                // the two is the honest cumulative total -- never their sum,
                // which would count the same payment twice.
                totalSats = maxOf(
                    ZapReceipt.totalSats(theirReceipts),
                    attestation?.amountSats?.takeIf { live == true } ?: 0,
                ),
                receiptCount = theirReceipts.size,
                attested = live == true,
                revoked = attestation != null && live == false,
                lastSupportedAt = theirReceipts.maxOfOrNull { it.createdAt },
            )
        }
    }

    /**
     * Whether a claimed business listing should carry the "Cheapskate" label
     * (§13).
     *
     * Three conditions, and every one of them narrows it further:
     *
     * - the listing has a **verified owner**. An unclaimed seeded entry has
     *   nobody to be rude to, and labelling one would be labelling a shop that
     *   has never heard of us;
     * - that owner has **no support**;
     * - and it is a *business*. Riders are never labelled -- §14 extends the
     *   badge to riders and explicitly does not extend the insult.
     *
     * It is a joke, and the narrowness is what keeps it one.
     */
    fun isCheapskate(
        verifiedOwnerPubkeys: Collection<String>,
        supporters: Map<String, SupporterStatus>,
    ): Boolean {
        if (verifiedOwnerPubkeys.isEmpty()) return false
        return verifiedOwnerPubkeys.none { owner ->
            supporters[owner.lowercase()]?.isSupporter == true
        }
    }
}
