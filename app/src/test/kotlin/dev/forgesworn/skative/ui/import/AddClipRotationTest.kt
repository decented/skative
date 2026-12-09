package dev.forgesworn.skative.ui.import

import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.StickerCrop
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The trim step's rotate button (the second dogfood report).
 *
 * A phone that starts recording pointed at the ground has no gravity to read,
 * guesses, and writes the guess into the file; every player honours it and the
 * trick comes out upside down. Nothing in the geometry was wrong -- the app was
 * being faithful to a label that was a lie -- so the fix is a button, and these
 * are the rules it has to keep:
 *
 * - **Four taps are a no-op.** The button is safe to press when you are not
 *   sure which way it goes, because there is no state to get lost in.
 * - **A turn re-shapes the clip.** The size the pick step reports and the size
 *   the trimmer exports both come from the *turned* source, not the shot one.
 * - **The crop follows the frame.** A square two thirds along a landscape frame
 *   is somewhere else entirely once that frame is portrait.
 */
class AddClipRotationTest {

    /** The state the pick step leaves behind: a source, and a crop centred on it. */
    private fun screenWith(width: Int, height: Int): AddClipUiState {
        val centred = StickerCrop.centred(width, height)
        return AddClipUiState(
            sport = Sport.SKATE,
            step = AddClipStep.TRIM,
            source = SourceVideo(
                id = "source-1",
                sha256 = "a".repeat(64),
                durationMs = 6_000,
                width = width,
                height = height,
            ),
            cropX = centred.x,
            cropY = centred.y,
            cropSize = centred.size,
        )
    }

    @Test
    fun `four taps bring the clip back to where it started`() {
        var state = screenWith(3840, 2160)
        repeat(4) { state = state.turnedAQuarter() }

        assertEquals(0, state.rotation)
        assertEquals(3840 to 2160, state.turnedSourceSize)
    }

    @Test
    fun `one tap turns a landscape source into a portrait clip`() {
        val state = screenWith(3840, 2160).turnedAQuarter()

        assertEquals(90, state.rotation)
        assertEquals(2160 to 3840, state.turnedSourceSize)
    }

    @Test
    fun `two taps leave a landscape source landscape, the other way up`() {
        val state = screenWith(3840, 2160).turnedAQuarter().turnedAQuarter()

        assertEquals(180, state.rotation)
        assertEquals(3840 to 2160, state.turnedSourceSize)
    }

    @Test
    fun `the turn the rider chose is what the export is planned from`() {
        val state = screenWith(1920, 1080).turnedAQuarter()
        val plan = MediaGeometry.exportPlan(
            width = state.source!!.width,
            height = state.source!!.height,
            rotationDegrees = state.rotation,
        )

        assertEquals(90, plan.rotationDegrees)
        assertEquals(1080 to 1920, plan.outputSize)
    }

    @Test
    fun `the crop square is re-centred on the frame the rider can now see`() {
        val landscape = screenWith(3840, 2160)
        val turned = landscape.turnedAQuarter()

        // On a landscape frame the default square is 0.6 of the *shorter* side,
        // so it is a third of the width and sits a third of the way across. Turn
        // the frame and those two numbers swap over with it.
        assertEquals(landscape.cropY, turned.cropX, 0.0001f)
        assertEquals(landscape.cropX, turned.cropY, 0.0001f)
    }

    @Test
    fun `a source nothing has measured can still be turned`() {
        val state = AddClipUiState(sport = Sport.SKATE).turnedAQuarter()

        assertEquals(90, state.rotation)
        assertEquals(null, state.turnedSourceSize)
    }
}
