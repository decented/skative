package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.ClaimOutcome as WireOutcome
import dev.forgesworn.skative.protocol.Visibility as WireVisibility

/**
 * The local scrapbook's [Claim] as the kind 30580 of decisions v0.2 section 6.
 *
 * The privacy rules of section 4 are applied here, once, rather than at each
 * call site: the performance is published as a **date** and never a time, and
 * a spot contributes a geohash only if it has one -- truncated by
 * [SkativeClaim] to precision 5, about 5 km.
 *
 * [blobHash] and [blobUrls] come from the Blossom upload rather than from the
 * local file, because for a Friends claim the blob is the *encrypted* one and
 * its hash is deliberately not the clip's.
 */
object ClaimMapping {

    fun toWire(
        claim: Claim,
        clip: Clip?,
        spot: Spot?,
        blobHash: String?,
        blobUrls: List<String>,
        stickerUrl: String? = null,
        /**
         * The names for the brands the claim tags, when the device knows them
         * (§17). Absent names cost nothing: the id is what a page resolves,
         * and the name is a courtesy to clients without the directory.
         */
        brandNames: Map<String, String> = emptyMap(),
        /**
         * Whether the friend credited as the filmer has confirmed it
         * themselves -- a `role` = `filmer` vouch from their key on this claim
         * (§3, §15). What it gates is [exactFilmer]; the caller reads the
         * vouches table, because this is a mapping and not a query.
         */
        filmerConfirmed: Boolean = false,
    ): SkativeClaim = SkativeClaim(
        id = claim.id,
        sport = claim.sport.id,
        trick = claim.trickId,
        context = claim.contextId.takeIf { it.isNotBlank() },
        modifiers = claim.modifierIds,
        label = claim.label.takeIf { it.isNotBlank() },
        // The date as it was when the claim was made, not as this phone's zone
        // reads it today: it is inside the content hash every vouch binds to.
        performed = claim.performedDate ?: SessionGrouper.localDate(claim.performedAt),
        clipHash = blobHash,
        urls = blobUrls,
        image = stickerUrl,
        // Capped here as well as in SkativeClaim.toTags: the mapped object is
        // what gets logged, exported and diffed, and a precise geohash sitting
        // in it would be a leak waiting for the next code path to publish it.
        geohash = spot?.geohash?.takeIf { it.isNotBlank() }
            ?.take(SkativeClaim.MAX_GEOHASH_PRECISION)?.lowercase(),
        // The spot id and name are the one thing that pins a rider more
        // precisely than the geohash cap allows, so whether they go out is a
        // tier decision: a Friends claim only ever reaches trusted friends,
        // gift-wrapped, so it may always carry the exact spot; a Public claim
        // is world-readable, so it carries it only when the rider opted in
        // for this claim (the share sheet's "Show which park this was at").
        spot = exactSpot(claim, spot)?.id,
        spotName = exactSpot(claim, spot)?.name?.takeIf { it.isNotBlank() },
        // §3, §6: who held the camera. A tier decision like the spot, and for
        // a related reason -- see [exactFilmer].
        filmer = exactFilmer(claim, filmerConfirmed),
        // The spot's rule again: a session id links every claim of one
        // afternoon, so one Public claim that shows its park names the park
        // for all the others that withheld it. Carried where the exact spot
        // would be, and nowhere else. Outside the content hash.
        session = claim.sessionId.takeIf { it.isNotBlank() && exactSpotAllowed(claim) },
        visibility = wireVisibility(claim.visibility),
        // §14 and §20a: a bail or a fail is shared exactly like anything
        // else, and says so. The tags are outside the content hash, so
        // re-tagging one does not orphan the vouches already on it.
        outcome = wireOutcome(claim.outcome),
        // §17: whose board is in the clip. The rider's own word, tagged at
        // every tier -- unlike the spot, it says nothing about where they
        // were -- and outside the content hash, so tagging one afterwards
        // does not invalidate a witness's vouch.
        brandIds = claim.brandIds,
        brandNames = brandNames.filterKeys { it in claim.brandIds },
        caption = claim.caption.orEmpty(),
        contentWarningU18 = claim.notForU18,
        // §42: the whole-train blob an accepted offer's clip came as. Only a
        // hash -- the train itself goes no further than the filmer sent it --
        // and what lets the filmer's vouch, bound to the claim with that blob
        // as its clip, keep counting on the cut that is shared instead.
        source = clip?.sourceBlobSha256?.takeIf { !it.equals(blobHash, ignoreCase = true) },
    )

    /** The spot to publish exactly, or null when this tier and choice say not to. */
    private fun exactSpot(claim: Claim, spot: Spot?): Spot? = spot?.takeIf { exactSpotAllowed(claim) }

    /** Whether this tier and choice let the claim say exactly where it was. */
    private fun exactSpotAllowed(claim: Claim): Boolean = when (claim.visibility) {
        Visibility.FRIENDS -> true
        Visibility.PUBLIC -> claim.showSpotPublicly
        Visibility.PRIVATE -> false
    }

    /**
     * The filmer to name on the wire, or null when this tier and this
     * confirmation say not to (§3).
     *
     * The spot's rule with a different second half. A Friends claim goes
     * gift-wrapped to trusted friends only, so it may always carry the credit
     * -- that delivery *is* the request to confirm it. A Public claim is
     * world-readable, and naming somebody else's key in the open is theirs to
     * agree to, so it carries the credit only once they have said so
     * themselves. A Private claim names nobody, because it goes nowhere.
     *
     * Lower-cased here as well as in [SkativeClaim.toTags]: the mapped object
     * is what gets logged, exported and diffed, and two spellings of one key
     * is how a comparison quietly stops matching.
     */
    private fun exactFilmer(claim: Claim, confirmed: Boolean): String? {
        val filmer = claim.filmedByPubkey?.takeIf { it.isNotBlank() }?.lowercase() ?: return null
        return when (claim.visibility) {
            Visibility.FRIENDS -> filmer
            Visibility.PUBLIC -> filmer.takeIf { confirmed }
            Visibility.PRIVATE -> null
        }
    }

    /**
     * :core's three outcomes as the wire's (§20a).
     *
     * Spelled out rather than mapped by name, for the reason
     * [wireVisibility] is: the two enums are allowed to diverge, and a
     * `valueOf` would turn that divergence into a crash on a rider's phone
     * rather than a compile error here.
     */
    fun wireOutcome(outcome: Outcome): WireOutcome = when (outcome) {
        Outcome.LANDED -> WireOutcome.LANDED
        Outcome.BAIL -> WireOutcome.BAIL
        Outcome.FAIL -> WireOutcome.FAIL
        Outcome.SKETCHY -> WireOutcome.SKETCHY
    }

    fun localOutcome(outcome: WireOutcome): Outcome = when (outcome) {
        WireOutcome.LANDED -> Outcome.LANDED
        WireOutcome.BAIL -> Outcome.BAIL
        WireOutcome.FAIL -> Outcome.FAIL
        WireOutcome.SKETCHY -> Outcome.SKETCHY
    }

    fun wireVisibility(visibility: Visibility): WireVisibility = when (visibility) {
        Visibility.PRIVATE -> WireVisibility.PRIVATE
        Visibility.FRIENDS -> WireVisibility.FRIENDS
        Visibility.PUBLIC -> WireVisibility.PUBLIC
    }

    fun localVisibility(visibility: WireVisibility): Visibility = when (visibility) {
        WireVisibility.PRIVATE -> Visibility.PRIVATE
        WireVisibility.FRIENDS -> Visibility.FRIENDS
        WireVisibility.PUBLIC -> Visibility.PUBLIC
    }
}
