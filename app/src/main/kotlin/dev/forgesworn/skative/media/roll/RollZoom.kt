package dev.forgesworn.skative.media.roll

import kotlin.math.roundToInt

/**
 * How far the roll camera is zoomed in (decisions-v0.2 §25j).
 *
 * Digital zoom only -- no lens switching -- which on Camera2 is two different
 * keys for the same idea: `CONTROL_ZOOM_RATIO` from API 30, and on API 29
 * (this app's minSdk) a `SCALER_CROP_REGION` cut out of the middle of the
 * sensor's active array. The keys need a camera; the arithmetic does not, and
 * the arithmetic is the part that goes wrong quietly -- a crop rectangle that
 * is off-centre or a pixel wider than the array is a preview that drifts or a
 * capture request the camera silently refuses.
 */
object RollZoom {

    /** Not zoomed in: the whole frame, and the floor for everything here. */
    const val NO_ZOOM = 1.0f

    /** One tap of the on-screen + / - pair. */
    const val STEP = 0.5f

    /** A rectangle in sensor pixels: the active array, or a crop out of it. */
    data class Crop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * [ratio] brought inside what the camera reported it can do.
     *
     * The floor is never below [NO_ZOOM] however wide the device's range is:
     * a ratio under 1 is how a phone is asked for its ultra-wide lens, and
     * §25j is digital only. A ceiling below the floor -- a phone that reports
     * no zoom at all -- collapses to the floor rather than inverting the
     * range. `NaN` is the floor: a pinch multiplies, so a degenerate gesture
     * scale produces one, and `coerceIn` would hand it straight to the camera.
     * An infinity is not special, because coercing it is already the right
     * answer at either end.
     */
    fun clamp(ratio: Float, minRatio: Float, maxRatio: Float): Float {
        val low = maxOf(if (minRatio.isNaN()) NO_ZOOM else minRatio, NO_ZOOM)
        val high = maxOf(if (maxRatio.isNaN()) low else maxRatio, low)
        if (ratio.isNaN()) return low
        return ratio.coerceIn(low, high)
    }

    /**
     * The API-29 crop: [ratio]'s worth of the middle of [active].
     *
     * Centred on the active array's own centre, so it holds wherever the array
     * starts -- the crop region's coordinates are the array's, and an array
     * that does not begin at (0,0) is why this takes a rectangle rather than a
     * width and a height. Never smaller than a pixel and never larger than the
     * array it came out of; an array with no area at all is handed straight
     * back, because the one-pixel floor would otherwise put the crop outside
     * the very rectangle it is meant to sit inside.
     */
    fun cropRegion(active: Crop, ratio: Float): Crop {
        if (active.width <= 0 || active.height <= 0) return active
        val safe = if (ratio.isNaN()) NO_ZOOM else maxOf(ratio, NO_ZOOM)
        val width = (active.width / safe).roundToInt().coerceIn(1, active.width)
        val height = (active.height / safe).roundToInt().coerceIn(1, active.height)
        val left = active.left + (active.width - width) / 2
        val top = active.top + (active.height - height) / 2
        return Crop(left, top, left + width, top + height)
    }
}
