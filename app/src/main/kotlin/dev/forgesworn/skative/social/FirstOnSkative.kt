package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Visibility as WireVisibility

/**
 * Who landed each trick first at a spot, derived at read time from the claims
 * this device already holds there (decisions-v0.2 §25e, marketing-v0.2 §2).
 *
 * "First on Skative", never "first ever": the app only knows what it has
 * synced, which is this device's own claims and whatever remote claims
 * [FeedSync] has mirrored -- there is no query to a relay here, nothing is
 * stored, and nothing goes on the wire. Callers must already have scoped
 * [remoteClaims] (and [ownClaims], for the timeline's case) to one spot's
 * *exact* id, the same rule [FriendsAtSpot] applies to its own list: the 5 km
 * geohash prefix every claim can carry is a "near here" answer, and "first
 * landed here" has to be about the one place. This object has no geohash
 * logic of its own for exactly that reason -- there is nothing here to opt
 * back into the fallback by accident.
 *
 * Grouped by sport and trick id together, [dev.forgesworn.skative.core
 * .Milestones.perSport]'s reason: trick ids collide across sports (a
 * scooter's bunnyhop must never read as beating a skateboard's), and a spot
 * that hosts more than one sport is the common case, not the exception.
 *
 * A rider's own Public claim can echo back as a *remote* claim too --
 * [dev.forgesworn.skative.data.db.RemoteClaimDao.observeAtSpot]'s allow-list
 * is "me or a friend", so a relay handing the rider their own claim back
 * mirrors it into the same table their own scrapbook already has it in.
 * Left unfiltered, that mirror would compete with the rider's own claim as
 * if a stranger had made it -- rendering "by <shortkey>" instead of "you",
 * and costing the timeline its milestone, since [Entry.ownClaimId] is only
 * ever set by the *own* side winning. [choose] takes [me] and drops any
 * remote claim it authored before comparing, for exactly that reason.
 */
object FirstOnSkative {

    /** One trick's earliest landed claim at a spot, whoever made it. */
    data class Entry(
        val sportId: String,
        val trickId: String,
        val label: String,
        /** Null when the earliest claim is this device's own. */
        val riderPubkey: String? = null,
        /**
         * The id of the own claim that won, set exactly when [riderPubkey]
         * is null. Lets a caller ask "is *this* claim of mine the one that
         * won" -- the rider's own timeline milestone needs that; the spot
         * page's one line per trick does not.
         */
        val ownClaimId: String? = null,
        /** ISO local date (`YYYY-MM-DD`): the claim's own performed date, or the day it was recorded if it had none. */
        val date: String,
    )

    private data class Candidate(
        val sportId: String,
        val trickId: String,
        val label: String,
        val riderPubkey: String?,
        val ownClaimId: String?,
        val date: String?,
        val createdAtMillis: Long,
    ) {
        val orderDate: String get() = date ?: SessionGrouper.localDate(createdAtMillis)
    }

    /**
     * One entry per trick landed at the spot.
     *
     * Earliest by the day it was performed -- a remote claim only ever says
     * that to day precision (§4's `performed` tag), so that is the finest
     * comparison the two sides can honestly share. Ties -- the common case,
     * two claims on the same day, or a claim that carries no performed date
     * at all -- are broken by when the claim was created: saved locally for
     * an own claim, published for a remote one.
     *
     * A non-landed claim (bail, fail, sketchy: §20a, §30) never counts, and
     * nor does a remote claim that is not Public -- "first on Skative" is a
     * public record, so a Friends-tier claim this device happens to hold does
     * not get to win it, even though it is a claim the device genuinely
     * holds. An own claim counts whatever its own visibility: this device
     * already knows it happened. A remote claim authored by [me] is dropped
     * outright -- it is the rider's own claim mirrored back, not a second
     * rider (see the class doc).
     */
    fun choose(ownClaims: List<Claim>, remoteClaims: List<RemoteClaim>, me: String): List<Entry> {
        val candidates = mutableListOf<Candidate>()
        for (claim in ownClaims) {
            if (claim.outcome != Outcome.LANDED) continue
            candidates += Candidate(
                sportId = claim.sport.id,
                trickId = claim.trickId,
                label = claim.label,
                riderPubkey = null,
                ownClaimId = claim.id,
                date = SessionGrouper.localDate(claim.performedAt),
                createdAtMillis = claim.claimedAt,
            )
        }
        for (claim in remoteClaims) {
            if (claim.outcome != ClaimOutcome.LANDED) continue
            if (claim.visibility != WireVisibility.PUBLIC) continue
            if (claim.authorPubkey.equals(me, ignoreCase = true)) continue
            candidates += Candidate(
                sportId = claim.sport,
                trickId = claim.trickId,
                label = claim.title,
                riderPubkey = claim.authorPubkey,
                ownClaimId = null,
                // A Nostr event's created_at is seconds since the epoch;
                // every other clock this derivation reads is milliseconds.
                date = claim.performed,
                createdAtMillis = claim.createdAt * 1000,
            )
        }
        return candidates
            .groupBy { it.sportId to it.trickId }
            .values
            .mapNotNull { group -> group.minWithOrNull(compareBy({ it.orderDate }, { it.createdAtMillis })) }
            .map { winner ->
                Entry(
                    sportId = winner.sportId,
                    trickId = winner.trickId,
                    label = winner.label,
                    riderPubkey = winner.riderPubkey,
                    ownClaimId = winner.ownClaimId,
                    date = winner.orderDate,
                )
            }
            .sortedWith(compareBy({ it.date }, { it.sportId }, { it.trickId }))
    }
}
