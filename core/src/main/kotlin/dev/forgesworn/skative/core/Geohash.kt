package dev.forgesworn.skative.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Geohash, the whole of it: encode, decode, the eight neighbouring cells and a
 * rough distance between two of them.
 *
 * Skative uses geohashes for two quite different jobs, and both are here.
 * A **claim** carries one truncated to precision 5, about 5 km, because that
 * is a place the rider was (decisions-v0.2 §4). A **spot** carries one at
 * precision 8, about 20 m, because a skatepark is a public place and finding
 * it is the point (§12).
 *
 * Relay queries are the reason [neighbours] exists: a `#g` filter is an exact
 * string match, so "spots near me" is a query for a handful of *prefixes*
 * rather than a radius, and the cell the rider stands in is not enough when
 * they are stood near its edge.
 *
 * Everything here is pure and Android-free so it can be unit-tested and, one
 * day, shared with an iOS port.
 */
object Geohash {

    /** The base-32 alphabet geohashes are written in: no a, i, l or o. */
    const val ALPHABET: String = "0123456789bcdefghjkmnpqrstuvwxyz"

    /** Longer than this buys nothing: 12 characters is under 4 cm. */
    const val MAX_PRECISION: Int = 12

    /** The regional prefix a spot's relay subscription filters on (§12). */
    const val REGION_PRECISION: Int = 4

    /** The precision a spot's own geohash is stored and published at (§12). */
    const val SPOT_PRECISION: Int = 8

    /** A decoded cell: its centre, and how far the centre can be from the truth. */
    data class Decoded(
        val latitude: Double,
        val longitude: Double,
        val latitudeError: Double,
        val longitudeError: Double,
    ) {
        val minLatitude: Double get() = latitude - latitudeError
        val maxLatitude: Double get() = latitude + latitudeError
        val minLongitude: Double get() = longitude - longitudeError
        val maxLongitude: Double get() = longitude + longitudeError
    }

    /**
     * The geohash of a point, [precision] characters long.
     *
     * Out-of-range precisions are clamped rather than rejected: every caller
     * is either a UI slider or a constant, and neither has a sensible thing to
     * do with an exception.
     */
    fun encode(latitude: Double, longitude: Double, precision: Int = SPOT_PRECISION): String {
        val chars = precision.coerceIn(1, MAX_PRECISION)
        var latMin = -90.0
        var latMax = 90.0
        var lonMin = -180.0
        var lonMax = 180.0
        val out = StringBuilder(chars)
        var evenBit = true
        var index = 0
        var bit = 0
        while (out.length < chars) {
            if (evenBit) {
                val mid = (lonMin + lonMax) / 2
                if (longitude >= mid) {
                    index = index * 2 + 1
                    lonMin = mid
                } else {
                    index *= 2
                    lonMax = mid
                }
            } else {
                val mid = (latMin + latMax) / 2
                if (latitude >= mid) {
                    index = index * 2 + 1
                    latMin = mid
                } else {
                    index *= 2
                    latMax = mid
                }
            }
            evenBit = !evenBit
            bit++
            if (bit == 5) {
                out.append(ALPHABET[index])
                bit = 0
                index = 0
            }
        }
        return out.toString()
    }

    /** The cell a geohash names, or null if it is not a geohash. */
    fun decode(hash: String): Decoded? {
        val normalised = hash.trim().lowercase()
        if (normalised.isEmpty() || normalised.length > MAX_PRECISION) return null
        var latMin = -90.0
        var latMax = 90.0
        var lonMin = -180.0
        var lonMax = 180.0
        var evenBit = true
        for (character in normalised) {
            val index = ALPHABET.indexOf(character)
            if (index < 0) return null
            for (shift in 4 downTo 0) {
                val bit = (index shr shift) and 1
                if (evenBit) {
                    val mid = (lonMin + lonMax) / 2
                    if (bit == 1) lonMin = mid else lonMax = mid
                } else {
                    val mid = (latMin + latMax) / 2
                    if (bit == 1) latMin = mid else latMax = mid
                }
                evenBit = !evenBit
            }
        }
        return Decoded(
            latitude = (latMin + latMax) / 2,
            longitude = (lonMin + lonMax) / 2,
            latitudeError = (latMax - latMin) / 2,
            longitudeError = (lonMax - lonMin) / 2,
        )
    }

    /**
     * The eight cells around [hash], at the same precision.
     *
     * Computed by stepping a whole cell out from the centre and re-encoding,
     * rather than by the base-32 border tables: the tables are quicker and
     * every implementation of them has an edge case wrong, and this runs once
     * per screen open.
     *
     * Empty for a hash that does not decode. Longitude wraps at the
     * anti-meridian; latitude clamps at the poles, which is where a cell
     * genuinely has no neighbour.
     */
    fun neighbours(hash: String): List<String> {
        val cell = decode(hash) ?: return emptyList()
        val precision = hash.trim().length
        val latStep = cell.latitudeError * 2
        val lonStep = cell.longitudeError * 2
        val out = LinkedHashSet<String>()
        for (dLat in -1..1) {
            for (dLon in -1..1) {
                if (dLat == 0 && dLon == 0) continue
                val lat = cell.latitude + dLat * latStep
                if (lat > 90.0 || lat < -90.0) continue
                var lon = cell.longitude + dLon * lonStep
                if (lon > 180.0) lon -= 360.0
                if (lon < -180.0) lon += 360.0
                out += encode(lat, lon, precision)
            }
        }
        out -= hash.trim().lowercase()
        return out.toList()
    }

    /**
     * Metres between the centres of two cells, or null if either is not a
     * geohash. Haversine on a spherical earth: good to a few metres over the
     * distances a rider cares about, which is all the ordering needs.
     */
    fun distanceMetres(from: String, to: String): Double? {
        val a = decode(from) ?: return null
        val b = decode(to) ?: return null
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLat = lat2 - lat1
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    /**
     * How many leading characters two geohashes share.
     *
     * The cheap ordering when there is no reference point worth a haversine:
     * a longer shared prefix is a nearer cell, most of the time, and it costs
     * nothing on a list of a thousand spots.
     */
    fun sharedPrefix(a: String, b: String): Int {
        val x = a.lowercase()
        val y = b.lowercase()
        var i = 0
        while (i < min(x.length, y.length) && x[i] == y[i]) i++
        return i
    }

    /** The prefixes a spot record is tagged with, so a regional query finds it (§12). */
    fun prefixes(hash: String, precisions: List<Int> = listOf(REGION_PRECISION, 6)): List<String> {
        val normalised = hash.trim().lowercase()
        return precisions
            .filter { it in 1..normalised.length }
            .map { normalised.take(it) }
            .distinct()
            .filter { it != normalised }
    }

    /** True when [hash] is a plausible geohash: the alphabet, and nothing longer than 12. */
    fun isValid(hash: String): Boolean = decode(hash) != null && abs(hash.trim().length) <= MAX_PRECISION

    private const val EARTH_RADIUS_M = 6_371_008.8
}
