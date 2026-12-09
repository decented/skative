package dev.forgesworn.skative.core

/**
 * How many of a variant's landed clips count separately (decisions-v0.2 §3).
 *
 * Distinctness is *not* transitive: A and B can share a source video while B
 * and C do not, so "walk the clips oldest first and keep the ones that clash
 * with nothing kept so far" can settle on a small early set and miss a larger
 * later one. With A(src1, 10:00), B(src2, 10:10), C(src1, 11:00) and
 * D(src3, 12:00) the greedy answer is {A, D} = 2, but {B, C, D} = 3 are
 * mutually distinct — and three is what the rider actually filmed.
 *
 * So this is a maximum-independent-set problem on the "is distinct from"
 * graph. The lists are tiny (one trick variant's landed clips), so up to
 * [EXACT_LIMIT] clips it is answered exactly by bitmask enumeration; beyond
 * that — a number no real bag has reached — it falls back to greedy run from
 * every possible starting clip, which is what the caller had before but
 * without the oldest-first blind spot.
 *
 * Shared by [ProgressionRules] and [Milestones] so the bag and the timeline
 * can never disagree about when a variant went in.
 */
object DistinctClips {

    /** Above this many landed clips the exact answer is no longer worth 2^n. */
    const val EXACT_LIMIT = 16

    /** The largest set of mutually distinct clips in [clips]. */
    fun maxDistinct(
        clips: List<ClaimEvidence>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): Int {
        if (clips.size <= 1) return clips.size
        val ordered = chronological(clips)
        return if (ordered.size <= EXACT_LIMIT) exactMax(ordered, settings) else greedyMax(ordered, settings)
    }

    /**
     * The clip that takes the rider to [target] mutually distinct clips, or
     * null if [clips] never gets there. Chronological, so the milestone lands
     * on the clip that earned it rather than on the last one filmed.
     */
    fun clipReaching(
        clips: List<ClaimEvidence>,
        target: Int,
        settings: ProgressionSettings = ProgressionSettings(),
    ): ClaimEvidence? {
        if (target <= 0) return null
        val ordered = chronological(clips)
        for (index in ordered.indices) {
            if (maxDistinct(ordered.subList(0, index + 1), settings) >= target) return ordered[index]
        }
        return null
    }

    private fun chronological(clips: List<ClaimEvidence>): List<ClaimEvidence> =
        clips.sortedWith(compareBy({ it.capturedAt }, { it.claimId }))

    /**
     * Exact maximum independent set by subset enumeration. `independent[mask]`
     * is built from the mask without its lowest set bit, so each of the 2^n
     * subsets costs one lookup rather than a pairwise scan.
     */
    private fun exactMax(clips: List<ClaimEvidence>, settings: ProgressionSettings): Int {
        val n = clips.size
        val distinctWith = IntArray(n) { i ->
            var bits = 0
            for (j in 0 until n) {
                if (i != j && ProgressionRules.isDistinct(clips[i], clips[j], settings)) bits = bits or (1 shl j)
            }
            bits
        }
        val independent = BooleanArray(1 shl n)
        independent[0] = true
        var best = 0
        for (mask in 1 until (1 shl n)) {
            val lowest = Integer.numberOfTrailingZeros(mask)
            val rest = mask and (mask - 1)
            if (!independent[rest]) continue
            if (rest and distinctWith[lowest].inv() != 0) continue
            independent[mask] = true
            val size = Integer.bitCount(mask)
            if (size > best) best = size
        }
        return best
    }

    /** Greedy, but run from every starting clip and not just the oldest. */
    private fun greedyMax(clips: List<ClaimEvidence>, settings: ProgressionSettings): Int {
        var best = 0
        for (start in clips.indices) {
            val kept = mutableListOf(clips[start])
            for (index in clips.indices) {
                if (index == start) continue
                val candidate = clips[index]
                if (kept.all { ProgressionRules.isDistinct(it, candidate, settings) }) kept += candidate
            }
            if (kept.size > best) best = kept.size
        }
        return best
    }
}
