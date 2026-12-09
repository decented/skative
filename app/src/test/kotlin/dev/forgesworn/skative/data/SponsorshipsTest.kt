package dev.forgesworn.skative.data

import dev.forgesworn.skative.protocol.SponsorAttestation
import dev.forgesworn.skative.protocol.Sponsorship
import dev.forgesworn.skative.protocol.SponsorshipProof
import dev.forgesworn.skative.protocol.WellKnownSponsored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rules that sit between [dev.forgesworn.skative.protocol.SponsorshipResolver]
 * and the database (decisions-v0.2 §17).
 *
 * The resolver decides *what is true*; this decides what a device does about
 * it -- which rows to write, which attestation to keep when the same slot
 * arrives twice, when a brand's file is stale enough to fetch again, and
 * which keys are worth asking a relay about. Pure, so all four can be stated
 * without a database or a relay.
 */
class SponsorshipsTest {

    private val rider = "a".repeat(64)
    private val owner = "b".repeat(64)
    private val other = "c".repeat(64)

    // ---- rows ------------------------------------------------------------

    @Test
    fun `a resolved sponsorship becomes one row, carrying the proof it came from`() {
        val rows = Sponsorships.rows(
            riderPubkey = rider,
            resolved = listOf(
                Sponsorship(rider, "brand:isle", level = "am", since = "2024-03", proof = SponsorshipProof.ATTESTATION),
                Sponsorship(rider, "brand:lovenskate", proof = SponsorshipProof.WELL_KNOWN),
            ),
            proofEventIds = mapOf("brand:isle" to "d".repeat(64)),
            now = 1_700_000_000_000,
        )
        assertEquals(2, rows.size)
        val isle = rows.single { it.brandId == "brand:isle" }
        assertEquals(rider, isle.riderPubkey)
        assertEquals("am", isle.level)
        assertEquals("2024-03", isle.since)
        assertEquals("ATTESTATION", isle.proof)
        assertEquals("d".repeat(64), isle.proofEventId)
        assertEquals(1_700_000_000_000, isle.verifiedAt)

        val loven = rows.single { it.brandId == "brand:lovenskate" }
        assertEquals("WELL_KNOWN", loven.proof)
        // A well-known listing has no event to point at, and inventing one
        // would be claiming a signature nobody made.
        assertEquals(null, loven.proofEventId)
    }

    @Test
    fun `the rider's key is stored lower-case, so two spellings are one rider`() {
        val rows = Sponsorships.rows(
            riderPubkey = rider.uppercase(),
            resolved = listOf(Sponsorship(rider.uppercase(), "brand:isle", proof = SponsorshipProof.WELL_KNOWN)),
            proofEventIds = emptyMap(),
            now = 1,
        )
        assertEquals(rider, rows.single().riderPubkey)
    }

    @Test
    fun `a rider with nothing proved writes no rows at all`() {
        assertTrue(Sponsorships.rows(rider, emptyList(), emptyMap(), now = 1).isEmpty())
    }

    // ---- which attestation to keep ---------------------------------------

    @Test
    fun `an addressable slot keeps the newest copy and ignores a re-delivered older one`() {
        assertTrue(Sponsorships.replaces(existingCreatedAt = null, incomingCreatedAt = 10))
        assertTrue(Sponsorships.replaces(existingCreatedAt = 10, incomingCreatedAt = 11))
        // Equal wins: a relay re-sending the same event must not be treated as
        // a conflict, and the copies are identical anyway.
        assertTrue(Sponsorships.replaces(existingCreatedAt = 10, incomingCreatedAt = 10))
        assertFalse(Sponsorships.replaces(existingCreatedAt = 11, incomingCreatedAt = 10))
    }

    @Test
    fun `a revocation replaces the attestation it revokes rather than sitting beside it`() {
        val live = SponsorAttestation(rider, "brand:isle", level = "pro", issuerPubkey = owner)
        val revoked = live.copy(revoked = true)
        // Same slot: same issuer, same brand, same rider.
        assertEquals(Sponsorships.slotOf(live, owner), Sponsorships.slotOf(revoked, owner))
        // ...and a different issuer is a different slot, so one brand owner
        // cannot revoke another's word.
        assertTrue(Sponsorships.slotOf(live, owner) != Sponsorships.slotOf(live, other))
    }

    // ---- the daily re-fetch ----------------------------------------------

    @Test
    fun `a brand's file is re-fetched a day after it was last read`() {
        val day = 24 * 60 * 60 * 1000L
        assertTrue(Sponsorships.needsRefetch(fetchedAt = 0, now = day))
        assertTrue(Sponsorships.needsRefetch(fetchedAt = null, now = day))
        assertFalse(Sponsorships.needsRefetch(fetchedAt = day, now = day + 1))
        assertTrue(Sponsorships.needsRefetch(fetchedAt = day, now = day + day + 1))
    }

    @Test
    fun `a clock that has gone backwards is a reason to fetch, not to trust the cache forever`() {
        assertTrue(Sponsorships.needsRefetch(fetchedAt = 1_000_000, now = 1))
    }

    // ---- what a relay is asked ------------------------------------------

    @Test
    fun `the riders asked about are deduplicated, lower-cased and capped`() {
        val subjects = Sponsorships.subjects(
            listOf(rider.uppercase(), rider, owner, "", "not-a-key", other),
            limit = 2,
        )
        assertEquals(listOf(rider, owner), subjects)
    }

    // ---- the ask, and the answer ----------------------------------------

    @Test
    fun `the snippet a brand pastes into its own file parses back as what it says`() {
        val snippet = Sponsorships.wellKnownSnippet(rider.uppercase())
        // The rider's key comes out lower-case, because that is what every
        // other reader of a pubkey in this app expects.
        assertTrue(snippet.contains(rider), "expected the lower-cased key in $snippet")
        // And it has to be a fragment of a real document: a rider emails this
        // to a brand, and a stray comma is a sponsorship that never appears.
        val document = WellKnownSponsored.parse("{ $snippet }")
        assertTrue(document.sponsors(rider, "brand:anything"))
        assertEquals("am", document.entryFor(rider, "brand:anything")?.level)
    }

    @Test
    fun `an owner sees the asks nobody has answered, newest first`() {
        val rows = listOf(
            request("old", createdAt = 10),
            request("new", createdAt = 20),
            request("done", createdAt = 30, state = "APPROVED"),
            request("no", createdAt = 40, state = "IGNORED"),
        )
        assertEquals(listOf("new", "old"), Sponsorships.pendingRequests(rows, iAmOwner = true).map { it.id })
    }

    @Test
    fun `anybody who is not the owner sees no asks at all`() {
        assertTrue(Sponsorships.pendingRequests(listOf(request("new")), iAmOwner = false).isEmpty())
    }

    private fun request(
        id: String,
        createdAt: Long = 1,
        state: String = "PENDING",
    ) = dev.forgesworn.skative.data.db.SponsorRequestEntity(
        id = id,
        brandId = "brand:isle",
        riderPubkey = rider,
        note = "",
        createdAt = createdAt,
        state = state,
        receivedAt = createdAt,
    )

    // ---- the display rule §17 exists for --------------------------------

    @Test
    fun `a rider's own word is never a row, whatever they signed about themselves`() {
        // The rider signs a perfectly well-formed sponsor attestation about
        // themselves. They are not the brand's verified owner, so it resolves
        // to nothing -- and there is nothing here that could re-admit it.
        val selfSigned = SponsorAttestation(rider, "brand:isle", level = "pro", issuerPubkey = rider)
        val resolved = dev.forgesworn.skative.protocol.SponsorshipResolver.resolve(
            riderPubkey = rider,
            attestations = listOf(selfSigned),
            verifiedOwners = mapOf("brand:isle" to owner),
        )
        assertTrue(resolved.isEmpty())
        assertTrue(Sponsorships.rows(rider, resolved, emptyMap(), now = 1).isEmpty())
    }

    @Test
    fun `a brand's own file about a rider does become a row`() {
        val resolved = dev.forgesworn.skative.protocol.SponsorshipResolver.resolve(
            riderPubkey = rider,
            attestations = emptyList(),
            wellKnownByBrand = mapOf(
                "brand:isle" to WellKnownSponsored(
                    sponsored = listOf(WellKnownSponsored.Rider(pubkey = rider, level = "am")),
                ),
            ),
        )
        val rows = Sponsorships.rows(rider, resolved, emptyMap(), now = 5)
        assertEquals("brand:isle", rows.single().brandId)
        assertEquals("WELL_KNOWN", rows.single().proof)
        assertEquals("am", rows.single().level)
    }
}
