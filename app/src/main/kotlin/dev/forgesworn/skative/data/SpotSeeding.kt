package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotVocabulary

/**
 * Which seeded spots a launch should write, and which it must not touch.
 *
 * The seed files ship in the APK and change with it, so this runs on every
 * launch after an install or an upgrade. Three rules keep it from being
 * destructive:
 *
 * - a row the rider has edited is never rewritten, whatever the seed says.
 *   OpenStreetMap not knowing the gate code does not entitle it to delete the
 *   rider's note about it;
 * - a row that no seed wrote -- one that arrived as somebody's kind 30581, or
 *   that the rider typed into the add-clip flow -- is left alone too. The seed
 *   owns the ids it installed and nothing else;
 * - and a row whose current values came from a **community or owner record**
 *   is left alone as well. §12 says the newest record per id is what the app
 *   shows, so once one has been applied the row is that record's, not the
 *   seed's. Without this the park's own opening hours reverted to
 *   OpenStreetMap's silence on the day the rider updated the APK.
 *
 * Within those three rules the current seed re-asserts everything it owns, even
 * at the version that installed it: a shop that shipped in `gb-osm.json` as a
 * park has to become a shop the day `gb-shops-osm.json` arrives, and waiting
 * for somebody to bump a number in a generated file would leave it wrong.
 *
 * Pure, so the rules can be tested without a database or an APK.
 */
object SpotSeedPlan {

    /** What the database already holds about a row a seed may be about to write. */
    data class Existing(
        val id: String,
        /** The seed version that wrote it, or null if no seed did. */
        val seedVersion: Int?,
        val editedLocally: Boolean,
        /**
         * Whether any kind 30581 has been received for this spot.
         *
         * Not "whether one won": a record that lost the merge today may win it
         * tomorrow when its author becomes a verified owner, and either way
         * the row's values are the merge's business rather than the seed's.
         */
        val hasRecord: Boolean = false,
    )

    /** A spot to write, and the version to stamp on it. */
    data class Seeded(val spot: Spot, val seedVersion: Int)

    fun upserts(incoming: List<Spot>, version: Int?, existing: List<Existing>): List<Seeded> {
        val stamp = version ?: 0
        val byId = existing.associateBy { it.id }
        return incoming.mapNotNull { spot ->
            val row = byId[spot.id]
            when {
                row == null -> Seeded(spot, stamp)
                row.editedLocally -> null
                row.hasRecord -> null
                row.seedVersion == null -> null
                // >= and not >: the pass only runs when the install stamp
                // changes, and a *new* seed file at the same schema version
                // (gb-shops-osm.json beside gb-osm.json) has to be able to
                // correct a row the older file installed. A strictly older
                // seed is still refused, so a downgrade cannot walk backwards.
                stamp >= row.seedVersion -> Seeded(spot, stamp)
                else -> null
            }
        }
    }
}

/**
 * What "Withdraw my record" should do to the local `spots` row (§12).
 *
 * Withdrawing clears the rider's published record, but used to leave the
 * edited values sitting in the local row with `editedLocally` cleared -- the
 * row kept saying what the rider typed while no longer being marked as
 * theirs, so a future seed upgrade would silently overwrite it with no
 * warning at the moment the rider actually withdrew. This makes that visible
 * immediately instead:
 *
 * - a **seeded** spot ([seedSpot] non-null, i.e. the current seed file still
 *   knows this id) goes back to exactly what the seed says right now, and
 *   [editedLocally] clears -- a future seed upgrade is free to touch it again,
 *   which is honest because the rider has just said they are not asserting a
 *   different version any more;
 * - a spot the **rider created**, or a seeded id the current seed file no
 *   longer carries, has nothing to revert to, so the values are left exactly
 *   as they are and [editedLocally] stays true -- nothing but the rider's own
 *   next edit or publish should ever change the row again.
 *
 * Pure, so the rule can be tested without a database or the APK's assets.
 */
object SpotWithdrawPlan {
    /** The row to write, and whether it should still read as an edit the rider owns. */
    fun restore(current: Spot, seedSpot: Spot?): Pair<Spot, Boolean> =
        if (seedSpot != null) seedSpot to false else current to true
}

/**
 * The one-off repair for spots that were only ever a name.
 *
 * Before §12 a spot was a string typed on the tag screen, kept on the session
 * as `spotName`. Those sessions must keep working -- the rider's history says
 * where they skated and that is not something a schema change gets to lose --
 * so each distinct name becomes a real [Spot]: the rider's own, kind `street`,
 * no location, and from then on it behaves like any other spot in the
 * directory.
 *
 * Names are matched case- and whitespace-insensitively, so "the bank" and
 * "The Bank " are one spot rather than three.
 */
object LegacySpotNames {

    /** What the migration reads: a session, its free-text spot name, and whether it already has an id. */
    data class Session(val id: String, val spotName: String?, val spotId: String?)

    /** What it writes: the session's new spot id, and the spot itself when it had to be minted. */
    data class Fix(val sessionId: String, val spotId: String, val newSpot: Spot?)

    fun plan(sessions: List<Session>, existing: List<Spot>, mintId: () -> String): List<Fix> {
        val byName = existing.associateBy { key(it.name) }.toMutableMap()
        return sessions.mapNotNull { session ->
            val name = session.spotName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (session.spotId != null) return@mapNotNull null
            val known = byName[key(name)]
            if (known != null) {
                Fix(sessionId = session.id, spotId = known.id, newSpot = null)
            } else {
                val spot = Spot(
                    id = mintId(),
                    name = name,
                    geohash = null,
                    precision = 0,
                    kind = "street",
                    source = SpotVocabulary.SOURCE_USER,
                    status = SpotVocabulary.STATUS_UNKNOWN,
                )
                byName[key(name)] = spot
                Fix(sessionId = session.id, spotId = spot.id, newSpot = spot)
            }
        }
    }

    private fun key(name: String): String = name.trim().lowercase()
}

/**
 * The `#g` values a Spots subscription asks a relay for.
 *
 * A relay matches a tag value exactly, so "spots near me" has to be spelled as
 * a list of geohash prefixes. Precision 4 is about 20 km each way, which is
 * the right grain for a rider who has driven somewhere: one cell would leave
 * them blind at its edge, so the rider's own cell brings its eight neighbours
 * with it.
 *
 * The regions of spots the rider already holds are added, so a park they saved
 * on a trip keeps receiving edits and flags after they have driven home.
 *
 * Nothing finer than four characters is ever asked for, however precisely the
 * rider has chosen their area (§46): published spots carry `g` at 8, 6 and 4,
 * and a longer prefix would tell a relay more than a match needs. A chosen
 * area of five or six characters is asked for as its four-character cell. One
 * of three characters, a region about 150 km across, has no single cell at
 * this grain, so it is asked for as the 32 cells inside it, with no
 * neighbours -- which still reveals only the region. Those 32 fill
 * [MAX_REGIONS], so there the cap is [REGION_CAP] instead: up to
 * [REGION_EXTRA] of the rider's known-spot regions follow the children, or a
 * park they saved on a trip would stop receiving edits.
 *
 * Capped at [MAX_REGIONS], because a rider with spots all over the country
 * would otherwise hand a relay a filter it is entitled to refuse -- and the
 * rider's own region is put in first so the cap can never cost them the place
 * they are standing.
 */
object SpotRegions {

    /** As many prefixes as one REQ should carry. */
    const val MAX_REGIONS: Int = 32

    /** How many known-spot regions ride along after a region's 32 cells. */
    const val REGION_EXTRA: Int = 8

    /** The cap for a rider whose area is a region: its 32 cells and [REGION_EXTRA] more. */
    const val REGION_CAP: Int = MAX_REGIONS + REGION_EXTRA

    fun forSubscription(
        riderGeohash: String?,
        spotGeohashes: List<String>,
        precision: Int = Geohash.REGION_PRECISION,
    ): List<String> {
        val out = LinkedHashSet<String>()
        var cap = MAX_REGIONS
        riderGeohash?.takeIf { Geohash.decode(it) != null }?.let { here ->
            when {
                here.length >= precision -> {
                    val own = here.take(precision)
                    out += own
                    out += Geohash.neighbours(own)
                }
                here.length == precision - 1 -> {
                    Geohash.ALPHABET.forEach { out += here + it }
                    cap = REGION_CAP
                }
            }
        }
        spotGeohashes
            .filter { it.length >= precision && Geohash.decode(it) != null }
            .forEach { out += it.take(precision) }
        return out.take(cap)
    }

    /**
     * Whether a subscription built from these three inputs would ask a relay
     * for nothing at all -- the same emptiness [EventSync.filters] and
     * [SpotSync.start] check before opening a REQ (bug sweep 2026-09-15, "the
     * Events tab is empty").
     *
     * Deliberately built on [forSubscription] itself, rather than re-checking
     * `riderGeohash == null && knownGeohashes.isEmpty()` by hand: that check
     * would have nothing that made it stay in step if `forSubscription` ever
     * grew another way to contribute a region (review round 1), where calling
     * it directly cannot drift.
     *
     * `riderGeohash` is `here.value`, null until location is granted;
     * `knownGeohashes` is [SpotsRepository.riderRegions], empty until a spot
     * with a region is saved or claimed; `claimedSpotGeohashes` is
     * [SpotsRepository.claimedSpotGeohashes], the precision-8 fallback only
     * [EventSync] asks for. [SpotSync] has no third input of its own, so a
     * caller with nothing to pass for it passes an empty list.
     */
    fun subscribesToNothing(
        riderGeohash: String?,
        knownGeohashes: List<String>,
        claimedSpotGeohashes: List<String>,
    ): Boolean = forSubscription(riderGeohash, knownGeohashes).isEmpty() && claimedSpotGeohashes.isEmpty()
}

/**
 * The values a relay can actually be asked for about a spot (§12, §13).
 *
 * NIP-01 indexes **single-letter** tags and nothing else. `#spot` is four
 * letters, so a relay is free to ignore it -- and one that does not ignore it
 * rejects the REQ instead. Either way the two subscriptions built on it came
 * back empty: a park's ownership claims, and "what is on at my parks".
 *
 * Nothing new had to go on the wire. An ownership attestation's `d` is already
 * `ownership:<spot id>` and a verifier's `verifier:<spot id>`; a Skative
 * calendar event already carries `g` at the spot's own precision-8 geohash,
 * which is about twenty metres and so names one park rather than a region. The
 * `spot` tag stays on every event for readers; only what is *asked for*
 * changes.
 */
object SpotQueries {

    /** Precision 8: one park. Anything shorter is a region, not a place. */
    const val SPOT_PRECISION: Int = 8

    /**
     * The `#d` values that find every ownership and verifier attestation about
     * these spots.
     *
     * Both types, because either can make somebody the verified owner and a
     * device that only asked for one would not see the other's revocation.
     */
    fun ownershipIdentifiers(spotIds: List<String>): List<String> = spotIds
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .flatMap { listOf("ownership:$it", "verifier:$it") }

    /** The `#g` values that find events at exactly these spots. */
    fun spotGeohashes(geohashes: List<String>): List<String> = geohashes
        .map { it.trim() }
        .filter { it.length >= SPOT_PRECISION }
        .map { it.take(SPOT_PRECISION) }
        .distinct()
}
