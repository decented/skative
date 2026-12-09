package dev.forgesworn.skative.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The Finish step's still (§37a.3): the shaders' maths on the CPU. */
class LookPreviewTest {

    /** A frame whose every pixel encodes where it is: red is x, green is y. */
    private fun gradient(w: Int, h: Int) = PreviewFrame(w, h, IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        (0xFF shl 24) or ((x * 255 / (w - 1)) shl 16) or ((y * 255 / (h - 1)) shl 8)
    })

    private fun Int.red() = this shr 16 and 0xFF
    private fun Int.green() = this shr 8 and 0xFF
    private fun Int.luma() = (red() * 299 + green() * 587 + (this and 0xFF) * 114) / 1000

    @Test
    fun `no look is the frame itself`() {
        val frame = gradient(16, 9)
        assertSame(frame, LookPreview.apply(PartLook.NONE, frame))
    }

    @Test
    fun `fisheye magnifies the middle and keeps the corners on the frame's own corners`() {
        val frame = gradient(160, 90)
        val out = LookPreview.fisheye(frame, vignette = 0f)
        assertEquals(160 to 90, out.width to out.height)
        // A quarter of the way across, the source is nearer the centre than a quarter.
        val quarter = out.pixels[45 * 160 + 40]
        assertTrue(quarter.red() > frame.pixels[45 * 160 + 40].red(), "pulled towards the centre")
        // The corners sample the corners: no black, nothing off the frame.
        assertTrue(out.pixels[0].red() <= 3 && out.pixels[0].green() <= 3)
        assertTrue(out.pixels.last().red() >= 252 && out.pixels.last().green() >= 252)
    }

    @Test
    fun `the fisheye vignette darkens the corners and leaves the middle`() {
        val white = PreviewFrame(64, 36, IntArray(64 * 36) { 0xFFFFFFFF.toInt() })
        val out = LookPreview.fisheye(white)
        assertEquals(255, out.pixels[18 * 64 + 32].luma())
        assertTrue(out.pixels[0].luma() < 160)
    }

    @Test
    fun `analog crops to the middle 4 by 3, either way round`() {
        val landscape = LookPreview.crop43(gradient(160, 90))
        assertEquals(120 to 90, landscape.width to landscape.height)
        val portrait = LookPreview.crop43(gradient(90, 160))
        assertEquals(90 to 120, portrait.width to portrait.height)
        val already = LookPreview.crop43(gradient(120, 90))
        assertEquals(120 to 90, already.width to already.height)
        assertEquals(120 to 90, LookPreview.apply(PartLook.ANALOG, gradient(160, 90)).let { it.width to it.height })
        // A clip fitted whole in the export is shown whole.
        assertEquals(90 to 160, LookPreview.apply(PartLook.ANALOG, gradient(90, 160), fills = false).let { it.width to it.height })
    }

    @Test
    fun `analog lifts the blacks, keeps a grey grey, and leaves the colour washed rather than gone`() {
        val black = LookPreview.analog(PreviewFrame(8, 8, IntArray(64) { 0xFF000000.toInt() }))
        assertTrue(black.pixels.all { it.luma() in 4..16 }, "lifted and grainy")
        val grey = LookPreview.analog(PreviewFrame(8, 8, IntArray(64) { 0xFF808080.toInt() }))
        assertTrue(grey.pixels.all { it.luma() in 100..140 })
        val red = LookPreview.analog(PreviewFrame(8, 8, IntArray(64) { 0xFFFF0000.toInt() }))
        assertTrue(red.pixels.all { it.red() > it.green() + 60 })
    }

    @Test
    fun `the same frame and seed make the same still`() {
        val frame = gradient(40, 30)
        assertTrue(LookPreview.analog(frame, 1f).pixels.contentEquals(LookPreview.analog(frame, 1f).pixels))
    }
}
