package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Namespaced NIP-VA types, which is what the supporter badge is.
 *
 * NIP-VA reserves unprefixed `type` values as shared vocabulary, so anything
 * a single client defines has to be namespaced -- `dev.skative:supporter`.
 * [NipVa.Attestation.isValid] used to refuse any type containing a colon,
 * which made every badge this app issues nonconformant by its own reckoning.
 * What is actually reserved is `assertion`, and that is what stays refused.
 */
class NipVaNamespacedTypeTest {

    private fun attestation(type: String, dTag: String = "$type:abc"): NipVa.Attestation =
        checkNotNull(
            NipVa.parse(
                kind = SkativeKinds.ATTESTATION,
                pubkey = "a".repeat(64),
                createdAt = 1_700_000_000,
                tags = listOf(listOf("d", dTag), listOf("type", type), listOf("p", "b".repeat(64))),
                content = "",
            ),
        )

    @Test
    fun `a namespaced type is valid`() {
        assertTrue(attestation(SupporterAttestation.TYPE).isValid())
        assertTrue(attestation("com.example:membership").isValid())
    }

    @Test
    fun `the supporter badge this app issues passes the generic validity check`() {
        val badge = SupporterAttestation(businessPubkey = "b".repeat(64), amountSats = 21_000)
        val parsed = checkNotNull(
            NipVa.parse(
                kind = SupporterAttestation.KIND,
                pubkey = "a".repeat(64),
                createdAt = 1_700_000_000,
                tags = badge.toTags(),
                content = "",
            ),
        )
        assertTrue(parsed.isValid(), "the badge we publish must be one we would accept")
    }

    @Test
    fun `an unprefixed type is still valid, because shared vocabulary is the normal case`() {
        assertTrue(attestation(Vouch.TYPE, dTag = "vouch:abc").isValid())
    }

    @Test
    fun `the reserved type stays reserved, prefixed or not`() {
        assertFalse(attestation(NipVa.TYPE_ASSERTION, dTag = "assertion:abc").isValid())
        assertFalse(
            attestation("assertion:mine").isValid(),
            "namespacing the reserved word does not make it somebody else's",
        )
    }

    @Test
    fun `a half-written namespace is not a type`() {
        assertFalse(attestation(":supporter").isValid())
        assertFalse(attestation("dev.skative:").isValid())
        assertFalse(attestation("dev:skative:supporter").isValid())
    }
}
