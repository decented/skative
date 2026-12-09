package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SponsorAttestationTest {

    private val owner = LocalSigner("3".repeat(63) + "1")
    private val rider = "a".repeat(64)

    private val sponsorship = SponsorAttestation(
        riderPubkey = rider,
        brandId = "brand:zero-skateboards",
        level = "am",
        since = "2026-04",
        summary = "Zero am team",
    )

    @Test
    fun `the kind is 31000 and the type is namespaced`() {
        assertEquals(31000, SponsorAttestation.KIND)
        assertEquals("dev.skative:sponsor", SponsorAttestation.TYPE)
    }

    @Test
    fun `the d tag names the brand and the rider, so one slot per pair`() {
        assertEquals("dev.skative:sponsor:brand:zero-skateboards:$rider", sponsorship.dTag())
        assertEquals(
            "31000:${owner.pubkeyHex}:dev.skative:sponsor:brand:zero-skateboards:$rider",
            sponsorship.address(owner.pubkeyHex),
        )
    }

    @Test
    fun `tags match the decisions table`() {
        assertEquals(
            listOf(
                listOf("d", "dev.skative:sponsor:brand:zero-skateboards:$rider"),
                listOf("type", "dev.skative:sponsor"),
                listOf("p", rider),
                listOf("brand", "brand:zero-skateboards"),
                listOf("L", "nip-va"),
                listOf("l", "dev.skative:sponsor", "nip-va"),
                listOf("level", "am"),
                listOf("since", "2026-04"),
                listOf("summary", "Zero am team"),
                listOf("client", "skative"),
            ),
            sponsorship.toTags(),
        )
    }

    @Test
    fun `an attestation signed by the brand owner round-trips, carrying its signer`() {
        val signed = owner.signBlocking(sponsorship.toUnsigned(1_700_000_000))
        assertEquals(31000, signed.kind)
        assertEquals(
            sponsorship.copy(issuerPubkey = owner.pubkeyHex),
            SponsorAttestation.parse(signed),
        )
    }

    @Test
    fun `a hand-built attestation has no signer, because nothing has signed it`() {
        assertNull(sponsorship.issuerPubkey)
    }

    @Test
    fun `a fresh attestation is valid`() {
        assertTrue(sponsorship.isValid(1_800_000_000))
    }

    @Test
    fun `a revoked attestation is not valid`() {
        val revoked = sponsorship.copy(revoked = true, reason = "left the team")
        val tags = revoked.toTags()
        assertEquals(listOf("status", "revoked"), tags.first { it[0] == "status" })
        assertEquals(listOf("reason", "left the team"), tags.first { it[0] == "reason" })
        assertFalse(revoked.isValid(1_800_000_000))

        val parsed = assertNotNull(SponsorAttestation.parse(owner.signBlocking(revoked.toUnsigned())))
        assertTrue(parsed.revoked)
        assertFalse(parsed.isValid(1_800_000_000))
    }

    @Test
    fun `an expired attestation is not valid`() {
        val lapsing = sponsorship.copy(expiration = 1_750_000_000)
        assertTrue(lapsing.isValid(1_700_000_000))
        assertFalse(lapsing.isValid(1_750_000_000))
    }

    @Test
    fun `a level outside the four the decisions name is dropped rather than shown`() {
        val parsed = assertNotNull(
            SponsorAttestation.parse(owner.signBlocking(sponsorship.copy(level = "hero").toUnsigned())),
        )
        assertNull(parsed.level)
    }

    @Test
    fun `a level is read case-insensitively`() {
        val parsed = assertNotNull(
            SponsorAttestation.parse(owner.signBlocking(sponsorship.copy(level = "Pro").toUnsigned())),
        )
        assertEquals("pro", parsed.level)
    }

    @Test
    fun `a since that is not YYYY-MM is dropped rather than failing the attestation`() {
        val parsed = assertNotNull(
            SponsorAttestation.parse(owner.signBlocking(sponsorship.copy(since = "April 2026").toUnsigned())),
        )
        assertNull(parsed.since)
        assertEquals("brand:zero-skateboards", parsed.brandId)
    }

    @Test
    fun `an attestation with no brand is not a sponsorship`() {
        val tags = sponsorship.toTags().filterNot { it[0] == "brand" }
        assertNull(SponsorAttestation.parseTags(tags, ""))
    }

    @Test
    fun `an attestation with no rider is not a sponsorship`() {
        val tags = sponsorship.toTags().filterNot { it[0] == "p" }
        assertNull(SponsorAttestation.parseTags(tags, ""))
    }

    @Test
    fun `a d tag naming a different brand from the brand tag is refused`() {
        // Otherwise one brand's attestation could occupy another brand's slot.
        val tags = sponsorship.toTags().map {
            if (it[0] == "d") listOf("d", "dev.skative:sponsor:brand:someone-else:$rider") else it
        }
        assertNull(SponsorAttestation.parseTags(tags, ""))
    }

    @Test
    fun `another attestation type on the same kind is not a sponsorship`() {
        val ownership = OwnershipClaim(spotId = "osm:way:1", domain = "example.com")
        assertNull(SponsorAttestation.parse(owner.signBlocking(ownership.toUnsigned())))
    }

    @Test
    fun `a non-31000 event is not a sponsorship`() {
        val other = owner.signBlocking(UnsignedEvent(kind = 1, createdAt = 1, tags = sponsorship.toTags(), content = ""))
        assertNull(SponsorAttestation.parse(other))
    }

    @Test
    fun `the note is the event content`() {
        val withNote = sponsorship.copy(comment = "flow since Radlands")
        val parsed = assertNotNull(SponsorAttestation.parse(owner.signBlocking(withNote.toUnsigned())))
        assertEquals("flow since Radlands", parsed.comment)
    }
}
