package dev.forgesworn.skative.data

/**
 * How much of the phone's own position may be kept or sent (§4, §12).
 *
 * [dev.forgesworn.skative.ui.spots.CoarseLocation] answers at spot precision
 * (8 characters, about 20 m) because sorting a list of nearby parks wants it,
 * and that answer stays in memory. Anything derived from it that is written to
 * a row, a preference or an event is cut to [MAX_PRECISION] first: about 5 km,
 * a district rather than a doorstep. A pin the rider places on a map, or
 * coordinates they type, are their own choice and are not cut.
 */
object DeviceCell {

    /** The finest a device-derived geohash is ever stored or published at. */
    const val MAX_PRECISION: Int = 5

    /** [geohash] cut to [MAX_PRECISION]; blank stays null. */
    fun storable(geohash: String?): String? =
        geohash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.take(MAX_PRECISION)
}
