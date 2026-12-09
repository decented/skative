package dev.forgesworn.skative.core

/** Where a [DirectoryLocation] came from. */
enum class DirectorySource { TOWN, DEVICE }

/**
 * The area the rider has told the directory to centre on (§46,
 * `docs/plans/2026-09-30-directory-location.md`).
 *
 * [geohash] is already cut to the precision the rider chose, three to six
 * characters, so the precision is its length and nothing finer than this is
 * ever kept. [label] is the town's name, or null for a fix from the phone.
 *
 * What a relay is asked for is a separate, coarser question -- see
 * `SpotRegions.forSubscription` -- and never goes finer than four characters.
 */
data class DirectoryLocation(
    val geohash: String,
    val label: String?,
    val source: DirectorySource,
) {
    val precision: Int get() = geohash.length

    /**
     * What this area is while [loggedIn] says who may see how much.
     *
     * Logged out the directory stops at City, so a finer stored area is read
     * as City until the rider logs back in. A function and not a rewrite:
     * the stored value is left alone.
     */
    fun effective(loggedIn: Boolean): DirectoryLocation {
        val cap = DirectoryPrecision.maxFor(loggedIn)
        return if (geohash.length > cap) copy(geohash = geohash.take(cap)) else this
    }

    /** "Near Sheffield · City", or "Near you · District" for a fix from the phone. */
    fun describe(): String = "Near ${label ?: "you"} · ${DirectoryPrecision.nameOf(precision)}"

    companion object {
        /** The area at [precision], cut from any finer geohash; null if it is not a geohash. */
        fun of(geohash: String, precision: Int, label: String?, source: DirectorySource): DirectoryLocation? {
            val cell = geohash.trim().lowercase().take(DirectoryPrecision.clamp(precision))
            if (cell.length < DirectoryPrecision.MIN || Geohash.decode(cell) == null) return null
            return DirectoryLocation(cell, label, source)
        }
    }
}

/**
 * The four stops of the "How precise" slider, named for the rider and not for
 * the geohash length they are.
 *
 * Skative asks a relay about the cell at precision 4 at most, so the two
 * finest stops only change what is sorted and shown on this phone.
 */
object DirectoryPrecision {
    const val MIN: Int = 3
    const val MAX: Int = 6

    /** Logged out the directory stops at City. */
    const val LOGGED_OUT_MAX: Int = 4

    /** What a new choice starts at. */
    const val DEFAULT: Int = 4

    data class Stop(val precision: Int, val name: String, val size: String)

    val STOPS: List<Stop> = listOf(
        Stop(3, "Region", "about 150 km"),
        Stop(4, "City", "about 40 × 20 km"),
        Stop(5, "District", "about 5 km"),
        Stop(6, "Neighbourhood", "about 1 km"),
    )

    fun maxFor(loggedIn: Boolean): Int = if (loggedIn) MAX else LOGGED_OUT_MAX

    fun stops(loggedIn: Boolean): List<Stop> = STOPS.filter { it.precision <= maxFor(loggedIn) }

    fun clamp(precision: Int): Int = precision.coerceIn(MIN, MAX)

    fun nameOf(precision: Int): String = STOPS.first { it.precision == clamp(precision) }.name
}
