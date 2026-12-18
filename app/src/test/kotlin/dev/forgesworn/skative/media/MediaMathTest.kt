package dev.forgesworn.skative.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The parts of the media layer that are arithmetic rather than Android. */
class MediaMathTest {

    private val TOLERANCE = 0.0001f

    // --- capture date ------------------------------------------------------

    @Test
    fun `parses the mediametadataretriever date format`() {
        // 2026-09-06T14:30:00Z
        assertEquals(1_788_705_000_000L, CaptureDateParser.parse("20260906T143000.000Z"))
    }

    @Test
    fun `parses the same format without milliseconds`() {
        assertEquals(1_788_705_000_000L, CaptureDateParser.parse("20260906T143000Z"))
    }

    @Test
    fun `parses a local time stamp with no zone as utc`() {
        assertEquals(1_788_705_000_000L, CaptureDateParser.parse("20260906T143000.000"))
    }

    @Test
    fun `impossible camera timestamps defer to the next source without changing the day`() {
        assertNull(CaptureDateParser.parse("20260229T143000Z"))
        assertNull(CaptureDateParser.parse("20260431T143000Z"))
        assertNull(CaptureDateParser.parse("20260906T240000Z"))
        assertEquals(1_709_164_800_000L, CaptureDateParser.parse("20240229T000000Z"))
    }

    @Test
    fun `returns null for nothing usable`() {
        assertNull(CaptureDateParser.parse(null))
        assertNull(CaptureDateParser.parse(""))
        assertNull(CaptureDateParser.parse("   "))
        assertNull(CaptureDateParser.parse("not a date"))
    }

    @Test
    fun `treats a zero or negative timestamp as absent`() {
        assertNull(CaptureDateParser.firstUsable(listOf(null, 0L, -1L)))
        assertEquals(42L, CaptureDateParser.firstUsable(listOf(null, 0L, 42L, 99L)))
    }

    // --- orientation -------------------------------------------------------

    @Test
    fun `an upright video keeps its dimensions`() {
        assertEquals(1920 to 1080, MediaGeometry.orientedSize(1920, 1080, 0))
        assertEquals(1920 to 1080, MediaGeometry.orientedSize(1920, 1080, 180))
    }

    @Test
    fun `a quarter turn swaps width and height`() {
        assertEquals(1080 to 1920, MediaGeometry.orientedSize(1920, 1080, 90))
        assertEquals(1080 to 1920, MediaGeometry.orientedSize(1920, 1080, 270))
    }

    @Test
    fun `a rotation the camera wrote as a negative or an overshoot still reads as a quarter turn`() {
        assertEquals(1080 to 1920, MediaGeometry.orientedSize(1920, 1080, -90))
        assertEquals(1080 to 1920, MediaGeometry.orientedSize(1920, 1080, 450))
        assertEquals(1920 to 1080, MediaGeometry.orientedSize(1920, 1080, -180))
    }

    // --- the rider's own rotation ------------------------------------------

    @Test
    fun `four taps bring the clip back to where it started`() {
        var rotation = ClipRotation.NONE
        repeat(4) { rotation = ClipRotation.next(rotation) }

        assertEquals(ClipRotation.NONE, rotation)
    }

    @Test
    fun `each tap is a quarter turn clockwise`() {
        assertEquals(90, ClipRotation.next(0))
        assertEquals(180, ClipRotation.next(90))
        assertEquals(270, ClipRotation.next(180))
        assertEquals(0, ClipRotation.next(270))
    }

    @Test
    fun `a rotation restored from a row or a zip is snapped to a quarter turn`() {
        assertEquals(0, ClipRotation.normalise(null))
        assertEquals(0, ClipRotation.normalise(0))
        assertEquals(270, ClipRotation.normalise(-90))
        assertEquals(90, ClipRotation.normalise(450))
        // Nothing writes 45, but a zip from another build might.
        assertEquals(0, ClipRotation.normalise(45))
    }

    @Test
    fun `a quarter turn is what swaps the sides of a frame`() {
        assertTrue(ClipRotation.swapsSides(90))
        assertTrue(ClipRotation.swapsSides(270))
        assertFalse(ClipRotation.swapsSides(0))
        assertFalse(ClipRotation.swapsSides(180))
    }

    // --- the export plan ---------------------------------------------------

    @Test
    fun `a 4k landscape source exports landscape at the cap`() {
        val plan = MediaGeometry.exportPlan(3840, 2160, rotationDegrees = 0, maxShortSide = 1080)

        assertEquals(0, plan.rotationDegrees)
        assertEquals(1920 to 1080, plan.presentationSize)
        assertEquals(1920 to 1080, plan.outputSize)
    }

    @Test
    fun `a 4k portrait source exports portrait at the cap`() {
        val plan = MediaGeometry.exportPlan(2160, 3840, rotationDegrees = 0, maxShortSide = 1080)

        assertEquals(1080 to 1920, plan.presentationSize)
        assertEquals(1080 to 1920, plan.outputSize)
    }

    @Test
    fun `a quarter turn is applied before the cap, so a landscape source exports portrait`() {
        val plan = MediaGeometry.exportPlan(1920, 1080, rotationDegrees = 90, maxShortSide = 1080)

        assertEquals(90, plan.rotationDegrees)
        // 1920x1080 turned is 1080x1920, which is already inside the cap.
        assertNull(plan.presentationSize)
        assertEquals(1080 to 1920, plan.outputSize)
    }

    @Test
    fun `a quarter turn of a 4k source is turned and then capped`() {
        val plan = MediaGeometry.exportPlan(3840, 2160, rotationDegrees = 270, maxShortSide = 1080)

        assertEquals(270, plan.rotationDegrees)
        assertEquals(1080 to 1920, plan.presentationSize)
        assertEquals(1080 to 1920, plan.outputSize)
    }

    @Test
    fun `a half turn leaves the shape alone`() {
        val plan = MediaGeometry.exportPlan(1920, 1080, rotationDegrees = 180, maxShortSide = 1080)

        assertEquals(180, plan.rotationDegrees)
        assertNull(plan.presentationSize)
        assertEquals(1920 to 1080, plan.outputSize)
    }

    @Test
    fun `a source nothing has measured has no plan to state`() {
        val plan = MediaGeometry.exportPlan(0, 0, rotationDegrees = 90, maxShortSide = 1080)

        assertEquals(90, plan.rotationDegrees)
        assertNull(plan.presentationSize)
        assertNull(plan.outputSize)
    }

    // --- sticker crop ------------------------------------------------------

    @Test
    fun `a square crop is sized from the shorter side of the frame`() {
        val rect = StickerCrop.rectFor(frameWidth = 1920, frameHeight = 1080, cropX = 0.25f, cropY = 0.1f, cropSize = 0.5f)
        assertEquals(540, rect.width)
        assertEquals(540, rect.height)
        assertEquals(480, rect.left)
        assertEquals(108, rect.top)
    }

    @Test
    fun `a crop that would run off the right edge is pushed back inside`() {
        val rect = StickerCrop.rectFor(frameWidth = 1920, frameHeight = 1080, cropX = 0.9f, cropY = 0.9f, cropSize = 0.5f)
        assertEquals(1920 - 540, rect.left)
        assertEquals(1080 - 540, rect.top)
        assertTrue(rect.left + rect.width <= 1920)
        assertTrue(rect.top + rect.height <= 1080)
    }

    @Test
    fun `a full size crop fills the shorter side`() {
        val rect = StickerCrop.rectFor(frameWidth = 1080, frameHeight = 1920, cropX = 0f, cropY = 0f, cropSize = 1f)
        assertEquals(1080, rect.width)
        assertEquals(0, rect.left)
    }

    @Test
    fun `a crop of size s can reach the right and bottom edges of a landscape frame`() {
        val size = 0.6f
        // The floor every frame has to clear: 1 - s.
        val atFloor = StickerCrop.clamp(1920, 1080, cropX = 1f - size, cropY = 1f - size, cropSize = size)
        assertEquals(1f - size, atFloor.x, TOLERANCE)

        // And the real reach: on a landscape frame the square is only
        // s * height / width of the frame's width, so it can go further right.
        val pushedRight = StickerCrop.clamp(1920, 1080, cropX = 1f, cropY = 1f, cropSize = size)
        assertEquals(1f - size * 1080f / 1920f, pushedRight.x, TOLERANCE)
        assertEquals(1f - size, pushedRight.y, TOLERANCE)

        // The clamped position puts the square flush against the far edges.
        val rect = StickerCrop.rectFor(1920, 1080, pushedRight.x, pushedRight.y, pushedRight.size)
        assertEquals(1920, rect.left + rect.width)
        assertEquals(1080, rect.top + rect.height)
    }

    @Test
    fun `a crop of size s can reach the right and bottom edges of a portrait frame`() {
        val size = 0.45f
        val atFloor = StickerCrop.clamp(1080, 1920, cropX = 1f - size, cropY = 1f - size, cropSize = size)
        assertEquals(1f - size, atFloor.y, TOLERANCE)

        val pushedDown = StickerCrop.clamp(1080, 1920, cropX = 1f, cropY = 1f, cropSize = size)
        assertEquals(1f - size, pushedDown.x, TOLERANCE)
        assertEquals(1f - size * 1080f / 1920f, pushedDown.y, TOLERANCE)

        val rect = StickerCrop.rectFor(1080, 1920, pushedDown.x, pushedDown.y, pushedDown.size)
        assertEquals(1080, rect.left + rect.width)
        assertEquals(1920, rect.top + rect.height)
    }

    @Test
    fun `a crop is never pushed off the near edges`() {
        val crop = StickerCrop.clamp(1920, 1080, cropX = -0.5f, cropY = -0.5f, cropSize = 0.6f)
        assertEquals(0f, crop.x, TOLERANCE)
        assertEquals(0f, crop.y, TOLERANCE)
    }

    @Test
    fun `a full size crop on a landscape frame still slides sideways`() {
        val crop = StickerCrop.clamp(1920, 1080, cropX = 1f, cropY = 1f, cropSize = 1f)
        assertEquals(1f - 1080f / 1920f, crop.x, TOLERANCE)
        assertEquals(0f, crop.y, TOLERANCE)
    }

    @Test
    fun `a nonsense crop size is clamped rather than throwing`() {
        val tiny = StickerCrop.rectFor(1920, 1080, 0f, 0f, cropSize = 0f)
        assertTrue(tiny.width > 0)
        val huge = StickerCrop.rectFor(1920, 1080, 0f, 0f, cropSize = 4f)
        assertEquals(1080, huge.width)
    }

    @Test
    fun `the default crop sits in the middle of a landscape frame`() {
        val crop = StickerCrop.centred(1920, 1080)

        val rect = StickerCrop.rectFor(1920, 1080, crop.x, crop.y, crop.size)
        assertEquals(1920 - rect.left - rect.width, rect.left)
        assertEquals(1080 - rect.top - rect.height, rect.top)
    }

    @Test
    fun `the default crop sits in the middle of a portrait frame`() {
        val crop = StickerCrop.centred(1080, 1920)

        val rect = StickerCrop.rectFor(1080, 1920, crop.x, crop.y, crop.size)
        assertEquals(1080 - rect.left - rect.width, rect.left)
        assertEquals(1920 - rect.top - rect.height, rect.top)
    }

    @Test
    fun `a full width default crop has nowhere to be but the edge`() {
        val crop = StickerCrop.centred(1080, 1920, cropSize = 1f)

        assertEquals(0f, crop.x, TOLERANCE)
        assertEquals((1f - 1080f / 1920f) / 2f, crop.y, TOLERANCE)
    }

    // --- 1080p cap ---------------------------------------------------------

    @Test
    fun `a video already within the cap needs no rescaling`() {
        assertNull(MediaGeometry.cappedSize(1080, 1920, 1080))
        assertNull(MediaGeometry.cappedSize(1920, 1080, 1080))
        assertNull(MediaGeometry.cappedSize(640, 480, 1080))
    }

    @Test
    fun `a 4k portrait video is capped to 1080 on its short side`() {
        assertEquals(1080 to 1920, MediaGeometry.cappedSize(2160, 3840, 1080))
    }

    @Test
    fun `a 4k landscape video is capped to 1080 on its short side`() {
        assertEquals(1920 to 1080, MediaGeometry.cappedSize(3840, 2160, 1080))
    }

    @Test
    fun `capped dimensions are always even so the encoder accepts them`() {
        val (width, height) = MediaGeometry.cappedSize(1500, 2668, 1080)!!
        assertEquals(0, width % 2)
        assertEquals(0, height % 2)
    }

    @Test
    fun `an unknown source size cannot be capped`() {
        assertNull(MediaGeometry.cappedSize(0, 0, 1080))
    }

    // --- filmstrip ---------------------------------------------------------

    @Test
    fun `filmstrip timestamps span the trimmed range evenly`() {
        val times = MediaGeometry.filmstripTimesMs(startMs = 1_000, endMs = 5_000, frames = 5)
        assertEquals(listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L), times)
    }

    @Test
    fun `a filmstrip of one frame takes the middle of the range`() {
        assertEquals(listOf(3_000L), MediaGeometry.filmstripTimesMs(1_000, 5_000, 1))
    }

    @Test
    fun `a zero length range still yields frames`() {
        assertEquals(listOf(1_000L, 1_000L), MediaGeometry.filmstripTimesMs(1_000, 1_000, 2))
    }

    // --- the player's letterbox (decisions-v0.2 §20b) ----------------------

    /**
     * The rule the owner wrote: the phone stays as it is held, and the clip is
     * fitted into it whole. Four cases, because there are two ways round for
     * the clip and two for the phone, and the reported bug was one of them --
     * a landscape clip drawn as if it were portrait on the first load.
     *
     * The screen here is the OnePlus 8T's 1080x2400, so these are the numbers
     * that came back off the device: SurfaceFlinger reported the settled
     * landscape clip's layer at [0, 896, 1080, 1503], which is this rect.
     */
    @Test
    fun `a landscape clip on a portrait phone is full width, black above and below`() {
        val fit = MediaGeometry.letterbox(
            containerWidth = 1080,
            containerHeight = 2400,
            videoWidth = 1280,
            videoHeight = 720,
        )

        assertEquals(1080, fit.width)
        assertEquals(607, fit.height)
        assertEquals(0, fit.left)
        assertEquals(896, fit.top)
    }

    /**
     * A 9:16 clip on a 20:9 phone still gets bars top and bottom: the screen
     * is taller than the clip is. "Portrait" is not one shape, and the fit has
     * to compare the two rather than assume a portrait clip fills a portrait
     * phone.
     */
    @Test
    fun `a portrait clip on a taller portrait phone is full width, black above and below`() {
        val fit = MediaGeometry.letterbox(
            containerWidth = 1080,
            containerHeight = 2400,
            videoWidth = 720,
            videoHeight = 1280,
        )

        assertEquals(1080, fit.width)
        assertEquals(1920, fit.height)
        assertEquals(0, fit.left)
        assertEquals(240, fit.top)
    }

    @Test
    fun `a landscape clip on a landscape phone is full height, black either side`() {
        val fit = MediaGeometry.letterbox(
            containerWidth = 2400,
            containerHeight = 1080,
            videoWidth = 1280,
            videoHeight = 720,
        )

        assertEquals(1080, fit.height)
        assertEquals(1920, fit.width)
        assertEquals(0, fit.top)
        assertEquals(240, fit.left)
    }

    @Test
    fun `a portrait clip on a landscape phone is full height, black either side`() {
        val fit = MediaGeometry.letterbox(
            containerWidth = 2400,
            containerHeight = 1080,
            videoWidth = 720,
            videoHeight = 1280,
        )

        assertEquals(1080, fit.height)
        assertEquals(607, fit.width)
        assertEquals(0, fit.top)
        assertEquals(896, fit.left)
    }

    /**
     * Nothing is ever cropped and nothing is ever stretched, which is the same
     * statement twice: the fitted rect keeps the clip's own shape, and it is
     * never larger than the box on the axis the black bars are on.
     */
    @Test
    fun `the fit keeps the clip's shape and never crops it`() {
        val cases = listOf(
            Triple(1080 to 2400, 1280, 720),
            Triple(1080 to 2400, 720, 1280),
            Triple(2400 to 1080, 1280, 720),
            Triple(2400 to 1080, 720, 1280),
            Triple(1080 to 2400, 3840, 2160),
            Triple(1080 to 1080, 1920, 1080),
        )

        cases.forEach { (box, videoWidth, videoHeight) ->
            val (boxWidth, boxHeight) = box
            val fit = MediaGeometry.letterbox(boxWidth, boxHeight, videoWidth, videoHeight)
            val wanted = videoWidth.toFloat() / videoHeight
            val got = fit.width.toFloat() / fit.height
            assertTrue(kotlin.math.abs(wanted - got) < 0.01f, "$box $videoWidth x $videoHeight -> $fit")
            assertTrue(fit.width <= boxWidth || fit.height <= boxHeight, "$fit escaped $box on both axes")
        }
    }

    /**
     * A 16:9 clip on a 16:9 screen fills it exactly, and must not pick up a
     * one-pixel bar from a rounding. This is the case a float ratio gets
     * wrong, which is why the comparison is cross-multiplied.
     */
    @Test
    fun `a clip the same shape as the screen fills it`() {
        val fit = MediaGeometry.letterbox(1920, 1080, 3840, 2160)

        assertEquals(1920, fit.width)
        assertEquals(1080, fit.height)
        assertEquals(0, fit.left)
        assertEquals(0, fit.top)
    }

    /**
     * A clip whose size nothing has said yet -- the state the surface is in
     * before the decoder has spoken and before this fix, for a clip written
     * by a build that did not record its own dimensions. Filling the box is
     * the old behaviour, and it is the right one for a shape nobody knows.
     */
    @Test
    fun `an unknown clip size fills the box rather than collapsing it`() {
        assertEquals(
            CropRect(left = 0, top = 0, width = 1080, height = 2400),
            MediaGeometry.letterbox(1080, 2400, 0, 0),
        )
        assertEquals(
            CropRect(left = 0, top = 0, width = 1080, height = 2400),
            MediaGeometry.letterbox(1080, 2400, -1, 720),
        )
    }

    // --- the pick step's box, shaped to the video's aspect ------------------

    @Test
    fun `a portrait video hits the cap`() {
        // 1080x1920 at 400 wide wants 711dp tall; a 500dp cap wins.
        assertEquals(
            500f,
            MediaGeometry.boxHeightForAspect(1080, 1920, availableWidth = 400f, maxHeight = 500f),
        )
    }

    @Test
    fun `a landscape video is short and never reaches the cap`() {
        // 1920x1080 at 400 wide wants 225dp tall, well under a 500dp cap.
        assertEquals(
            225f,
            MediaGeometry.boxHeightForAspect(1920, 1080, availableWidth = 400f, maxHeight = 500f),
        )
    }

    @Test
    fun `a square video is exactly as tall as it is wide`() {
        assertEquals(
            400f,
            MediaGeometry.boxHeightForAspect(1000, 1000, availableWidth = 400f, maxHeight = 500f),
        )
    }

    @Test
    fun `an extreme portrait video is clamped to the cap, not its own height`() {
        // A 100x1000 sliver wants 4000dp tall at 400 wide -- the cap, not the sliver, wins.
        assertEquals(
            300f,
            MediaGeometry.boxHeightForAspect(100, 1000, availableWidth = 400f, maxHeight = 300f),
        )
    }

    @Test
    fun `an unknown video shape gets the cap outright`() {
        assertEquals(500f, MediaGeometry.boxHeightForAspect(0, 0, availableWidth = 400f, maxHeight = 500f))
        assertEquals(500f, MediaGeometry.boxHeightForAspect(-1, 1920, availableWidth = 400f, maxHeight = 500f))
        assertEquals(500f, MediaGeometry.boxHeightForAspect(1080, 1920, availableWidth = 0f, maxHeight = 500f))
    }
}
