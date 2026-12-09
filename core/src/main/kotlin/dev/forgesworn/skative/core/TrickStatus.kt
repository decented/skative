package dev.forgesworn.skative.core

/** Where the rider is on a trick, best first (§41), so `minOf` is the best of several. */
enum class TrickStatus { IN_THE_BAG, LANDED, SKETCHY, FAIL, BAIL, NOT_TRIED }

/** One row of the Tricks list: a catalogue trick and where the rider is at on it. */
data class TrickStatusRow(
    val trickId: String,
    val name: String,
    val family: String,
    val difficulty: Int,
    val status: TrickStatus,
    /** The distinct contexts with a variant of this trick at landed or better. */
    val landedContextCount: Int,
    /** A goal names the trick, or its best status is sketchy, fail or bail (as the Bag's "Working on"). */
    val workingOn: Boolean,
    /** The most distinct landed clips of any one variant of this trick, 0 if it was never landed. The paper bag ticks from it. */
    val bestLandedCount: Int = 0,
)

object TrickStatuses {

    /** One row per catalogue trick, claimed or not, in catalogue order. */
    fun forSport(
        catalogue: Catalogue,
        claims: List<ClaimFact>,
        goals: List<GoalFact>,
        settings: ProgressionSettings = ProgressionSettings(),
    ): List<TrickStatusRow> {
        val byTrick = claims.groupBy { it.trickId }
        val goalTricks = goals.map { it.trickId }.toSet()
        return catalogue.tricks.map { trick ->
            // Variants are keyed with their modifiers sorted: VariantId does not normalise their order.
            val variants = byTrick[trick.id].orEmpty()
                .groupBy { ClaimFact.VariantId(it.trickId, it.contextId, it.modifierIds.sorted()) }
                .map { (variant, facts) ->
                    val evidence = facts.map { it.evidence }
                    variant to (ProgressionRules.stateFor(evidence, settings) to evidence)
                }
            val bestLanded = variants.maxOfOrNull { (_, stateAndEvidence) ->
                ProgressionRules.distinctLandedCount(stateAndEvidence.second, settings)
            } ?: 0
            val statuses = variants.map { (_, stateAndEvidence) ->
                val (state, evidence) = stateAndEvidence
                when (state) {
                    ProgressionState.IN_THE_BAG -> TrickStatus.IN_THE_BAG
                    ProgressionState.LANDED -> TrickStatus.LANDED
                    else -> evidence.mapNotNull { attemptStatus(it.outcome) }.minOrNull() ?: TrickStatus.NOT_TRIED
                }
            }
            val best = statuses.minOrNull() ?: TrickStatus.NOT_TRIED
            TrickStatusRow(
                trickId = trick.id,
                name = trick.name,
                family = trick.family,
                difficulty = trick.difficulty,
                status = best,
                landedContextCount = variants
                    .filter { (_, stateAndEvidence) -> stateAndEvidence.first >= ProgressionState.LANDED }
                    .map { (variant, _) -> variant.contextId }
                    .toSet().size,
                workingOn = trick.id in goalTricks ||
                    best == TrickStatus.SKETCHY || best == TrickStatus.FAIL || best == TrickStatus.BAIL,
                bestLandedCount = bestLanded,
            )
        }
    }

    private fun attemptStatus(outcome: Outcome): TrickStatus? = when (outcome) {
        Outcome.SKETCHY -> TrickStatus.SKETCHY
        Outcome.FAIL -> TrickStatus.FAIL
        Outcome.BAIL -> TrickStatus.BAIL
        Outcome.LANDED -> null
    }
}

/** Which rows the Tricks list shows. */
enum class TrickListFilter { ALL, WORKING_ON, NOT_TRIED, LANDED, IN_THE_BAG }

/** One family of tricks in the Tricks list. */
data class TrickGroup(val familyId: String, val name: String, val rows: List<TrickStatusRow>)

object TrickListGrouping {

    /**
     * The rows that pass [filter], grouped by family. Groups run by their
     * easiest trick, then name; rows by difficulty, then name. A group left
     * empty by the filter is dropped.
     */
    fun group(rows: List<TrickStatusRow>, filter: TrickListFilter): List<TrickGroup> {
        val rowOrder = compareBy<TrickStatusRow>({ it.difficulty }, { it.name.lowercase() }, { it.trickId })
        return rows
            .filter { it.passes(filter) }
            .groupBy { it.family }
            .map { (family, members) ->
                TrickGroup(family, family.replaceFirstChar { it.uppercase() }, members.sortedWith(rowOrder))
            }
            .sortedWith(compareBy<TrickGroup>({ group -> group.rows.minOf { it.difficulty } }, { it.name }, { it.familyId }))
    }
}

/** Whether the row belongs under [filter]. The Tricks list's "Working on" label uses the same predicate as its filter. */
fun TrickStatusRow.passes(filter: TrickListFilter): Boolean = when (filter) {
    TrickListFilter.ALL -> true
    TrickListFilter.WORKING_ON -> workingOn
    TrickListFilter.NOT_TRIED -> status == TrickStatus.NOT_TRIED
    TrickListFilter.LANDED -> status == TrickStatus.LANDED || status == TrickStatus.IN_THE_BAG
    TrickListFilter.IN_THE_BAG -> status == TrickStatus.IN_THE_BAG
}
