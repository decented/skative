package dev.forgesworn.skative.core

/**
 * Everything [Recommendations] and [Milestones] need about one claim: its
 * variant identity within a sport, its session and spot, and the evidence
 * [ProgressionRules] uses to reason about distinctness and timing. The app
 * layer builds these from [dev.forgesworn.skative.core.Claim] plus the source
 * video behind its clip. Both callers are scoped to a single sport already,
 * so the sport itself is not part of this fact.
 */
data class ClaimFact(
    val claimId: String,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String> = emptyList(),
    val sessionId: String,
    val spotId: String? = null,
    val spotName: String? = null,
    val evidence: ClaimEvidence,
) {
    val performedAt: Long get() = evidence.capturedAt
    val outcome: Outcome get() = evidence.outcome

    /** The trick, context and modifiers together, ignoring sport. */
    data class VariantId(val trickId: String, val contextId: String, val modifierIds: List<String>)

    val variantId: VariantId get() = VariantId(trickId, contextId, modifierIds)
}
