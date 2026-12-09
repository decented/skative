package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The supporter badge, from receipts and from the project's own word
 * (decisions v0.2 §13, §13a).
 *
 * Real keys throughout: a payer, a Lightning provider, the project, and a
 * stranger pretending to be the project. Signatures are the whole point of
 * this computation, so a test that faked them would be testing nothing.
 */
class SupportersTest {

    private val shop = LocalSigner("3".repeat(63) + "1")
    private val rider = LocalSigner("7".repeat(63) + "1")
    private val provider = LocalSigner("4".repeat(63) + "1")
    private val project = LocalSigner("5".repeat(63) + "1")
    private val impostor = LocalSigner("6".repeat(63) + "1")

    private val now = 1_800_000_000L

    /** 210 nBTC: 21_000 msat, 21 sats. */
    private val invoice21 = "lnbc210n1pcheque0deadbeef"

    /** 50 uBTC: 5_000_000 msat, 5_000 sats. */
    private val invoice5k = "lnbc50u1pcheque0deadbeef"

    private fun receipt(
        payer: LocalSigner,
        bolt11: String = invoice21,
        recipient: LocalSigner = project,
        at: Long = now - 100,
    ): NostrEvent {
        val request = payer.signBlocking(
            ZapRequest(
                payerPubkey = payer.pubkeyHex,
                recipientPubkey = recipient.pubkeyHex,
                amountMsat = Bolt11.millisats(bolt11),
                relays = listOf("wss://relay.example"),
            ).toUnsigned(at - 30),
        )
        return provider.signBlocking(
            ZapReceipt(
                recipientPubkey = recipient.pubkeyHex,
                payerPubkey = payer.pubkeyHex,
                bolt11 = bolt11,
                description = request.toCompactJson(),
            ).toUnsigned(at),
        )
    }

    private fun badge(
        subject: LocalSigner,
        issuer: LocalSigner = project,
        amountSats: Long? = null,
        revoked: Boolean = false,
        expiration: Long? = null,
        at: Long = now - 50,
    ): NostrEvent = issuer.signBlocking(
        SupporterAttestation(
            businessPubkey = subject.pubkeyHex,
            amountSats = amountSats,
            revoked = revoked,
            expiration = expiration,
        ).toUnsigned(at),
    )

    private fun compute(
        receipts: List<NostrEvent> = emptyList(),
        attestations: List<NostrEvent> = emptyList(),
        trusted: Set<String>? = setOf(provider.pubkeyHex),
    ) = Supporters.compute(receipts, attestations, project.pubkeyHex, trusted, now)

    @Test
    fun `one verified receipt is a badge, with its sats recorded`() {
        val status = compute(receipts = listOf(receipt(shop))).getValue(shop.pubkeyHex)
        assertTrue(status.isSupporter)
        assertEquals(21, status.totalSats)
        assertEquals(1, status.receiptCount)
        assertFalse(status.attested)
    }

    @Test
    fun `receipts add up, grouped by whoever signed the request`() {
        val statuses = compute(
            receipts = listOf(receipt(shop), receipt(shop, invoice5k), receipt(rider)),
        )
        assertEquals(5_021, statuses.getValue(shop.pubkeyHex).totalSats)
        assertEquals(2, statuses.getValue(shop.pubkeyHex).receiptCount)
        assertEquals(21, statuses.getValue(rider.pubkeyHex).totalSats)
    }

    @Test
    fun `the same receipt off three relays is one payment`() {
        val one = receipt(shop)
        val status = compute(receipts = listOf(one, one, one)).getValue(shop.pubkeyHex)
        assertEquals(21, status.totalSats)
        assertEquals(1, status.receiptCount)
    }

    @Test
    fun `a receipt to somebody else's key is not support of this project`() {
        assertTrue(compute(receipts = listOf(receipt(shop, recipient = impostor))).isEmpty())
    }

    @Test
    fun `a receipt from an untrusted provider is not counted when the caller named the trusted set`() {
        val fromNobody = impostor.signBlocking(
            ZapReceipt(
                recipientPubkey = project.pubkeyHex,
                payerPubkey = shop.pubkeyHex,
                bolt11 = invoice21,
                description = shop.signBlocking(
                    ZapRequest(
                        payerPubkey = shop.pubkeyHex,
                        recipientPubkey = project.pubkeyHex,
                        amountMsat = 21_000,
                    ).toUnsigned(now - 130),
                ).toCompactJson(),
            ).toUnsigned(now - 100),
        )
        assertTrue(compute(receipts = listOf(fromNobody)).isEmpty())
        // ...and with no trusted set named, it counts, which is the honest
        // reading of "null trusts any signer" for a badge that grants nothing.
        assertTrue(compute(receipts = listOf(fromNobody), trusted = null).getValue(shop.pubkeyHex).isSupporter)
    }

    @Test
    fun `the project's attestation is a badge on its own, because relays drop old receipts`() {
        val status = compute(attestations = listOf(badge(shop, amountSats = 21_000))).getValue(shop.pubkeyHex)
        assertTrue(status.isSupporter)
        assertTrue(status.attested)
        assertEquals(0, status.receiptCount)
        assertEquals(21_000, status.totalSats)
    }

    @Test
    fun `an attestation from anybody but the project key is ignored entirely`() {
        assertTrue(compute(attestations = listOf(badge(shop, issuer = impostor))).isEmpty())
    }

    @Test
    fun `a revoked attestation takes the badge away even when the receipts are still there`() {
        val status = compute(
            receipts = listOf(receipt(shop)),
            attestations = listOf(badge(shop, revoked = true)),
        ).getValue(shop.pubkeyHex)
        assertFalse(status.isSupporter)
        assertTrue(status.revoked)
        assertEquals(1, status.receiptCount, "the receipts are still recorded; only the badge is withdrawn")
    }

    @Test
    fun `the newest attestation wins, so a revocation is not undone by an older copy`() {
        val statuses = compute(
            attestations = listOf(
                badge(shop, amountSats = 21_000, at = now - 500),
                badge(shop, revoked = true, at = now - 50),
            ),
        )
        assertFalse(statuses.getValue(shop.pubkeyHex).isSupporter)
    }

    @Test
    fun `a reinstated badge beats the revocation that came before it`() {
        val statuses = compute(
            attestations = listOf(
                badge(shop, revoked = true, at = now - 500),
                badge(shop, amountSats = 100, at = now - 50),
            ),
        )
        assertTrue(statuses.getValue(shop.pubkeyHex).isSupporter)
    }

    @Test
    fun `an expired attestation is not a badge`() {
        val statuses = compute(attestations = listOf(badge(shop, expiration = now - 1)))
        assertFalse(statuses.getValue(shop.pubkeyHex).isSupporter)
    }

    @Test
    fun `the total is the larger of the two figures, never their sum`() {
        // The project's record may cover receipts these relays have dropped,
        // so it can exceed what we can see; adding them would double-count.
        val status = compute(
            receipts = listOf(receipt(shop)),
            attestations = listOf(badge(shop, amountSats = 21_000)),
        ).getValue(shop.pubkeyHex)
        assertEquals(21_000, status.totalSats)

        val richer = compute(
            receipts = listOf(receipt(shop, invoice5k)),
            attestations = listOf(badge(shop, amountSats = 100)),
        ).getValue(shop.pubkeyHex)
        assertEquals(5_000, richer.totalSats)
    }

    // --- Cheapskate (§13) ---------------------------------------------------

    @Test
    fun `an unclaimed listing is never called a cheapskate`() {
        assertFalse(Supporters.isCheapskate(emptyList(), emptyMap()))
    }

    @Test
    fun `a claimed listing whose owner has never chipped in is`() {
        assertTrue(Supporters.isCheapskate(listOf(shop.pubkeyHex), emptyMap()))
    }

    @Test
    fun `a claimed listing whose owner has is not`() {
        val supporters = compute(receipts = listOf(receipt(shop)))
        assertFalse(Supporters.isCheapskate(listOf(shop.pubkeyHex), supporters))
    }

    @Test
    fun `one supporting owner clears the whole listing, whoever else is on it`() {
        val supporters = compute(receipts = listOf(receipt(shop)))
        assertFalse(Supporters.isCheapskate(listOf(rider.pubkeyHex, shop.pubkeyHex), supporters))
    }

    @Test
    fun `the pinned project ships unconfigured, so nothing is ever accepted by default`() {
        assertFalse(SkativeProject.isConfigured)
        assertFalse(SkativeProject.isProjectKey(SkativeProject.PROJECT_PUBKEY_HEX))
        assertEquals(
            64,
            SkativeProject.PROJECT_PUBKEY_HEX.length,
            "the placeholder must still be the right shape, or a filter would be malformed",
        )
    }
}
