package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who is believed about a coach, and who is not (decisions-v0.2 §21d).
 *
 * Every test here is a rule about the **signer**, because that is the whole of
 * §21d: the same record means something from a venue's verified owner, means a
 * count from a rider, and means nothing at all from a stranger or from the
 * coach themselves.
 */
class CoachTrustTest {

    private val coach = "b".repeat(64)
    private val venueOwner = "a".repeat(64)
    private val stranger = "d".repeat(64)
    private val verifier = "e".repeat(64)
    private val riderOne = "1".repeat(64)
    private val riderTwo = "2".repeat(64)

    private val owners = mapOf("osm:way:1" to listOf(venueOwner), "osm:way:2" to listOf(venueOwner))

    private fun coachesAt(issuer: String, spot: String) = CoachAttestation(
        type = CoachAttestationTypes.COACHES_AT,
        coachPubkey = coach,
        issuerPubkey = issuer,
        spotId = spot,
        createdAt = 10,
    )

    private fun coachedBy(issuer: String, spot: String) = CoachAttestation(
        type = CoachAttestationTypes.COACHED_BY,
        coachPubkey = coach,
        issuerPubkey = issuer,
        spotId = spot,
        createdAt = 10,
    )

    private fun qualified(issuer: String, expiration: Long? = null, createdAt: Long = 10) = CoachAttestation(
        type = CoachAttestationTypes.QUALIFIED,
        coachPubkey = coach,
        issuerPubkey = issuer,
        body = "Skateboard GB",
        level = "Level 2",
        expiration = expiration,
        createdAt = createdAt,
    )

    private fun dbs(issuer: String, date: String = "2026-01-15") = CoachAttestation(
        type = CoachAttestationTypes.DBS,
        coachPubkey = coach,
        issuerPubkey = issuer,
        date = date,
        createdAt = 10,
    )

    // ---- "coaches here", the venue's word ---------------------------------

    @Test
    fun `only a verified owner of the spot can say a coach works there`() {
        val attestations = listOf(coachesAt(venueOwner, "osm:way:1"), coachesAt(stranger, "osm:way:2"))
        assertEquals(listOf("osm:way:1"), CoachTrust.venuesAttesting(coach, attestations, owners))
    }

    @Test
    fun `an owner who has lost their claim stops vouching, without republishing anything`() {
        // The rule is applied now, not when the record arrived: a park that
        // verifies tomorrow retro-vouches, and one that loses its claim stops.
        val attestations = listOf(coachesAt(venueOwner, "osm:way:1"))
        assertEquals(emptyList(), CoachTrust.venuesAttesting(coach, attestations, emptyMap()))
    }

    @Test
    fun `a coach cannot attest that they coach somewhere`() {
        // Unless, of course, they own the park -- which is a claim they had to
        // prove, and is exactly the case §21d allows ("a shop that hosts
        // sessions can say it too").
        val attestations = listOf(coachesAt(coach, "osm:way:1"))
        assertEquals(emptyList(), CoachTrust.venuesAttesting(coach, attestations, owners))
        assertFalse(CoachTrust.mayAttestCoachesAt(coach, "osm:way:1", owners))
        assertTrue(CoachTrust.mayAttestCoachesAt(venueOwner, "osm:way:1", owners))
    }

    @Test
    fun `a spot page reads the same rule from the other end`() {
        val attestations = listOf(coachesAt(venueOwner, "osm:way:1"), coachesAt(stranger, "osm:way:1"))
        assertEquals(listOf(coach), CoachTrust.coachesAttestedAt("osm:way:1", attestations, owners))
        assertEquals(emptyList(), CoachTrust.coachesAttestedAt("osm:way:9", attestations, owners))
    }

    // ---- "coached me", the riders' count ----------------------------------

    @Test
    fun `riders are counted once each, however many places they were coached`() {
        val attestations = listOf(
            coachedBy(riderOne, "osm:way:1"),
            coachedBy(riderOne, "osm:way:2"),
            coachedBy(riderTwo, "osm:way:1"),
        )
        assertEquals(2, CoachTrust.coachedRiderCount(coach, attestations))
        assertEquals(2, CoachTrust.coachedRiderCount(coach, attestations, spotId = "osm:way:1"))
        assertEquals(1, CoachTrust.coachedRiderCount(coach, attestations, spotId = "osm:way:2"))
    }

    @Test
    fun `a coach cannot count themselves`() {
        assertEquals(0, CoachTrust.coachedRiderCount(coach, listOf(coachedBy(coach, "osm:way:1"))))
    }

    @Test
    fun `the count's sentence says nothing when there is nothing to say`() {
        assertNull(CoachTrust.coachedLine(0, here = true))
        assertEquals("Coached one rider here", CoachTrust.coachedLine(1, here = true))
        assertEquals("Coached 14 riders", CoachTrust.coachedLine(14, here = false))
    }

    @Test
    fun `the riders themselves come back as keys, for a caller that may name them`() {
        val attestations = listOf(coachedBy(riderTwo, "osm:way:1"), coachedBy(riderOne, "osm:way:1"))
        assertEquals(listOf(riderOne, riderTwo), CoachTrust.coachedRiders(coach, attestations))
    }

    // ---- the verifier's word ----------------------------------------------

    @Test
    fun `a qualification is shown only from a pinned verifier, never self-declared`() {
        val pinned = { key: String -> key == verifier }
        assertNull(CoachTrust.qualification(coach, listOf(qualified(coach)), pinned, 0))
        assertNull(CoachTrust.qualification(coach, listOf(qualified(stranger)), pinned, 0))
        assertNull(CoachTrust.qualification(coach, listOf(qualified(venueOwner)), pinned, 0))
        assertEquals("Skateboard GB", CoachTrust.qualification(coach, listOf(qualified(verifier)), pinned, 0)?.body)
    }

    @Test
    fun `an award that has lapsed is not shown`() {
        val pinned = { key: String -> key == verifier }
        val attestations = listOf(qualified(verifier, expiration = 1_000))
        assertEquals("Skateboard GB", CoachTrust.qualification(coach, attestations, pinned, 999)?.body)
        assertNull(CoachTrust.qualification(coach, attestations, pinned, 1_000))
        assertNull(CoachTrust.qualification(coach, attestations, pinned, 2_000))
    }

    @Test
    fun `the newest word from a verifier is the current one`() {
        val pinned = { key: String -> key == verifier }
        val old = qualified(verifier, createdAt = 1).copy(level = "Level 1")
        val new = qualified(verifier, createdAt = 2).copy(level = "Level 2")
        assertEquals("Level 2", CoachTrust.qualification(coach, listOf(old, new), pinned, 0)?.level)
    }

    @Test
    fun `a DBS is shown only from a pinned verifier, and only with a date`() {
        val pinned = { key: String -> key == verifier }
        assertNull(CoachTrust.dbs(coach, listOf(dbs(coach)), pinned))
        assertNull(CoachTrust.dbs(coach, listOf(dbs(verifier, date = "")), pinned))
        assertEquals("2026-01-15", CoachTrust.dbs(coach, listOf(dbs(verifier)), pinned)?.date)
    }

    @Test
    fun `nothing pinned means nothing shown`() {
        // The unconfigured build (§21e before the ceremony) reads every
        // qualification as somebody's opinion, which is what it is.
        val nonePinned = { _: String -> false }
        assertNull(CoachTrust.qualification(coach, listOf(qualified(verifier)), nonePinned, 0))
        assertNull(CoachTrust.dbs(coach, listOf(dbs(verifier)), nonePinned))
    }

    @Test
    fun `the lines a listing prints`() {
        val pinned = { key: String -> key == verifier }
        assertEquals(
            "Qualified: Skateboard GB Level 2",
            CoachTrust.qualificationLine(CoachTrust.qualification(coach, listOf(qualified(verifier)), pinned, 0)),
        )
        assertEquals("DBS checked 2026-01-15", CoachTrust.dbsLine(CoachTrust.dbs(coach, listOf(dbs(verifier)), pinned)))
        assertNull(CoachTrust.qualificationLine(null))
        assertNull(CoachTrust.dbsLine(null))
    }
}
