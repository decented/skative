package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * §25j's two sums: what a zoom ratio is allowed to be, and what rectangle it
 * cuts out of an API-29 sensor. Neither needs a camera, and the second is the
 * one a preview cannot show you is wrong.
 */
class RollZoomTest {

    // --- clamp --------------------------------------------------------------

    @Test
    fun `a ratio inside the range is left alone`() {
        assertEquals(2.5f, RollZoom.clamp(2.5f, minRatio = 1f, maxRatio = 8f))
    }

    @Test
    fun `a ratio past the camera's reach stops at the camera's reach`() {
        assertEquals(8f, RollZoom.clamp(100f, minRatio = 1f, maxRatio = 8f))
    }

    @Test
    fun `the floor is 1x however wide the device says its range is`() {
        // A phone that reports 0.5 is offering its ultra-wide lens; §25j is
        // digital zoom only, so that half of the range is not ours to use.
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(0.5f, minRatio = 0.5f, maxRatio = 8f))
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(-3f, minRatio = 0.5f, maxRatio = 8f))
    }

    @Test
    fun `a phone that reports no zoom at all is pinned at 1x`() {
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(4f, minRatio = 1f, maxRatio = 1f))
        // An inverted range does not invert the answer.
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(4f, minRatio = 1f, maxRatio = 0.25f))
    }

    @Test
    fun `a ratio that is not a number falls back to 1x rather than reaching the camera`() {
        // A pinch multiplies, and a degenerate gesture scale multiplies to
        // NaN; `coerceIn` would hand NaN straight through to the request.
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(Float.NaN, minRatio = 1f, maxRatio = 8f))
        assertEquals(8f, RollZoom.clamp(Float.POSITIVE_INFINITY, minRatio = 1f, maxRatio = 8f))
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(Float.NEGATIVE_INFINITY, minRatio = 1f, maxRatio = 8f))
        assertEquals(RollZoom.NO_ZOOM, RollZoom.clamp(4f, minRatio = 1f, maxRatio = Float.NaN))
    }

    // --- the API-29 crop ----------------------------------------------------

    private val active = RollZoom.Crop(0, 0, 4000, 3000)

    @Test
    fun `1x is the whole active array`() {
        assertEquals(active, RollZoom.cropRegion(active, 1f))
    }

    @Test
    fun `2x is a centred half`() {
        val crop = RollZoom.cropRegion(active, 2f)
        assertEquals(RollZoom.Crop(1000, 750, 3000, 2250), crop)
        assertEquals(2000, crop.width)
        assertEquals(1500, crop.height)
    }

    @Test
    fun `the crop stays centred on the array's own centre when it does not start at zero`() {
        val offset = RollZoom.Crop(8, 6, 4008, 3006)
        val crop = RollZoom.cropRegion(offset, 4f)
        assertEquals(1000, crop.width)
        assertEquals(750, crop.height)
        assertEquals((offset.left + offset.right) / 2, (crop.left + crop.right) / 2)
        assertEquals((offset.top + offset.bottom) / 2, (crop.top + crop.bottom) / 2)
    }

    @Test
    fun `a crop never escapes the array it came out of`() {
        // Below 1x would ask for more sensor than there is; the camera rejects
        // the whole request rather than the key, which is a frozen preview.
        assertEquals(active, RollZoom.cropRegion(active, 0.25f))
        assertEquals(active, RollZoom.cropRegion(active, Float.NaN))
        val deep = RollZoom.cropRegion(active, 10_000f)
        assertTrue(deep.width >= 1 && deep.height >= 1, "a crop is at least a pixel")
        assertTrue(deep.left >= active.left && deep.right <= active.right)
        assertTrue(deep.top >= active.top && deep.bottom <= active.bottom)
    }

    @Test
    fun `an array with no area is handed straight back`() {
        // The one-pixel floor would otherwise hand back a crop outside the
        // rectangle it came from, which is a request the camera refuses.
        val empty = RollZoom.Crop(40, 30, 40, 30)
        assertEquals(empty, RollZoom.cropRegion(empty, 4f))
        val flat = RollZoom.Crop(0, 0, 4000, 0)
        assertEquals(flat, RollZoom.cropRegion(flat, 2f))
    }

    @Test
    fun `an odd remainder keeps the crop inside the array`() {
        val odd = RollZoom.Crop(0, 0, 1001, 777)
        val crop = RollZoom.cropRegion(odd, 3f)
        assertTrue(crop.left >= 0 && crop.right <= odd.right, "right edge ${crop.right} past ${odd.right}")
        assertTrue(crop.top >= 0 && crop.bottom <= odd.bottom, "bottom edge ${crop.bottom} past ${odd.bottom}")
    }
}
