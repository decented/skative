package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SupporterAttestationTest {

    private val project = LocalSigner("2".repeat(63) + "1")
    private val business = "b".repeat(64)
    private val receipt = "c".repeat(64)

    private val badge = SupporterAttestation(
        businessPubkey = business,
        spotId = "osm:way:123456",
        amountSats = 21_000,
        period = "2026-09",
        receiptId = receipt,
        summary = "Supporter, September 2026",
    )

    @Test
    fun `the kind is 31000, the NIP-VA attestation kind`() {
        assertEquals(31000, SupporterAttestation.KIND)
        assertEquals("dev.skative:supporter", SupporterAttestation.TYPE)
    }

    @Test
    fun `the d tag names the business, so the newest badge replaces the last`() {
        assertEquals("dev.skative:supporter:$business", badge.dTag())
        assertEquals(
            "31000:${project.pubkeyHex}:dev.skative:supporter:$business",
            badge.address(project.pubkeyHex),
        )
    }

    @Test
    fun `tags match the decisions table`() {
        assertEquals(
            listOf(
                listOf("d", "dev.skative:supporter:$business"),
                listOf("type", "dev.skative:supporter"),
                listOf("p", business),
                listOf("L", "nip-va"),
                listOf("l", "dev.skative:supporter", "nip-va"),
                listOf("spot", "osm:way:123456"),
                listOf("amount", "21000"),
                listOf("period", "2026-09"),
                listOf("receipt", receipt),
                listOf("summary", "Supporter, September 2026"),
                listOf("client", "skative"),
            ),
            badge.toTags(),
        )
    }

    @Test
    fun `a badge signed by the project key round-trips`() {
        val signed = project.signBlocking(badge.toUnsigned(1_700_000_000))
        assertEquals(31000, signed.kind)
        assertEquals(badge, SupporterAttestation.parse(signed))
    }

    @Test
    fun `a fresh badge is valid`() {
        assertTrue(badge.isValid(1_800_000_000))
    }

    @Test
    fun `a revoked badge is not valid`() {
        val revoked = badge.copy(revoked = true, reason = "chargeback")
        val tags = revoked.toTags()
        assertEquals(listOf("status", "revoked"), tags.first { it[0] == "status" })
        assertEquals(listOf("reason", "chargeback"), tags.first { it[0] == "reason" })
        assertFalse(revoked.isValid(1_800_000_000))

        val parsed = assertNotNull(SupporterAttestation.parse(project.signBlocking(revoked.toUnsigned())))
        assertTrue(parsed.revoked)
        assertFalse(parsed.isValid(1_800_000_000))
    }

    @Test
    fun `an expired badge is not valid, and it was before it expired`() {
        val expiring = badge.copy(expiration = 1_800_000_000)
        assertTrue(expiring.isValid(1_799_999_999))
        assertFalse(expiring.isValid(1_800_000_000))
        assertEquals(listOf("expiration", "1800000000"), expiring.toTags().first { it[0] == "expiration" })
    }

    @Test
    fun `an attestation of another type is not a supporter badge`() {
        val vouch = Vouch(
            claimAddress = "30580:$business:abc",
            claimantPubkey = business,
            claimContentHash = "d".repeat(64),
            method = VouchMethod.WITNESSED_IN_PERSON,
        )
        assertNull(SupporterAttestation.parse(project.signBlocking(vouch.toUnsigned())))
    }

    @Test
    fun `an event of another kind is not a supporter badge`() {
        val signed = project.signBlocking(UnsignedEvent(kind = 30581, tags = badge.toTags()))
        assertNull(SupporterAttestation.parse(signed))
    }

    @Test
    fun `a badge with no subject is not a badge`() {
        assertNull(SupporterAttestation.parseTags(badge.toTags().filterNot { it[0] == "p" }, ""))
    }

    @Test
    fun `a badge whose slot names a different business is refused`() {
        val tags = badge.toTags().map {
            if (it[0] == "d") listOf("d", "dev.skative:supporter:${"e".repeat(64)}") else it
        }
        assertNull(SupporterAttestation.parseTags(tags, ""))
    }

    @Test
    fun `a bare badge with no amount, period or receipt still parses`() {
        val bare = SupporterAttestation(businessPubkey = business)
        val parsed = assertNotNull(SupporterAttestation.parseTags(bare.toTags(), ""))
        assertEquals(bare, parsed)
        assertNull(parsed.amountSats)
        assertTrue(parsed.isValid(1_800_000_000))
    }

    @Test
    fun `a field that will not read is dropped, the badge survives`() {
        val tags = badge.toTags().map {
            when (it[0]) {
                "amount" -> listOf("amount", "loads")
                "period" -> listOf("period", "September")
                "receipt" -> listOf("receipt", "not-an-event-id")
                else -> it
            }
        }
        val parsed = assertNotNull(SupporterAttestation.parseTags(tags, ""))
        assertNull(parsed.amountSats)
        assertNull(parsed.period)
        assertNull(parsed.receiptId)
        assertEquals("osm:way:123456", parsed.spotId)
        assertTrue(parsed.isValid(1_800_000_000))
    }

    @Test
    fun `the content is a free-text note`() {
        val withNote = badge.copy(comment = "Thanks for the ramps.")
        assertEquals("Thanks for the ramps.", withNote.toUnsigned(1_700_000_000).content)
        assertEquals(withNote, SupporterAttestation.parseTags(withNote.toTags(), "Thanks for the ramps."))
    }

    @Test
    fun `a pubkey typed in upper case names the same business`() {
        val shouty = badge.copy(businessPubkey = business.uppercase())
        assertEquals("dev.skative:supporter:$business", shouty.dTag())
        assertEquals(business, assertNotNull(SupporterAttestation.parseTags(shouty.toTags(), "")).businessPubkey)
    }
}
