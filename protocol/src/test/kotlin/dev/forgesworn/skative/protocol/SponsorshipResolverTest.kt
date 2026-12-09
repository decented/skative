package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SponsorshipResolverTest {

    private val rider = LocalSigner("8".repeat(63) + "1")
    private val zeroOwner = LocalSigner("9".repeat(63) + "1")
    private val impostor = LocalSigner("a".repeat(63) + "1")

    private val zero = "brand:zero-skateboards"
    private val blind = "brand:blind"
    private val now = 1_800_000_000L

    private val owners = mapOf(zero to zeroOwner.pubkeyHex, blind to "e".repeat(64))

    private fun attestation(
        signer: LocalSigner,
        brandId: String = zero,
        riderPubkey: String = rider.pubkeyHex,
        level: String? = "am",
        since: String? = "2026-04",
        revoked: Boolean = false,
        expiration: Long? = null,
    ): SponsorAttestation = assertNotNull(
        SponsorAttestation.parse(
            signer.signBlocking(
                SponsorAttestation(
                    riderPubkey = riderPubkey,
                    brandId = brandId,
                    level = level,
                    since = since,
                    revoked = revoked,
                    expiration = expiration,
                ).toUnsigned(1_700_000_000),
            ),
        ),
    )

    @Test
    fun `an attestation from the brand's verified owner is a sponsorship`() {
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(attestation(zeroOwner)),
            verifiedOwners = owners,
            now = now,
        )
        assertEquals(
            listOf(
                Sponsorship(
                    riderPubkey = rider.pubkeyHex,
                    brandId = zero,
                    level = "am",
                    since = "2026-04",
                    proof = SponsorshipProof.ATTESTATION,
                ),
            ),
            resolved,
        )
    }

    @Test
    fun `an attestation from somebody who is not the brand's verified owner never resolves`() {
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(impostor)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a rider's own attestation about themselves never resolves`() {
        // §17: sponsorship proof is brand-side only. Signing a brand-shaped
        // statement about yourself is exactly the forgery this rule exists for.
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(rider)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a rider's rides-for self-claim is not even readable as an attestation`() {
        val selfClaim = rider.signBlocking(RidesForClaim(brandId = zero).toUnsigned(1_700_000_000))
        assertEquals(null, SponsorAttestation.parse(selfClaim))
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOfNotNull(SponsorAttestation.parse(selfClaim)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `an unsigned attestation never resolves, whoever built it`() {
        // Nothing has signed it, so there is nobody to check against the owner.
        val hand = SponsorAttestation(riderPubkey = rider.pubkeyHex, brandId = zero, level = "pro")
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(hand),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `an attestation for a brand nobody has claimed never resolves`() {
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(zeroOwner)),
                verifiedOwners = emptyMap(),
                now = now,
            ),
        )
    }

    @Test
    fun `an attestation about a different rider is not this rider's sponsorship`() {
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(zeroOwner, riderPubkey = "f".repeat(64))),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a revoked attestation does not resolve`() {
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(zeroOwner, revoked = true)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a revoked attestation outweighs a well-known list that has not caught up`() {
        // The owner's revocation is the correction; a daily-fetched file that
        // still lists the rider is the stale copy, not the newer word.
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = listOf(attestation(zeroOwner, revoked = true)),
                wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a lapsed attestation leaves the brand's own file standing`() {
        // Expiry is not a correction, it is a term ending. If the brand still
        // lists the rider today, the brand still says so today.
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(attestation(zeroOwner, expiration = 1_750_000_000)),
            wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
            verifiedOwners = owners,
            now = now,
        )
        assertEquals(listOf(SponsorshipProof.WELL_KNOWN), resolved.map { it.proof })
    }

    @Test
    fun `a brand's own file is proof enough on its own`() {
        assertEquals(
            listOf(
                Sponsorship(
                    riderPubkey = rider.pubkeyHex,
                    brandId = zero,
                    level = "am",
                    since = null,
                    proof = SponsorshipProof.WELL_KNOWN,
                ),
            ),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = emptyList(),
                wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a file that does not list this rider proves nothing`() {
        assertEquals(
            emptyList(),
            SponsorshipResolver.resolve(
                riderPubkey = rider.pubkeyHex,
                attestations = emptyList(),
                wellKnownByBrand = mapOf(zero to wellKnownListing("d".repeat(64))),
                verifiedOwners = owners,
                now = now,
            ),
        )
    }

    @Test
    fun `a file needs no verified owner, because hosting it at the domain is the proof`() {
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = emptyList(),
            wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
            verifiedOwners = emptyMap(),
            now = now,
        )
        assertEquals(listOf(zero), resolved.map { it.brandId })
    }

    @Test
    fun `both proofs for one brand are one sponsorship, and the signed one is named`() {
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(attestation(zeroOwner)),
            wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
            verifiedOwners = owners,
            now = now,
        )
        assertEquals(1, resolved.size)
        assertEquals(SponsorshipProof.ATTESTATION, resolved.single().proof)
        assertEquals("2026-04", resolved.single().since)
    }

    @Test
    fun `two brands come back in a stable order`() {
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(attestation(zeroOwner)),
            wellKnownByBrand = mapOf(blind to wellKnownListing(rider.pubkeyHex, level = "flow")),
            verifiedOwners = owners,
            now = now,
        )
        assertEquals(listOf(blind, zero), resolved.map { it.brandId })
        assertEquals(listOf("flow", "am"), resolved.map { it.level })
    }

    @Test
    fun `a rider is matched whatever case their pubkey arrives in`() {
        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex.uppercase(),
            attestations = listOf(attestation(zeroOwner)),
            verifiedOwners = mapOf(zero to zeroOwner.pubkeyHex.uppercase()),
            now = now,
        )
        assertTrue(resolved.isNotEmpty())
        assertEquals(rider.pubkeyHex, resolved.single().riderPubkey)
    }

    @Test
    fun `a revocation outweighs the file whatever case the brand id arrives in`() {
        // The brand id on the wire is whatever the owner typed; the key of the
        // well-known map is whatever the directory holds. Comparing them
        // exactly is a revocation that misses, and a rider whose sponsorship
        // was withdrawn keeping the badge on the strength of a stale file.
        val revoked = attestation(zeroOwner, brandId = zero.uppercase(), revoked = true)

        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(revoked),
            wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
            verifiedOwners = owners,
            now = now,
        )

        assertEquals(emptyList(), resolved)
    }

    @Test
    fun `a signed sponsorship is not doubled by the file whatever case it arrives in`() {
        val signed = attestation(zeroOwner, brandId = zero.uppercase())

        val resolved = SponsorshipResolver.resolve(
            riderPubkey = rider.pubkeyHex,
            attestations = listOf(signed),
            wellKnownByBrand = mapOf(zero to wellKnownListing(rider.pubkeyHex)),
            verifiedOwners = owners,
            now = now,
        )

        assertEquals(1, resolved.size)
        assertEquals(SponsorshipProof.ATTESTATION, resolved.single().proof)
    }

    @Test
    fun `nothing at all resolves to nothing at all`() {
        assertEquals(emptyList(), SponsorshipResolver.resolve(rider.pubkeyHex, emptyList()))
    }

    private fun wellKnownListing(pubkey: String, level: String = "am"): WellKnownSponsored =
        WellKnownSponsored.parse("""{ "sponsored": [{ "pubkey": "$pubkey", "level": "$level" }] }""")
}
