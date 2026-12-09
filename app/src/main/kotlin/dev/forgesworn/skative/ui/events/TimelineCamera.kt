package dev.forgesworn.skative.ui.events

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A point on the map: a pin, or the middle of what the rider is looking at. */
data class MapPoint(val latitude: Double, val longitude: Double)

/**
 * What the rider can see right now, as the map reports it.
 *
 * Longitude wraps, and the map says so by handing back a [west] *greater* than
 * its [east] when the screen straddles the antimeridian. Nothing renumbers the
 * world on the way in, so both members here have to read the box the way the
 * map means it: a plain `west..east` range is empty for a wrapped viewport, so
 * every pin looked off screen and the camera chased each one in turn.
 */
data class MapViewport(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    /** Whether the box wraps round the back of the world. */
    private val wraps: Boolean get() = normaliseLongitude(west) > normaliseLongitude(east)

    val centre: MapPoint
        get() {
            val w = normaliseLongitude(west)
            val e = normaliseLongitude(east)
            val width = if (wraps) e - w + FULL_TURN else e - w
            return MapPoint((south + north) / 2, normaliseLongitude(w + width / 2))
        }

    fun contains(point: MapPoint): Boolean {
        if (point.latitude !in south..north) return false
        val longitude = normaliseLongitude(point.longitude)
        val w = normaliseLongitude(west)
        val e = normaliseLongitude(east)
        // Two arcs when it wraps -- west to the dateline, and the dateline to
        // east -- because there is no single ascending range that says it.
        return if (wraps) longitude >= w || longitude <= e else longitude in w..e
    }

    companion object {
        private const val FULL_TURN: Double = 360.0

        /** A longitude in [-180, 180), which is how the map reports one. */
        internal fun normaliseLongitude(value: Double): Double {
            val wrapped = ((value + 180.0) % FULL_TURN + FULL_TURN) % FULL_TURN - 180.0
            return wrapped
        }
    }
}

/** What the camera should do when the timeline moves. */
sealed interface CameraMove {
    /** Leave it alone. */
    data object Stay : CameraMove

    /** Ease out until this box fits. */
    data class Fit(val south: Double, val west: Double, val north: Double, val east: Double) : CameraMove

    /** Ease across to one pin, at a zoom that shows a town around it. */
    data class Centre(val latitude: Double, val longitude: Double) : CameraMove
}

/**
 * Whether the map follows the timeline, and where to (decisions-v0.2 §18d).
 *
 * §18d's map fitted its camera once, on style load, and then left it to the
 * rider -- which is the right default and was also the gap: a rider pressing
 * play watched the days run past over an empty county, because everything on
 * those days was somewhere else. Fitting to the window on *every* step is the
 * opposite failure, a camera that fights a rider who has just panned to look
 * at something.
 *
 * So the rule is the smallest one that fixes the first without causing the
 * second: **move only when there is nothing to see.** If any pin in the
 * window is on screen the camera stays exactly where the rider put it. Only
 * when none of them is does it go somewhere, and then to the whole window's
 * pins -- unless they are scattered across the country, in which case fitting
 * them all would be a view of nothing in particular and the nearest one to
 * where the rider was already looking is the better answer.
 *
 * Pure, over points and a box, so the rule can be read and tested without a
 * renderer, a tile server or a day of the week.
 */
object TimelineCamera {

    /**
     * How wide a spread the camera will fit before it gives up and goes to
     * one pin instead, in degrees of latitude or longitude.
     *
     * Six degrees is about the length of Britain. Beyond that "fit them all"
     * is a map of the sea with three dots on it, which answers nobody's
     * question about what is on next Tuesday.
     */
    const val MAX_FIT_DEGREES: Double = 6.0

    /**
     * A little air around a single pin, so the fit is a town and not a
     * pinhead. About five kilometres of latitude either way.
     */
    const val SINGLE_PIN_PADDING: Double = 0.05

    fun decide(viewport: MapViewport?, pins: List<MapPoint>): CameraMove {
        // Nothing on that day: there is nowhere to go, and jumping to the
        // country outline to show an empty map helps no one.
        if (pins.isEmpty()) return CameraMove.Stay
        // Before the map has told us what it is showing, the camera is
        // whatever the screen opened on. Leave it: the alternative is moving
        // it on a guess in the first frame the rider sees.
        if (viewport == null) return CameraMove.Stay
        if (pins.any { viewport.contains(it) }) return CameraMove.Stay

        val south = pins.minOf { it.latitude }
        val north = pins.maxOf { it.latitude }
        val west = pins.minOf { it.longitude }
        val east = pins.maxOf { it.longitude }
        if (north - south > MAX_FIT_DEGREES || east - west > MAX_FIT_DEGREES) {
            val nearest = pins.minByOrNull { distanceSquared(it, viewport.centre) } ?: return CameraMove.Stay
            return CameraMove.Centre(nearest.latitude, nearest.longitude)
        }
        return CameraMove.Fit(
            south = min(south, north) - SINGLE_PIN_PADDING,
            west = min(west, east) - SINGLE_PIN_PADDING,
            north = max(south, north) + SINGLE_PIN_PADDING,
            east = max(west, east) + SINGLE_PIN_PADDING,
        )
    }

    /**
     * Near enough, for picking one pin out of a handful.
     *
     * Squared degrees rather than metres: this is only ever used to order a
     * few candidates against each other, and the great-circle distance would
     * order them the same way at the scale a country's worth of pins covers.
     * Longitude is not scaled by latitude for the same reason -- it would
     * change no answer this is ever asked for.
     */
    private fun distanceSquared(a: MapPoint, b: MapPoint): Double {
        val dLat = abs(a.latitude - b.latitude)
        val dLon = abs(a.longitude - b.longitude)
        return dLat * dLat + dLon * dLon
    }
}
