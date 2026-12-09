package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which signer's word turns a payment into a badge (§13a, review round 2).
 *
 * A zap receipt is only as good as the key that signed it, because only the
 * Lightning provider knows the invoice was ever paid. Receipts were being
 * verified with `trustedProviderPubkeys = null` -- any signer -- which means
 * anyone could mint a kind 9735 naming the project as recipient, embed a real
 * signed zap request of their own, quote a bolt11 for a million sats they
 * never paid, and wear the supporter badge.
 *
 * The provider's key is not a constant: §13a leaves the provider to the
 * owner's choice. It is declared by the project's own LNURL-pay endpoint as
 * `nostrPubkey`, which is the one place that can name it without another
 * pinned key. Until that has been fetched, a receipt proves nothing -- and a
 * badge that cannot be proved is not shown.
 */
class SupportTrustTest {

    private val provider = "d".repeat(64)

    @Test
    fun `a known provider key is the only one a receipt may be signed by`() {
        val decision = SupportTrust.forReceipt(configured = true, providerPubkey = provider)
        assertEquals(SupportTrust.Decision.Verify(setOf(provider)), decision)
    }

    @Test
    fun `with no provider key yet, receipts grant nothing`() {
        val decision = SupportTrust.forReceipt(configured = true, providerPubkey = null)
        assertEquals(SupportTrust.Decision.NoProviderKey, decision)
        assertFalse(decision is SupportTrust.Decision.Verify)
    }

    @Test
    fun `an unconfigured build reaches no further than that`() {
        assertEquals(
            SupportTrust.Decision.NotConfigured,
            SupportTrust.forReceipt(configured = false, providerPubkey = provider),
        )
    }

    @Test
    fun `a blank or malformed provider key is no key at all`() {
        for (bad in listOf("", "   ", "not-hex", "d".repeat(63), "0".repeat(64))) {
            assertEquals(
                SupportTrust.Decision.NoProviderKey,
                SupportTrust.forReceipt(configured = true, providerPubkey = bad),
                "'$bad' should not be trusted to witness a payment",
            )
        }
    }

    @Test
    fun `the key is compared in one case`() {
        val decision = SupportTrust.forReceipt(configured = true, providerPubkey = provider.uppercase())
        assertEquals(SupportTrust.Decision.Verify(setOf(provider)), decision)
    }

    @Test
    fun `an attestation from the project key does not wait on any of this`() {
        // §13a: the project may publish the badge itself, and that is signed
        // by a key already compiled in. A provider nobody has resolved yet
        // must not hold that up.
        assertTrue(SupportTrust.attestationsCount(configured = true, providerPubkey = null))
        assertFalse(SupportTrust.attestationsCount(configured = false, providerPubkey = null))
    }
}
