package dev.forgesworn.skative.core

/** Where the rider is with one trick variant. */
enum class ProgressionState {
    UNATTEMPTED,
    ATTEMPTING,
    LANDED,
    IN_THE_BAG,
}

/**
 * Tunables for the in-the-bag rule. [inTheBagCount] is exposed in settings
 * (decisions-v0.2 §3, default three).
 */
data class ProgressionSettings(
    val inTheBagCount: Int = DEFAULT_IN_THE_BAG_COUNT,
    val distinctGapMs: Long = DEFAULT_DISTINCT_GAP_MS,
) {
    companion object {
        const val DEFAULT_IN_THE_BAG_COUNT = 3
        const val DEFAULT_DISTINCT_GAP_MS = 30 * 60 * 1000L
    }
}

/**
 * The facts about one claim that the in-the-bag rule needs: which source video
 * it came from, when that was filmed, which session it belongs to, and whether
 * it was landed.
 */
data class ClaimEvidence(
    val claimId: String,
    val sourceSha256: String,
    val capturedAt: Long,
    val sessionId: String,
    val outcome: Outcome,
)

/**
 * The progression rules from decisions-v0.2 §3.
 *
 * A variant is *in the bag* once there are [ProgressionSettings.inTheBagCount]
 * distinct landed clips of it. Two clips are distinct when they come from
 * different source videos, and then either belong to different sessions or
 * were filmed at least thirty minutes apart. Two clips out of one source video
 * are never distinct, whatever session they sit in -- see [isDistinct].
 * Bail clips are evidence of attempting only.
 */
object ProgressionRules {

    fun stateFor(
        claims: List<ClaimEvidence>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): ProgressionState {
        if (claims.isEmpty()) return ProgressionState.UNATTEMPTED
        val distinctLanded = distinctLandedCount(claims, settings)
        return when {
            distinctLanded >= settings.inTheBagCount -> ProgressionState.IN_THE_BAG
            distinctLanded > 0 -> ProgressionState.LANDED
            else -> ProgressionState.ATTEMPTING
        }
    }

    /**
     * How many mutually distinct landed clips there are, capped by nothing.
     *
     * Delegated to [DistinctClips] because distinctness is not transitive:
     * counting greedily from the oldest clip can undercount a bag the rider
     * has genuinely filled.
     */
    fun distinctLandedCount(
        claims: List<ClaimEvidence>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): Int = DistinctClips.maxDistinct(claims.filter { it.outcome == Outcome.LANDED }, settings)

    fun statesByVariant(
        claimsByVariant: Map<TrickVariantKey, List<ClaimEvidence>>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): Map<TrickVariantKey, ProgressionState> =
        claimsByVariant.mapValues { (_, claims) -> stateFor(claims, settings) }

    /**
     * Whether two landed clips count separately towards the in-the-bag
     * threshold.
     *
     * One source video is one land, whatever else is true of the two clips.
     * §3's wording ("different source video sha256 **and** capture times at
     * least 30 minutes apart, **or** different sessions") read literally let a
     * session difference stand on its own -- and §3 also makes sessions
     * editable, which `ScrapbookRepository.moveClaimToSession` implements. So
     * a rider who trimmed two clips of one kickflip out of a single recording
     * and pulled one of them into a session of its own had two "distinct"
     * lands off one take, and was a third of the way to the bag for filming
     * the trick once. In an app whose whole proposition is evidence of
     * progression, the rule that says "you actually did it three times" cannot
     * be satisfiable from one take by an edit the rider makes afterwards.
     *
     * So: same source video, never distinct. Otherwise §3 as written -- a
     * different session, or half an hour between them.
     */
    internal fun isDistinct(a: ClaimEvidence, b: ClaimEvidence, settings: ProgressionSettings): Boolean {
        if (a.sourceSha256 == b.sourceSha256) return false
        if (a.sessionId != b.sessionId) return true
        return kotlin.math.abs(a.capturedAt - b.capturedAt) >= settings.distinctGapMs
    }
}
