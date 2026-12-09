package dev.forgesworn.skative.data

import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SupporterEntity
import dev.forgesworn.skative.data.db.splitModifiers
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SkativeProject
import dev.forgesworn.skative.protocol.SupporterAttestation
import dev.forgesworn.skative.protocol.SupporterStatus
import dev.forgesworn.skative.protocol.Supporters
import dev.forgesworn.skative.protocol.ZapReceipt
import dev.forgesworn.skative.protocol.ZapVerdict
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The supporter badge, as this device holds it (decisions-v0.2 §13, §13a).
 *
 * Two shapes of evidence arrive from the relays and both are checked before
 * anything is written: a kind 9735 goes through [ZapReceipt.verify], which
 * checks two signatures and cross-checks the amount against the invoice, and a
 * kind 31000 is read only when the pinned project key signed it. Nothing here
 * takes anybody's word for a badge.
 *
 * The `supporters` table is a **cache of that computation**, kept because a
 * list of forty shops must not re-verify forty signatures on every
 * recomposition. It accumulates: the receipt ids already counted are stored so
 * the same payment arriving from three relays -- or from a second sync a week
 * later -- is one payment.
 *
 * When [SkativeProject.isConfigured] is false, every write here is a no-op and
 * every read is empty. An unconfigured build has no project key to bind a
 * receipt to, so a badge would mean nothing, and §13's "no advertising" cuts
 * both ways: nothing nags either.
 */
class SupportRepository(
    private val db: SkativeDatabase,
    /**
     * The project's Lightning provider key, as this device last learned it, or
     * null while it is unknown. §13a leaves the provider to the owner's
     * choice, so it cannot be compiled in; it is declared by the project's own
     * LNURL-pay endpoint as `nostrPubkey`.
     */
    private val providerKey: suspend () -> String? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val lock = Mutex()

    /** Every badge this device holds, keyed by lower-case pubkey. */
    fun observeSupporters(): Flow<Map<String, SupporterStatus>> =
        db.supporterDao().observeAll().map { rows -> rows.associate { it.pubkey to it.toStatus() } }

    fun observeSupporter(pubkey: String): Flow<SupporterStatus?> =
        db.supporterDao().observeOne(pubkey.lowercase()).map { it?.toStatus() }

    suspend fun supporter(pubkey: String): SupporterStatus? =
        db.supporterDao().byPubkey(pubkey.lowercase())?.toStatus()

    /**
     * One kind 9735 off a relay.
     *
     * Verified against the project key before anything is written, and folded
     * into whatever this device already counted for that payer. A receipt id
     * already in the row adds nothing, which is what makes the total
     * cumulative rather than multiplied by the number of relays.
     */
    suspend fun ingestReceipt(event: NostrEvent) {
        // Only the project's own Lightning provider knows an invoice was
        // paid, so only its signature turns a receipt into a badge. Until this
        // device has learned that key from the project's LNURL-pay endpoint,
        // a receipt proves nothing and nothing is written -- see [SupportTrust].
        val trusted = SupportTrust.forReceipt(SkativeProject.isConfigured, providerKey())
            as? SupportTrust.Decision.Verify ?: return
        val verdict = ZapReceipt.verify(
            receipt = event,
            expectedRecipientPubkey = SkativeProject.PROJECT_PUBKEY_HEX,
            trustedProviderPubkeys = trusted.pubkeys,
            now = now() / 1000,
        ) as? ZapVerdict.Valid ?: return

        lock.withLock {
            val existing = db.supporterDao().byPubkey(verdict.payerPubkey)
            val counted = splitModifiers(existing?.receiptIds.orEmpty()).toMutableSet()
            if (!counted.add(verdict.receiptId)) return@withLock
            db.supporterDao().upsert(
                (existing ?: SupporterEntity(pubkey = verdict.payerPubkey)).copy(
                    receiptIds = counted.joinToString(","),
                    receiptSats = (existing?.receiptSats ?: 0) + verdict.amountSats,
                    lastSupportedAt = maxOf(existing?.lastSupportedAt ?: 0, verdict.createdAt),
                    updatedAt = now(),
                ),
            )
        }
    }

    /**
     * One kind 31000 off a relay.
     *
     * Only the project key's word counts, and only its newest word: an older
     * copy off a slower relay must not resurrect a badge that has since been
     * revoked.
     */
    suspend fun ingestAttestation(event: NostrEvent) {
        // Not gated on the provider key: this is signed by a key already
        // compiled in, and §13a's whole point is that the project's own
        // attestation lets a badge survive relays dropping old receipts.
        if (!SupportTrust.attestationsCount(SkativeProject.isConfigured, providerPubkey = null)) return
        if (!SkativeProject.isProjectKey(event.pubkey)) return
        val badge = SupporterAttestation.parse(event) ?: return
        val live = badge.isValid(now() / 1000)

        lock.withLock {
            val existing = db.supporterDao().byPubkey(badge.businessPubkey)
            if (existing != null && (existing.attestationAt ?: 0) > event.createdAt) return@withLock
            db.supporterDao().upsert(
                (existing ?: SupporterEntity(pubkey = badge.businessPubkey)).copy(
                    attested = live,
                    revoked = !live,
                    attestedSats = badge.amountSats,
                    attestationAt = event.createdAt,
                    updatedAt = now(),
                ),
            )
        }
    }

    /**
     * Whether a claimed listing gets the "Cheapskate" label (§13).
     *
     * Delegated whole to [Supporters.isCheapskate] so the three conditions --
     * a verified owner, no support, a business -- live in one place and the
     * joke cannot quietly widen.
     */
    fun isCheapskate(ownerPubkeys: Collection<String>, supporters: Map<String, SupporterStatus>): Boolean =
        SkativeProject.isConfigured && Supporters.isCheapskate(ownerPubkeys, supporters)

    private fun SupporterEntity.toStatus(): SupporterStatus {
        val ids = splitModifiers(receiptIds)
        return SupporterStatus(
            pubkey = pubkey,
            // The project's own figure may cover receipts these relays have
            // dropped, so the larger of the two is honest; adding them would
            // count the same payment twice.
            totalSats = maxOf(receiptSats, attestedSats?.takeIf { attested } ?: 0),
            receiptCount = ids.size,
            attested = attested,
            revoked = revoked,
            lastSupportedAt = lastSupportedAt,
        )
    }
}


/**
 * Whose signature turns a payment into a badge (§13a).
 *
 * A zap receipt is only as good as the key that signed it: only the recipient's
 * Lightning provider knows the invoice was ever paid. Verifying with "any
 * signer" means anybody can mint a kind 9735 naming the project, embed a real
 * signed zap request of their own, quote a bolt11 for a figure they never paid,
 * and wear the badge.
 *
 * The provider key cannot be compiled in -- §13a leaves the provider to the
 * owner's choice -- so it comes from the one place that can name it without a
 * second pinned key: the project's own LNURL-pay endpoint, which declares it as
 * `nostrPubkey`. Until this device has fetched that, receipts grant nothing.
 * Attestations from the project key are unaffected, because that key *is*
 * compiled in and §13a wants the badge to outlive dropped receipts.
 *
 * Pure, so the answer to "what does this device do before it has met the
 * provider" is readable without a network.
 */
object SupportTrust {

    /** What may be done with a receipt right now. */
    sealed interface Decision {
        /** No project key or address: support is not set up at all. */
        data object NotConfigured : Decision

        /** Configured, but the provider that witnesses payments is not known yet. */
        data object NoProviderKey : Decision

        /** Verify against exactly these keys, and no others. */
        data class Verify(val pubkeys: Set<String>) : Decision
    }

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    fun forReceipt(configured: Boolean, providerPubkey: String?): Decision {
        if (!configured) return Decision.NotConfigured
        val key = providerPubkey?.trim()?.lowercase()
            ?.takeIf { HEX_64.matches(it) && it.any { c -> c != '0' } }
            ?: return Decision.NoProviderKey
        return Decision.Verify(setOf(key))
    }

    /**
     * Whether a kind 31000 from the project key may be believed.
     *
     * [providerPubkey] is taken and deliberately ignored, so the asymmetry is
     * visible at every call site: the project key is compiled in, and §13a
     * wants its attestation to keep a badge alive when relays have dropped the
     * receipts behind it. Waiting on a provider nobody has resolved would
     * defeat exactly that.
     */
    @Suppress("UNUSED_PARAMETER")
    fun attestationsCount(configured: Boolean, providerPubkey: String?): Boolean = configured
}
