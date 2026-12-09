package dev.forgesworn.skative.core

/** The kinds of milestone a rider's timeline can hold (spec §18). */
enum class MilestoneKind {
    FIRST_CLIP_EVER,
    FIRST_LANDED,
    FIRST_ON_NEW_CONTEXT,
    IN_THE_BAG,
    NEW_SPOT,
    SESSION,
    /**
     * "First on record: <trick> at <spot>" (decisions-v0.2 §25e).
     *
     * Never produced by [Milestones]: unlike every other kind here, whether an
     * own claim earned this one turns on claims other devices published, not
     * on the rider's own claims alone, so it cannot be a pure function of
     * [ClaimFact]. `TimelineViewModel` builds it directly from
     * `dev.forgesworn.skative.social.FirstOnSkative`. The kind exists here
     * only so the timeline's rendering (icon, row shape) is one switch, the
     * same as every other milestone.
     */
    FIRST_ON_RECORD,
}

/**
 * One entry in the timeline. Which fields are populated depends on [kind]:
 * variant milestones carry [trickId]/[contextId]/[modifierIds], [NEW_SPOT]
 * carries [spotId]/[spotName], and [SESSION] carries [sessionId] and
 * [sessionClaimIds].
 */
data class Milestone(
    val kind: MilestoneKind,
    val at: Long,
    val trickId: String? = null,
    val contextId: String? = null,
    val modifierIds: List<String> = emptyList(),
    val spotId: String? = null,
    val spotName: String? = null,
    val sessionId: String? = null,
    val claimId: String? = null,
    val sessionClaimIds: List<String> = emptyList(),
)

/**
 * Builds the chronological milestone history a rider's timeline shows (spec
 * §18): the first clip ever, the first landing of each variant, the first
 * time an already-landed trick appears on a fresh context, the clip that
 * puts a variant in the bag, each spot's first use, and one entry per
 * session.
 *
 * It has two entry points because the milestones do not all live at the same
 * scope. A rider has one first clip ever, one first visit to a spot, and one
 * session per evening even if they filmed skate and scooter in it (§9), so
 * [crossSport] runs once over every claim regardless of sport. Trick ids, on
 * the other hand, collide across sports — sixty-nine of them do — so
 * [perSport] must be called with one sport's claims at a time or a scooter
 * bunnyhop would land a skateboard's ollie in the bag.
 */
object Milestones {

    /**
     * Every milestone for a single sport's claims: [crossSport] and
     * [perSport] together. Correct only when [claims] really is the rider's
     * whole history; a timeline spanning sports must call the two halves
     * separately.
     */
    fun fromClaims(
        claims: List<ClaimFact>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): List<Milestone> = sorted(crossSport(claims) + perSport(claims, settings))

    /**
     * The milestones that belong to the rider rather than to a sport:
     * [MilestoneKind.FIRST_CLIP_EVER], [MilestoneKind.NEW_SPOT] and
     * [MilestoneKind.SESSION]. Pass the union of every sport's claims — split
     * per sport, a rider who skates and scoots would be told twice that they
     * had found a new spot.
     */
    fun crossSport(claims: List<ClaimFact>): List<Milestone> {
        if (claims.isEmpty()) return emptyList()
        val chronological = claims.sortedWith(compareBy({ it.performedAt }, { it.claimId }))
        val milestones = mutableListOf<Milestone>()

        val first = chronological.first()
        milestones += Milestone(kind = MilestoneKind.FIRST_CLIP_EVER, at = first.performedAt, claimId = first.claimId)

        val seenSpots = mutableSetOf<String>()
        for (fact in chronological) {
            val spotId = fact.spotId ?: continue
            if (seenSpots.add(spotId)) {
                milestones += Milestone(
                    kind = MilestoneKind.NEW_SPOT,
                    at = fact.performedAt,
                    spotId = spotId,
                    spotName = fact.spotName,
                    claimId = fact.claimId,
                )
            }
        }

        for ((sessionId, facts) in chronological.groupBy { it.sessionId }) {
            val ordered = facts.sortedWith(compareBy({ it.performedAt }, { it.claimId }))
            milestones += Milestone(
                kind = MilestoneKind.SESSION,
                at = ordered.first().performedAt,
                sessionId = sessionId,
                sessionClaimIds = ordered.map { it.claimId },
            )
        }

        return sorted(milestones)
    }

    /**
     * The milestones that are about a trick: [MilestoneKind.FIRST_LANDED],
     * [MilestoneKind.FIRST_ON_NEW_CONTEXT] and [MilestoneKind.IN_THE_BAG].
     * Pass one sport's claims; trick ids are only unique within a sport.
     */
    fun perSport(
        claims: List<ClaimFact>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): List<Milestone> {
        if (claims.isEmpty()) return emptyList()
        val chronological = claims.sortedWith(compareBy({ it.performedAt }, { it.claimId }))
        val milestones = mutableListOf<Milestone>()

        val byVariant = chronological.groupBy { it.variantId }
        for ((variant, facts) in byVariant) {
            val firstLanded = facts.firstOrNull { it.outcome == Outcome.LANDED } ?: continue
            milestones += Milestone(
                kind = MilestoneKind.FIRST_LANDED,
                at = firstLanded.performedAt,
                trickId = variant.trickId,
                contextId = variant.contextId,
                modifierIds = variant.modifierIds,
                claimId = firstLanded.claimId,
            )
        }

        val landedContextsByTrick = mutableMapOf<String, MutableSet<String>>()
        for (fact in chronological.filter { it.outcome == Outcome.LANDED }) {
            val seenContexts = landedContextsByTrick.getOrPut(fact.trickId) { mutableSetOf() }
            if (seenContexts.isNotEmpty() && fact.contextId !in seenContexts) {
                milestones += Milestone(
                    kind = MilestoneKind.FIRST_ON_NEW_CONTEXT,
                    at = fact.performedAt,
                    trickId = fact.trickId,
                    contextId = fact.contextId,
                    claimId = fact.claimId,
                )
            }
            seenContexts += fact.contextId
        }

        for ((variant, facts) in byVariant) {
            val landed = facts.filter { it.outcome == Outcome.LANDED }
            val byEvidence = landed.associateBy { it.evidence }
            val reached = DistinctClips.clipReaching(landed.map { it.evidence }, settings.inTheBagCount, settings)
            val fact = reached?.let { byEvidence[it] } ?: continue
            milestones += Milestone(
                kind = MilestoneKind.IN_THE_BAG,
                at = fact.performedAt,
                trickId = variant.trickId,
                contextId = variant.contextId,
                modifierIds = variant.modifierIds,
                claimId = fact.claimId,
            )
        }

        return sorted(milestones)
    }

    private fun sorted(milestones: List<Milestone>): List<Milestone> = milestones.sortedWith(
        compareBy({ it.at }, { it.kind.ordinal }, { it.trickId ?: "" }, { it.contextId ?: "" }),
    )
}
