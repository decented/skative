package dev.forgesworn.skative.data

import dev.forgesworn.skative.data.db.SponsorshipEntity
import dev.forgesworn.skative.protocol.SponsorAttestation
import dev.forgesworn.skative.protocol.Sponsorship
import dev.forgesworn.skative.protocol.normaliseHex

/**
 * What a device does about the sponsorships it has resolved (decisions-v0.2
 * §17).
 *
 * [dev.forgesworn.skative.protocol.SponsorshipResolver] decides what is
 * *true* -- and, crucially, that a rider's own word never is. This decides
 * what a device does about that answer: which rows to write, which copy of an
 * attestation to keep when the same slot arrives twice, when a brand's own
 * file has gone stale, and which keys are worth putting in a relay filter.
 *
 * Pure, and separate from [SponsorshipRepository], because every one of those
 * four is a rule worth stating without a database or a socket -- and because
 * the one rule that matters most, "a rider's own statement is never displayed
 * as sponsorship", is enforced upstream and nothing here may quietly re-admit
 * it. The tests say so in as many words.
 */
object Sponsorships {

    /** §17: "re-fetched daily by clients that display it." */
    const val WELL_KNOWN_TTL_MS: Long = 24 * 60 * 60 * 1000

    /** As many pubkeys as one `#p` filter should be asked to carry. */
    const val MAX_SUBJECTS: Int = 200

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /**
     * One resolved sponsorship as one row.
     *
     * [proofEventIds] maps a brand id to the event id of the attestation that
     * proved it, where there was one. A well-known listing gets none rather
     * than a made-up one: pointing at an event nobody signed would be the row
     * claiming a signature that does not exist.
     */
    fun rows(
        riderPubkey: String,
        resolved: List<Sponsorship>,
        proofEventIds: Map<String, String>,
        now: Long,
    ): List<SponsorshipEntity> {
        val rider = riderPubkey.trim().takeIf { it.isNotEmpty() }?.normaliseHex() ?: return emptyList()
        return resolved.map { sponsorship ->
            SponsorshipEntity(
                riderPubkey = rider,
                brandId = sponsorship.brandId,
                level = sponsorship.level,
                since = sponsorship.since,
                proof = sponsorship.proof.name,
                proofEventId = proofEventIds[sponsorship.brandId],
                verifiedAt = now,
            )
        }
    }

    /**
     * Whether an incoming attestation replaces the one already in the slot.
     *
     * Addressable replacement, the same rule the spot records and the remote
     * claims use: newest wins, and an equal `created_at` wins too, because a
     * relay re-sending the same event is not a conflict.
     */
    fun replaces(existingCreatedAt: Long?, incomingCreatedAt: Long): Boolean =
        existingCreatedAt == null || incomingCreatedAt >= existingCreatedAt

    /**
     * The slot an attestation occupies: issuer, brand, rider.
     *
     * The issuer is part of it deliberately. A revocation is the *owner*
     * correcting themselves, and NIP-VA revokes by replacement -- so a
     * revocation lands on the slot it revokes only when the same key signed
     * both, and one brand owner can never revoke another's word by
     * publishing an event.
     */
    fun slotOf(attestation: SponsorAttestation, issuerPubkey: String): String =
        "${issuerPubkey.normaliseHex()}|${attestation.brandId.lowercase()}|${attestation.riderPubkey.normaliseHex()}"

    /**
     * Whether a brand's `/.well-known/skative.json` should be read again.
     *
     * §17 has it re-fetched daily by anything that displays it, which is the
     * whole difference between the two proofs: a signed attestation survives
     * the website going down, and a listing in a file stops being true the day
     * the brand stops saying it.
     *
     * A [fetchedAt] in the future -- a clock that has been put back, a row
     * restored from a backup made on another device -- is a reason to fetch
     * rather than to trust the cache until the clock catches up.
     */
    fun needsRefetch(fetchedAt: Long?, now: Long, ttlMs: Long = WELL_KNOWN_TTL_MS): Boolean {
        val at = fetchedAt ?: return true
        if (at > now) return true
        return now - at >= ttlMs
    }

    /**
     * The line a brand adds to its own `/.well-known/skative.json` to say a
     * rider rides for them (§17).
     *
     * Spelled out here rather than in the view model because it is a wire
     * format: it has to parse back through [WellKnownSponsored], and a stray
     * comma or a smart quote in a snippet a rider emails to a brand is a
     * sponsorship that silently never appears.
     */
    fun wellKnownSnippet(pubkeyHex: String, level: String = "am"): String =
        """"sponsored": [{"pubkey": "${pubkeyHex.normaliseHex()}", "level": "$level"}]"""

    /**
     * The requests a brand's page should offer to answer (§17).
     *
     * Pending only -- an approved or ignored one has been dealt with -- and
     * empty for anybody who is not the verified owner. The repository already
     * refuses to *store* a request for a brand this rider does not own, so
     * this is belt and braces: the list is a private inbox, and there should
     * be two independent reasons a stranger never sees one.
     */
    fun pendingRequests(
        rows: List<dev.forgesworn.skative.data.db.SponsorRequestEntity>,
        iAmOwner: Boolean,
    ): List<dev.forgesworn.skative.data.db.SponsorRequestEntity> =
        if (!iAmOwner) emptyList() else rows.filter { it.state == STATE_PENDING }.sortedByDescending { it.createdAt }

    /** The three states a request can be in. */
    const val STATE_PENDING: String = "PENDING"
    const val STATE_APPROVED: String = "APPROVED"
    const val STATE_IGNORED: String = "IGNORED"

    /** The pubkeys worth asking a relay about: real keys, lower-cased, deduplicated, capped. */
    fun subjects(pubkeys: Collection<String>, limit: Int = MAX_SUBJECTS): List<String> =
        pubkeys.map { it.trim() }
            .filter { HEX64.matches(it) }
            .map { it.normaliseHex() }
            .distinct()
            .take(limit)
}
