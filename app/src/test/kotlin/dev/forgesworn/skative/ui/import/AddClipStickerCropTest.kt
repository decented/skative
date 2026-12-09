package dev.forgesworn.skative.ui.import

import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the crop square is clamped against while the next frame decodes.
 *
 * The field report of 2026-09-10 has the square jumping after the finger has
 * stopped. Part of that was the clamp: it read the preview bitmap's own
 * dimensions, and the preview is null for as long as a decode is in flight, so
 * a drag that landed in that window was clamped against a 0x0 frame -- which
 * treats the square as a fraction of nothing and yanks it back towards the
 * frame's short edge. The last frame's shape is kept on the state instead, and
 * it outlives any one bitmap.
 */
class AddClipStickerCropTest {

    private fun screen(frameWidth: Int, frameHeight: Int, cropSize: Float = 0.6f) = AddClipUiState(
        sport = Sport.SKATE,
        step = AddClipStep.STICKER,
        source = SourceVideo(
            id = "source-1",
            sha256 = "a".repeat(64),
            durationMs = 6_000,
            width = frameWidth,
            height = frameHeight,
        ),
        // The decode in flight: no bitmap on screen, and a finger still moving.
        stickerPreview = null,
        stickerFrameWidth = frameWidth,
        stickerFrameHeight = frameHeight,
        cropSize = cropSize,
    )

    @Test
    fun `a drag while the next frame decodes keeps the square where the finger put it`() {
        // 0.6 of the shorter side of a 16:9 frame is 0.3375 of its width, so
        // 0.6 across is a legal place for the square -- and was refused, back
        // to 0.4, whenever the preview happened to be null.
        val dragged = screen(1920, 1080).croppedTo(x = 0.6f, y = 0.2f, size = 0.6f)

        assertEquals(0.6f, dragged.cropX, 0.0001f)
        assertEquals(0.2f, dragged.cropY, 0.0001f)
        assertEquals(0.6f, dragged.cropSize, 0.0001f)
    }

    @Test
    fun `the square still cannot be dragged off the frame`() {
        val dragged = screen(1920, 1080).croppedTo(x = 0.95f, y = 0.95f, size = 0.6f)

        // The far edge of the square reaches the far edge of the frame on both
        // axes, and no further.
        assertEquals(1f - 0.3375f, dragged.cropX, 0.0001f)
        assertEquals(1f - 0.6f, dragged.cropY, 0.0001f)
    }

    @Test
    fun `with no frame known yet the square is clamped against a square frame`() {
        val dragged = AddClipUiState(sport = Sport.SKATE).croppedTo(x = 0.95f, y = 0.95f, size = 0.6f)

        assertEquals(0.4f, dragged.cropX, 0.0001f)
        assertEquals(0.4f, dragged.cropY, 0.0001f)
    }

    @Test
    fun `a quarter turn turns the frame the crop is clamped against`() {
        val turned = screen(1920, 1080).turnedAQuarter()

        assertEquals(1080, turned.stickerFrameWidth)
        assertEquals(1920, turned.stickerFrameHeight)
    }
}
