package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Where the domain an ownership claim is checked against may come from (§12,
 * review round 2).
 *
 * §12: "The domain must come from the seed or from a record older than the
 * claim, never from the claimant's own record." The second half was read as
 * *anybody* else's earlier record, which two keys defeat between them: key A
 * publishes a kind 30581 for somebody's park naming a domain A controls, and a
 * day later key B publishes an ownership claim against it. Neither key is the
 * claimant of the other's record, so the check passed and B became the
 * verified owner of a park they have nothing to do with.
 *
 * A stranger's record is not evidence about a domain. The two sources that are
 * evidence are the seed shipped in the APK and a record by somebody this
 * device has already verified as an owner of that spot.
 */
class OwnershipDomainsTest {

    private val seedDomain = "https://rampworx.co.uk"
    private val attacker = "a".repeat(64)
    private val accomplice = "b".repeat(64)
    private val realOwner = "c".repeat(64)

    private fun record(author: String, createdAt: Long, website: String?) =
        OwnershipDomains.Record(authorPubkey = author, createdAt = createdAt, website = website)

    @Test
    fun `the shipped seed is the first and best source`() {
        assertEquals(
            seedDomain,
            OwnershipDomains.accepted(
                seedWebsite = seedDomain,
                records = listOf(record(accomplice, 10, "https://evil.example")),
                verifiedOwners = emptySet(),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }

    @Test
    fun `two keys cannot bootstrap a domain between them`() {
        assertNull(
            OwnershipDomains.accepted(
                seedWebsite = null,
                records = listOf(record(accomplice, 10, "https://evil.example")),
                verifiedOwners = emptySet(),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
            "a stranger's record is not evidence about who owns a domain",
        )
    }

    @Test
    fun `an already-verified owner's record does count`() {
        // Which is what lets a real owner move their site: they are already
        // trusted for this spot, so their record can name the new domain.
        assertEquals(
            "https://rampworx.com",
            OwnershipDomains.accepted(
                seedWebsite = null,
                records = listOf(record(realOwner, 10, "https://rampworx.com")),
                verifiedOwners = setOf(realOwner),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }

    @Test
    fun `the claimant's own record never counts, verified or not`() {
        assertNull(
            OwnershipDomains.accepted(
                seedWebsite = null,
                records = listOf(record(attacker, 10, "https://evil.example")),
                verifiedOwners = setOf(attacker),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }

    @Test
    fun `a record newer than the claim is not older than the claim`() {
        assertNull(
            OwnershipDomains.accepted(
                seedWebsite = null,
                records = listOf(record(realOwner, 500, "https://rampworx.com")),
                verifiedOwners = setOf(realOwner),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }

    @Test
    fun `the newest qualifying record wins`() {
        assertEquals(
            "https://new.example",
            OwnershipDomains.accepted(
                seedWebsite = null,
                records = listOf(
                    record(realOwner, 10, "https://old.example"),
                    record(realOwner, 20, "https://new.example"),
                ),
                verifiedOwners = setOf(realOwner.uppercase()),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }

    @Test
    fun `a record with no website says nothing`() {
        assertNull(
            OwnershipDomains.accepted(
                seedWebsite = "   ",
                records = listOf(record(realOwner, 10, null), record(realOwner, 20, "")),
                verifiedOwners = setOf(realOwner),
                beforeCreatedAt = 100,
                claimant = attacker,
            ),
        )
    }
}

/**
 * What a revoked ownership attestation actually does (§12, review round 2).
 *
 * NIP-VA revokes by replacement: the same author republishes the same
 * attestation with `status` = `revoked`. Nothing acted on one, and
 * `OwnershipClaim.parse` returns null for a revocation -- so a revocation
 * arrived, parsed to nothing, and was silently dropped. An owner who gave a
 * park up, or who was found not to own it, stayed the verified owner on every
 * phone that had ever seen the original, with their record still winning the
 * merge.
 */
class OwnershipRevocationTest {

    private val owner = "a".repeat(64)
    private val verifier = "b".repeat(64)
    private val stranger = "c".repeat(64)

    @Test
    fun `an owner may take their own claim back`() {
        assertEquals(
            owner,
            OwnershipDomains.revokedOwner(
                type = "ownership",
                subject = null,
                author = owner,
                authorIsPinnedVerifier = false,
            ),
        )
    }

    @Test
    fun `a self-revocation can only ever unseat its own author`() {
        // The `p` tag is ignored for an ownership type: otherwise revoking
        // would be a way to take a park off somebody else with one event.
        assertEquals(
            stranger,
            OwnershipDomains.revokedOwner(
                type = "ownership",
                subject = owner,
                author = stranger,
                authorIsPinnedVerifier = false,
            ),
        )
    }

    @Test
    fun `a pinned verifier may withdraw what they vouched for`() {
        assertEquals(
            owner,
            OwnershipDomains.revokedOwner(
                type = "verifier",
                subject = owner,
                author = verifier,
                authorIsPinnedVerifier = true,
            ),
        )
    }

    @Test
    fun `an unpinned key withdrawing a verifier attestation unseats nobody`() {
        assertNull(
            OwnershipDomains.revokedOwner(
                type = "verifier",
                subject = owner,
                author = stranger,
                authorIsPinnedVerifier = false,
            ),
        )
    }

    @Test
    fun `a revocation of something else entirely unseats nobody`() {
        assertNull(
            OwnershipDomains.revokedOwner(
                type = "supporter",
                subject = owner,
                author = verifier,
                authorIsPinnedVerifier = true,
            ),
        )
        assertNull(
            OwnershipDomains.revokedOwner(
                type = null,
                subject = owner,
                author = verifier,
                authorIsPinnedVerifier = true,
            ),
        )
    }
}
