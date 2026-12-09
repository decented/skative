package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RidesForClaimTest {

    private val rider = LocalSigner("4".repeat(63) + "1")

    private val claim = RidesForClaim(brandId = "brand:zero-skateboards", note = "flow since April")

    @Test
    fun `the kind is 31000 and the type is the rider's own, not the brand's`() {
        assertEquals(31000, RidesForClaim.KIND)
        assertEquals("dev.skative:rides-for", RidesForClaim.TYPE)
        assertEquals("dev.skative:sponsor", SponsorAttestation.TYPE)
    }

    @Test
    fun `the d tag names the brand, so one live claim per brand`() {
        assertEquals("dev.skative:rides-for:brand:zero-skateboards", claim.dTag())
        assertEquals(
            "31000:${rider.pubkeyHex}:dev.skative:rides-for:brand:zero-skateboards",
            claim.address(rider.pubkeyHex),
        )
    }

    @Test
    fun `tags match the decisions table and name nobody else`() {
        assertEquals(
            listOf(
                listOf("d", "dev.skative:rides-for:brand:zero-skateboards"),
                listOf("type", "dev.skative:rides-for"),
                listOf("brand", "brand:zero-skateboards"),
                listOf("L", "nip-va"),
                listOf("l", "dev.skative:rides-for", "nip-va"),
                listOf("client", "skative"),
            ),
            claim.toTags(),
        )
    }

    @Test
    fun `a signed self-claim round-trips, carrying the rider who made it`() {
        val signed = rider.signBlocking(claim.toUnsigned(1_700_000_000))
        assertEquals(claim.copy(riderPubkey = rider.pubkeyHex), RidesForClaim.parse(signed))
    }

    @Test
    fun `a self-claim is never a sponsorship attestation`() {
        // §17: "a rider's own statement is never displayed as sponsorship".
        val signed = rider.signBlocking(claim.toUnsigned(1_700_000_000))
        assertNotNull(RidesForClaim.parse(signed))
        assertNull(SponsorAttestation.parse(signed))
    }

    @Test
    fun `a brand owner's attestation is not a self-claim`() {
        val owner = LocalSigner("5".repeat(63) + "1")
        val attestation = SponsorAttestation(riderPubkey = "a".repeat(64), brandId = "brand:zero-skateboards")
        assertNull(RidesForClaim.parse(owner.signBlocking(attestation.toUnsigned())))
    }

    @Test
    fun `a claim with no brand is not a claim`() {
        assertNull(RidesForClaim.parseTags(claim.toTags().filterNot { it[0] == "brand" }, ""))
    }

    @Test
    fun `a d tag naming a different brand from the brand tag is refused`() {
        val tags = claim.toTags().map {
            if (it[0] == "d") listOf("d", "dev.skative:rides-for:brand:someone-else") else it
        }
        assertNull(RidesForClaim.parseTags(tags, ""))
    }

    @Test
    fun `a non-31000 event is not a claim`() {
        val other = rider.signBlocking(UnsignedEvent(kind = 1, createdAt = 1, tags = claim.toTags(), content = ""))
        assertNull(RidesForClaim.parse(other))
    }

    @Test
    fun `the note is the event content`() {
        val parsed = assertNotNull(RidesForClaim.parse(rider.signBlocking(claim.toUnsigned())))
        assertEquals("flow since April", parsed.note)
    }
}
