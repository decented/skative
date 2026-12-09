package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Distinctness is not transitive, so the count has to be a maximum
 * independent set and not a greedy walk from the oldest clip
 * (decisions-v0.2 §3).
 */
class DistinctClipsTest {

    private val minute = 60 * 1000L
    private val base = 1_700_000_000_000L

    private fun landed(id: String, sha: String, minutes: Long, session: String = "s1") = ClaimEvidence(
        claimId = id,
        sourceSha256 = sha,
        capturedAt = base + minutes * minute,
        sessionId = session,
        outcome = Outcome.LANDED,
    )

    @Test
    fun `no clips are no distinct clips`() {
        assertEquals(0, DistinctClips.maxDistinct(emptyList()))
    }

    @Test
    fun `a set the oldest-first walk undercounts is counted in full`() {
        // A and B share a ten-minute window, A and C share a source video, so
        // starting at A can only ever reach two -- but B, C and D are three.
        val clips = listOf(
            landed("A", "src1", 0),
            landed("B", "src2", 10),
            landed("C", "src1", 60),
            landed("D", "src3", 120),
        )
        assertEquals(3, DistinctClips.maxDistinct(clips))
    }

    @Test
    fun `the clip that reaches the threshold is the one that earned it`() {
        val clips = listOf(
            landed("A", "src1", 0),
            landed("B", "src2", 10),
            landed("C", "src1", 60),
            landed("D", "src3", 120),
        )
        assertEquals("D", DistinctClips.clipReaching(clips, 3)?.claimId)
        assertEquals("C", DistinctClips.clipReaching(clips, 2)?.claimId)
        assertNull(DistinctClips.clipReaching(clips, 4))
    }

    @Test
    fun `clips in different sessions are all distinct however close together`() {
        val clips = (1..20).map { landed("c$it", "src$it", it.toLong(), session = "s$it") }
        assertEquals(20, DistinctClips.maxDistinct(clips))
    }

    @Test
    fun `twenty clips out of one recording are one land, sessions or no sessions`() {
        // Sessions are editable (§3), so "different session" on its own is a
        // rule the rider can satisfy by hand from a single take.
        val clips = (1..20).map { landed("c$it", "src", it.toLong(), session = "s$it") }
        assertEquals(1, DistinctClips.maxDistinct(clips))
    }

    @Test
    fun `beyond the exact limit the greedy fallback still beats oldest-first`() {
        // The same four-clip trap, padded past EXACT_LIMIT with clips that are
        // distinct from everything, so the answer is three plus the padding.
        val trap = listOf(
            landed("A", "src1", 0),
            landed("B", "src2", 10),
            landed("C", "src1", 60),
            landed("D", "src3", 120),
        )
        val padding = (1..14).map { landed("p$it", "pad$it", 0, session = "pad$it") }
        assertEquals(17, DistinctClips.maxDistinct(trap + padding))
    }
}
