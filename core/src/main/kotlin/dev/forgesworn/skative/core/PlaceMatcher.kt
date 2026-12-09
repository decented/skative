package dev.forgesworn.skative.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Which spot in the directory a pasted event's venue is, if any
 * (docs/plans/2026-10-05-paste-a-link-event.md, "Matching a spot").
 *
 * Only ever a *suggestion*: the form offers the answer as a chip and the rider
 * taps it. A wrong guess selected silently would put an event on the wrong
 * park's page, so nothing here picks anything.
 */
object PlaceMatcher {

    /** How near a page's coordinates must be to a known spot to be called the same place. */
    const val NEAR_METRES: Double = 300.0

    fun match(
        spots: List<Spot>,
        placeName: String?,
        address: String?,
        lat: Double?,
        lon: Double?,
    ): Spot? = nearby(spots, lat, lon) ?: byName(spots, placeName, address)

    private fun nearby(spots: List<Spot>, lat: Double?, lon: Double?): Spot? {
        if (lat == null || lon == null) return null
        return spots
            .mapNotNull { spot -> spot.coordinates()?.let { (spotLat, spotLon) -> spot to metres(lat, lon, spotLat, spotLon) } }
            .filter { it.second <= NEAR_METRES }
            .minByOrNull { it.second }
            ?.first
    }

    private fun byName(spots: List<Spot>, placeName: String?, address: String?): Spot? {
        val name = placeName?.trim().orEmpty()
        if (name.isEmpty()) return null
        val wanted = squash(name)

        // Best first: the same name; a spot whose whole name the page's venue
        // contains ("Northside Skatepark, Sheffield"), longest first; then a
        // spot whose name contains the page's, shortest first.
        fun rank(spot: Spot): Int? {
            val own = squash(spot.name)
            return when {
                own.length < MIN_NAME -> null
                own == wanted -> 0
                wanted.contains(own) -> 1
                wanted.length >= MIN_NAME && own.contains(wanted) -> 2
                else -> null
            }
        }
        val contained = spots.mapNotNull { spot -> rank(spot)?.let { spot to it } }
            .sortedWith(compareBy<Pair<Spot, Int>> { it.second }.thenBy { if (it.second == 1) -it.first.name.length else it.first.name.length })
            .map { it.first }
        // Then the directory's own search, for what substring matching misses,
        // keeping only a hit on the name: a word in a description is not a venue.
        val needle = name.lowercase()
        val searched = SpotSearch.search(spots, name, limit = SEARCH_POOL).filter { spot ->
            val own = spot.name.lowercase()
            own.contains(needle) || own.split(' ', '-', '/').any { it.startsWith(needle) }
        }
        val pool = (contained + searched).distinctBy { it.id }
        if (pool.isEmpty()) return null

        // The address breaks ties: among spots that fit the name, the one in
        // the town the page named. It never makes a match of its own.
        val parts = address?.split(',')?.map { squash(it) }?.filter { it.length >= MIN_NAME }.orEmpty()
        val inTown = pool.firstOrNull { spot ->
            val town = SpotSearch.town(spot)?.let { squash(it) } ?: return@firstOrNull false
            parts.any { part -> town.contains(part) || part.contains(town) }
        }
        return inTown ?: pool.first()
    }

    private fun squash(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    private fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dLat = p2 - p1
        val dLon = Math.toRadians(lon2 - lon1)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(p1) * cos(p2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    private const val EARTH_RADIUS_M = 6_371_000.0
    private const val MIN_NAME = 4
    private const val SEARCH_POOL = 5
}
