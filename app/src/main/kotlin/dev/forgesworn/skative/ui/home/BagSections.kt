package dev.forgesworn.skative.ui.home

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.data.ClaimDetail

/**
 * How the Bag divides a sport's claims (decisions-v0.2 §14, "bails are
 * celebrated").
 *
 * Two rules, and the tension between them is the whole point of this object
 * existing rather than a couple of `filter` calls in the view model:
 *
 * - **The state grids are computed from every claim, bails included.** A bail
 *   is evidence of *attempting* -- that is [dev.forgesworn.skative.core.ProgressionRules]'
 *   rule and §14 restates it -- so a variant a rider has only ever slammed on
 *   still shows as being worked on. Filtering bails out before the progression
 *   ran would quietly delete that.
 * - **The grids' faces and the Bails section are separate.** A variant's square
 *   shows its newest *landed* clip where there is one, because the grid is
 *   about what the rider can do; the bails get their own section, because §14
 *   says they are worth keeping and a slam hidden inside a "working on it"
 *   square is not kept, it is filed.
 */
object BagSections {

    /** An exact whole-set repeat, never a subset of the displayed progression collection. */
    fun repeatsWholeCollection(recentIds: List<String>, collectionIds: List<String>): Boolean =
        recentIds.isNotEmpty() && recentIds.toSet() == collectionIds.toSet()


    /**
     * Own bail clips, newest first: one card per clip, not per variant.
     *
     * Per clip because a bail is an event rather than a state -- three slams
     * on the same rail are three things that happened, and collapsing them
     * into one square would be the grid's logic applied to a section that
     * exists precisely because the grid's logic loses them.
     */
    fun bails(claims: List<ClaimDetail>): List<ClaimDetail> = claims
        // Both not-landed outcomes, in one section: §20a keeps "Fails & Bails"
        // as bail and fail together. §30 added a third not-landed outcome,
        // sketchy, with a section of its own, so this asks for the two by
        // name now rather than `!= LANDED`: a clip must not fall into the
        // only section left that used to catch everything not landed.
        .filter { it.claim.outcome.isFailOrBail }
        .sortedByDescending { it.claim.performedAt }

    /**
     * Own sketchy clips, newest first: one card per clip, not per variant
     * (§30), for the same reason [bails] is.
     */
    fun sketchy(claims: List<ClaimDetail>): List<ClaimDetail> = claims
        .filter { it.claim.outcome == Outcome.SKETCHY }
        .sortedByDescending { it.claim.performedAt }

    /**
     * The claims the per-variant progression is computed from: all of them.
     *
     * A function rather than the caller simply using the list it already has,
     * so that the decision is written down and a future filter cannot be added
     * upstream of the progression without this test failing.
     */
    fun progressionInput(claims: List<ClaimDetail>): List<ClaimDetail> = claims

    /**
     * The clip whose sticker faces a variant in the grid: its newest landed
     * one, or its newest clip at all when nothing has been landed yet.
     *
     * Ties on time (clips cut from one source share it) go to the greatest
     * claim id, so the face is the same whatever order the list came in --
     * the Bag screen and the player each ask, and must get the same answer.
     */
    fun face(details: List<ClaimDetail>): ClaimDetail? =
        details.filter { it.claim.outcome == Outcome.LANDED }.maxWithOrNull(NEWEST_THEN_ID)
            ?: details.maxWithOrNull(NEWEST_THEN_ID)

    private val NEWEST_THEN_ID: Comparator<ClaimDetail> =
        compareBy<ClaimDetail> { it.claim.performedAt }.thenBy { it.claim.id }
}
