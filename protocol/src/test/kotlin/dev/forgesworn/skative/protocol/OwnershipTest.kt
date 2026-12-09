package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Owning a spot: the kind 31000 self-attestation, the well-known document
 * that backs it, and the pinned verifier fallback (decisions v0.2 §12,
 * "Indoor parks, prices, sessions, ownership").
 *
 * The rule the tests exist for is the one that makes the whole thing worth
 * anything: the domain must come from the *seed* or from a record older than
 * the claim, never from the claimant's own record. Without it, anyone could
 * publish a spot record naming a domain they control and then verify against
 * it.
 */
class OwnershipTest {

    private val owner = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun claim(domain: String = "rampworx.co.uk", spot: String = "osm:way:9") =
        OwnershipClaim(spotId = spot, domain = domain)

    @Test
    fun `a claim is a NIP-VA attestation with a type, a spot and a domain`() {
        val tags = claim().toTags()
        fun value(name: String) = tags.firstOrNull { it[0] == name }?.get(1)
        assertEquals("ownership", value("type"))
        assertEquals("osm:way:9", value("spot"))
        assertEquals("domain", value("method"))
        assertEquals("rampworx.co.uk", value("domain"))
        assertEquals("ownership:osm:way:9", value("d"))
        assertEquals(NipVa.LABEL_NAMESPACE, value("L"))
        assertTrue(tags.any { it.size >= 3 && it[0] == "l" && it[1] == "ownership" && it[2] == NipVa.LABEL_NAMESPACE })
    }

    @Test
    fun `a claim survives its own event`() {
        val event = claim().toUnsigned(createdAt = 1_700_000_000)
        val parsed = OwnershipClaim.parse(NipVa.parse(event.kind, owner, event.createdAt, event.tags, event.content))
        assertEquals("osm:way:9", parsed?.spotId)
        assertEquals("rampworx.co.uk", parsed?.domain)
    }

    @Test
    fun `a domain is normalised to a host, so a URL cannot smuggle a path in`() {
        assertEquals("rampworx.co.uk", OwnershipClaim(spotId = "a", domain = "https://WWW.Rampworx.co.uk/prices").domain)
    }

    @Test
    fun `the well-known URL is the one §12 names`() {
        assertEquals(
            "https://rampworx.co.uk/.well-known/skative.json",
            claim().wellKnownUrl(),
        )
    }

    @Test
    fun `an attestation of another type is not an ownership claim`() {
        val vouchish = NipVa.parse(NipVa.KIND, owner, 1, listOf(listOf("d", "vouch:x"), listOf("type", "vouch")), "")
        assertNull(OwnershipClaim.parse(vouchish))
    }

    @Test
    fun `a claim with no spot is not a claim about anything`() {
        val attestation = NipVa.parse(
            NipVa.KIND,
            owner,
            1,
            listOf(listOf("d", "ownership:x"), listOf("type", "ownership"), listOf("domain", "example.com")),
            "",
        )
        assertNull(OwnershipClaim.parse(attestation))
    }

    // ---- the well-known document ----------------------------------------

    @Test
    fun `the document lists pubkeys and spots`() {
        val parsed = WellKnownSkative.parse(
            """{"pubkeys":["$owner"],"spots":["osm:way:9","osm:way:10"]}""",
        )
        assertEquals(listOf(owner), parsed.pubkeys)
        assertTrue("osm:way:9" in parsed.spots)
    }

    @Test
    fun `a pubkey in the wrong case still matches`() {
        val parsed = WellKnownSkative.parse("""{"pubkeys":["${owner.uppercase()}"],"spots":[]}""")
        assertTrue(parsed.claims(owner))
    }

    @Test
    fun `an html error page is an empty document, not an exception`() {
        val parsed = WellKnownSkative.parse("<html>404</html>")
        assertTrue(parsed.pubkeys.isEmpty())
        assertFalse(parsed.claims(owner))
    }

    @Test
    fun `a document listing no spots vouches for every spot the claimant names`() {
        // A shop with one address does not have to enumerate itself. Listing
        // the pubkey is the assertion; `spots` narrows it when there is more
        // than one.
        val parsed = WellKnownSkative.parse("""{"pubkeys":["$owner"]}""")
        assertTrue(parsed.covers("osm:way:9"))
    }

    @Test
    fun `a document that lists spots does not cover one it left out`() {
        val parsed = WellKnownSkative.parse("""{"pubkeys":["$owner"],"spots":["osm:way:10"]}""")
        assertFalse(parsed.covers("osm:way:9"))
    }

    // ---- verification ----------------------------------------------------

    private val document = """{"pubkeys":["$owner"],"spots":["osm:way:9"]}"""

    @Test
    fun `a claim whose domain is the spot's known website, and whose document names it, verifies`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(),
            claimantPubkey = owner,
            knownWebsite = "https://www.rampworx.co.uk/",
        ) { document }
        assertEquals(OwnershipStatus.VERIFIED, result.status)
    }

    @Test
    fun `a domain the spot has never been associated with is a mismatch, whatever the file says`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(domain = "not-rampworx.example"),
            claimantPubkey = owner,
            knownWebsite = "https://www.rampworx.co.uk/",
        ) { """{"pubkeys":["$owner"],"spots":["osm:way:9"]}""" }
        assertEquals(OwnershipStatus.MISMATCH, result.status)
    }

    @Test
    fun `a spot with no known website cannot be claimed by domain at all`() = runTest {
        val result = OwnershipVerifier.verify(claim = claim(), claimantPubkey = owner, knownWebsite = null) { document }
        assertEquals(OwnershipStatus.MISMATCH, result.status)
    }

    @Test
    fun `a document that names somebody else does not verify this claimant`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(),
            claimantPubkey = other,
            knownWebsite = "https://rampworx.co.uk",
        ) { document }
        assertEquals(OwnershipStatus.UNVERIFIED, result.status)
    }

    @Test
    fun `no file at that URL is unverified rather than a mismatch`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(),
            claimantPubkey = owner,
            knownWebsite = "https://rampworx.co.uk",
        ) { null }
        assertEquals(OwnershipStatus.UNVERIFIED, result.status)
        assertTrue(result.reason.contains("no file", ignoreCase = true), "reason was ${result.reason}")
    }

    @Test
    fun `a document that does not list this spot does not verify it`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(spot = "osm:way:11"),
            claimantPubkey = owner,
            knownWebsite = "https://rampworx.co.uk",
        ) { document }
        assertEquals(OwnershipStatus.UNVERIFIED, result.status)
    }

    @Test
    fun `a subdomain is not the same host as the site the spot named`() = runTest {
        val result = OwnershipVerifier.verify(
            claim = claim(domain = "shop.rampworx.co.uk"),
            claimantPubkey = owner,
            knownWebsite = "https://rampworx.co.uk",
        ) { document }
        assertEquals(OwnershipStatus.MISMATCH, result.status)
    }

    // ---- the verifier fallback ------------------------------------------

    @Test
    fun `the maintainer's verifier key is pinned, and the placeholder is gone`() {
        // The ceremony happened (§21e), so a build that still carried sixty-four
        // zeros here would silently ignore every attestation the tool issues.
        assertNotEquals(SkativeVerifiers.PLACEHOLDER, SkativeVerifiers.MAINTAINER)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(SkativeVerifiers.MAINTAINER))
        assertTrue(SkativeVerifiers.isConfigured)
        assertTrue(SkativeVerifiers.isPinned(SkativeVerifiers.MAINTAINER))
        assertTrue(SkativeVerifiers.contact.isNotBlank())
    }

    @Test
    fun `the all-zero placeholder is never trusted, even if it is in the list`() {
        assertFalse(SkativeVerifiers.isPinned(SkativeVerifiers.PLACEHOLDER))
    }

    @Test
    fun `an attestation from a pinned verifier names the owner and the spot`() {
        val event = VerifierAttestation(spotId = "osm:way:9", ownerPubkey = owner).toUnsigned(1)
        val parsed = VerifierAttestation.parse(
            NipVa.parse(event.kind, SkativeVerifiers.MAINTAINER, event.createdAt, event.tags, event.content),
        )
        assertEquals(owner, parsed?.ownerPubkey)
        assertEquals("osm:way:9", parsed?.spotId)
    }

    @Test
    fun `an attestation from a pubkey nobody pinned is not a verification`() {
        assertFalse(SkativeVerifiers.isPinned(other))
    }
}
