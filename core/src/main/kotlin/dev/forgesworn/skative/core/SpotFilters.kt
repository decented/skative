package dev.forgesworn.skative.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * What a rider is looking for when they open the Spots tab: somewhere to
 * skate, a street spot, a shop, or the firm that built the park they are
 * standing in (decisions-v0.2 §12, §13).
 *
 * Coarser than [Spot.kind] on purpose. A rider does not want to tick "bowl"
 * and "pump-track" and "diy" separately to mean "a park"; they want the
 * buttons the decisions name, and the kinds a record may carry that this build
 * has never heard of fall into [PARKS] rather than out of the list.
 *
 * [BUSINESSES] is one group for builders and suppliers rather than two,
 * because the difference between a firm that pours concrete and one that sells
 * you a ramp is not a difference a rider filters on -- both are people to ring
 * about equipment, and both are told apart on the row itself.
 */
enum class SpotKindGroup(val label: String) {
    PARKS("Parks"),
    STREET("Street"),
    SHOPS("Shops"),
    BUSINESSES("Builders & suppliers"),

    /**
     * Brands (§17): a company whose boards are under people, not a place.
     *
     * Its own group rather than folded into [BUSINESSES], because a rider
     * ticking "Builders & suppliers" is looking for somebody to ring about
     * concrete and a rider ticking "Brands" is looking at what is under their
     * feet -- and because [BUSINESSES] decides which *actions* a listing gets,
     * which a brand does not share.
     */
    BRANDS("Brands"),

    /**
     * Coaches (§21a): people, not places.
     *
     * Its own chip under Businesses rather than inside [BUSINESSES], because
     * a rider ticking "Builders & suppliers" wants somebody to ring about
     * concrete and a rider ticking "Coaches" wants a lesson -- and because a
     * coach's listing shows things no other business listing does (formats, a
     * minimum group size, the venues that vouch for them).
     */
    COACHES("Coaches"),
    ;

    companion object {
        fun of(kind: String): SpotKindGroup = when (kind.lowercase()) {
            "street" -> STREET
            SpotVocabulary.KIND_SHOP -> SHOPS
            SpotVocabulary.KIND_BUILDER, SpotVocabulary.KIND_SUPPLIER -> BUSINESSES
            SpotVocabulary.KIND_BRAND -> BRANDS
            SpotVocabulary.KIND_COACH -> COACHES
            else -> PARKS
        }
    }
}

/**
 * What the Spots tab is currently showing.
 *
 * Empty sets mean "no opinion", not "nothing": a rider who has ticked no kind
 * is looking at everything, which is the only reading that makes the first
 * open of the tab useful.
 */
data class SpotFilter(
    val kinds: Set<SpotKindGroup> = emptySet(),
    val sports: Set<String> = emptySet(),
    val indoor: Boolean = false,
    val openNow: Boolean = false,
    val hasPrices: Boolean = false,
    /** Something on today -- for the chosen sport, when one is chosen. */
    val sessionsToday: Boolean = false,
) {
    val isActive: Boolean
        get() = kinds.isNotEmpty() || sports.isNotEmpty() || indoor || openNow || hasPrices || sessionsToday
}

/**
 * Applying a [SpotFilter], as a pure function of the spots and the time.
 *
 * In memory rather than in SQL, like [SpotSearch] and for the same reason: the
 * directory is a couple of thousand small rows, and "open now" and "sessions
 * today" are questions SQLite cannot answer about an OSM `opening_hours`
 * string anyway.
 *
 * Two asymmetries are deliberate, and both err towards showing a spot rather
 * than hiding it:
 *
 * - a spot that lists **no sports at all** passes a sport chip. Most seeded
 *   street spots list none, and a rider filtering for BMX would otherwise lose
 *   every spot nobody has got round to tagging;
 * - a spot with **no readable hours** fails "Open now". That one hides spots,
 *   because the filter is a promise: a rider who ticked it is looking for
 *   somewhere they can go *right now*, and a park that has never said when it
 *   opens cannot answer.
 */
object SpotFilters {

    fun apply(
        spots: List<Spot>,
        filter: SpotFilter,
        now: Instant,
        zone: ZoneId,
        today: LocalDate,
    ): List<Spot> {
        if (!filter.isActive) return spots
        return spots.filter { spot ->
            matchesKind(spot, filter) &&
                matchesSport(spot, filter) &&
                (!filter.indoor || spot.indoor == true) &&
                // Each spot's own clock, falling back to [zone] when it
                // names none: `opening_hours` carries no zone, and the
                // rider's is the wrong one the moment they have travelled.
                (!filter.openNow || OpeningHours.parse(spot.hours).isOpenAt(now, zoneFor(spot, zone)) == true) &&
                (!filter.hasPrices || spot.prices.isNotEmpty()) &&
                (!filter.sessionsToday || hasSessionToday(spot, filter, today))
        }
    }

    private fun zoneFor(spot: Spot, fallback: ZoneId): ZoneId =
        spot.tz?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: fallback

    private fun matchesKind(spot: Spot, filter: SpotFilter): Boolean =
        filter.kinds.isEmpty() || SpotKindGroup.of(spot.kind) in filter.kinds

    private fun matchesSport(spot: Spot, filter: SpotFilter): Boolean =
        filter.sports.isEmpty() ||
            spot.sports.isEmpty() ||
            spot.sports.any { sport -> filter.sports.any { it.equals(sport, ignoreCase = true) } }

    private fun hasSessionToday(spot: Spot, filter: SpotFilter, today: LocalDate): Boolean =
        if (filter.sports.isEmpty()) {
            Sessions.today(spot, today).isNotEmpty()
        } else {
            filter.sports.any { Sessions.forSport(spot, it, today.dayOfWeek.value).isNotEmpty() }
        }
}
