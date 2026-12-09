package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Milestones] turns a rider's claims into a chronological history (spec
 * §18): first clip ever, first landings, first time on a new context, when a
 * variant became in the bag, new spots, and sessions.
 */
class MilestonesTest {

    private val hour = 60 * 60 * 1000L
    private val base = 1_700_000_000_000L

    private fun fact(
        claimId: String,
        trickId: String,
        contextId: String,
        at: Long,
        outcome: Outcome = Outcome.LANDED,
        sha: String = claimId,
        session: String = "s1",
        spotId: String? = null,
        spotName: String? = null,
    ) = ClaimFact(
        claimId = claimId,
        trickId = trickId,
        contextId = contextId,
        sessionId = session,
        spotId = spotId,
        spotName = spotName,
        evidence = ClaimEvidence(claimId = claimId, sourceSha256 = sha, capturedAt = at, sessionId = session, outcome = outcome),
    )

    @Test
    fun `no claims means no milestones`() {
        assertTrue(Milestones.fromClaims(emptyList()).isEmpty())
    }

    @Test
    fun `a single claim is the first clip ever and the first landing of its variant`() {
        val milestones = Milestones.fromClaims(listOf(fact("c1", "ollie", "flat", base)))
        assertTrue(milestones.any { it.kind == MilestoneKind.FIRST_CLIP_EVER && it.claimId == "c1" })
        val firstLanded = milestones.single { it.kind == MilestoneKind.FIRST_LANDED }
        assertEquals("ollie", firstLanded.trickId)
        assertEquals("flat", firstLanded.contextId)
    }

    @Test
    fun `the trick's very first landing is not a new-context milestone`() {
        val milestones = Milestones.fromClaims(listOf(fact("c1", "ollie", "flat", base)))
        assertTrue(milestones.none { it.kind == MilestoneKind.FIRST_ON_NEW_CONTEXT })
    }

    @Test
    fun `landing an already-mastered trick on a fresh context is a new-context milestone`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "ollie", "bank", base + hour),
        )
        val milestones = Milestones.fromClaims(claims)
        val newContext = milestones.single { it.kind == MilestoneKind.FIRST_ON_NEW_CONTEXT }
        assertEquals("ollie", newContext.trickId)
        assertEquals("bank", newContext.contextId)
        assertEquals(base + hour, newContext.at)
    }

    @Test
    fun `a second landing on the same context is not a new-context milestone`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "ollie", "flat", base + hour),
        )
        val milestones = Milestones.fromClaims(claims)
        assertTrue(milestones.none { it.kind == MilestoneKind.FIRST_ON_NEW_CONTEXT })
    }

    @Test
    fun `in the bag fires on the third distinct landed clip, dated to that clip`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, sha = "a"),
            fact("c2", "ollie", "flat", base + hour, sha = "b"),
            fact("c3", "ollie", "flat", base + 2 * hour, sha = "c"),
        )
        val milestones = Milestones.fromClaims(claims)
        val bagged = milestones.single { it.kind == MilestoneKind.IN_THE_BAG }
        assertEquals(base + 2 * hour, bagged.at)
        assertEquals("c3", bagged.claimId)
    }

    @Test
    fun `two landed clips are not yet in the bag`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, sha = "a"),
            fact("c2", "ollie", "flat", base + hour, sha = "b"),
        )
        assertTrue(Milestones.fromClaims(claims).none { it.kind == MilestoneKind.IN_THE_BAG })
    }

    @Test
    fun `a spot is a milestone the first time it is used, not again`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, spotId = "spot-1", spotName = "Manchester"),
            fact("c2", "kickflip", "flat", base + hour, spotId = "spot-1", spotName = "Manchester"),
        )
        val milestones = Milestones.fromClaims(claims)
        val newSpots = milestones.filter { it.kind == MilestoneKind.NEW_SPOT }
        assertEquals(1, newSpots.size)
        assertEquals("Manchester", newSpots.single().spotName)
        assertEquals(base, newSpots.single().at)
    }

    @Test
    fun `claims in the same session become one session milestone`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, session = "s1"),
            fact("c2", "kickflip", "flat", base + hour, session = "s1"),
            fact("c3", "ollie", "bank", base + 10 * hour, session = "s2"),
        )
        val milestones = Milestones.fromClaims(claims)
        val sessions = milestones.filter { it.kind == MilestoneKind.SESSION }
        assertEquals(2, sessions.size)
        val first = sessions.first { it.sessionId == "s1" }
        assertEquals(listOf("c1", "c2"), first.sessionClaimIds)
    }

    @Test
    fun `milestones come back in chronological order`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "ollie", "bank", base + hour),
            fact("c3", "kickflip", "flat", base + 2 * hour),
        )
        val milestones = Milestones.fromClaims(claims)
        val timestamps = milestones.map { it.at }
        assertEquals(timestamps.sorted(), timestamps)
    }


    @Test
    fun `two sports in one session at one spot give one of each cross-sport card`() {
        // Sessions and spots belong to the rider, not to a sport (§9). Asking
        // each sport for its own milestones used to answer "your first clip
        // ever" twice and split one evening into two session cards.
        val skate = listOf(
            fact("c1", "ollie", "flat", base, spotId = "spot-1", spotName = "Manchester"),
            fact("c2", "kickflip", "flat", base + hour, spotId = "spot-1", spotName = "Manchester"),
        )
        val scooter = listOf(
            fact("c3", "bunnyhop", "flat", base + 2 * hour, spotId = "spot-1", spotName = "Manchester"),
        )

        val cross = Milestones.crossSport(skate + scooter)

        assertEquals(1, cross.count { it.kind == MilestoneKind.FIRST_CLIP_EVER })
        assertEquals(1, cross.count { it.kind == MilestoneKind.NEW_SPOT })
        assertEquals(1, cross.count { it.kind == MilestoneKind.SESSION })
        assertEquals(listOf("c1", "c2", "c3"), cross.single { it.kind == MilestoneKind.SESSION }.sessionClaimIds)
        assertTrue(cross.none { it.kind == MilestoneKind.FIRST_LANDED })
    }

    @Test
    fun `per-sport milestones stay inside their sport`() {
        // "ollie" means one thing on a skateboard and another on a scooter, so
        // the per-sport half is called once per sport and never merged.
        val skate = listOf(fact("c1", "ollie", "flat", base))
        val scooter = listOf(fact("c2", "ollie", "flat", base + hour))

        val skateLanded = Milestones.perSport(skate).filter { it.kind == MilestoneKind.FIRST_LANDED }
        val scooterLanded = Milestones.perSport(scooter).filter { it.kind == MilestoneKind.FIRST_LANDED }

        assertEquals(listOf("c1"), skateLanded.map { it.claimId })
        assertEquals(listOf("c2"), scooterLanded.map { it.claimId })
        assertTrue(Milestones.perSport(skate).none { it.kind == MilestoneKind.SESSION })
    }
}
