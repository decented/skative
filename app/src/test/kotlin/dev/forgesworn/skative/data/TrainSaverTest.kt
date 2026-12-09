package dev.forgesworn.skative.data

import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.StickerCrop
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The two decisions in [TrainSaver.writeClip] that are not plumbing: a
 * segment's clip row carries the size of the file that was actually written
 * (§7, §20b), and the filmer's own turn from the add-train rotate control
 * (§25g).
 *
 * A train's segments used to be recorded with no width and no height, which is
 * what the player seeds its letterbox from -- so every segment of a run filmed
 * in landscape drew stretched down a portrait screen until the decoder caught
 * up, and a segment shared on published a NIP-71 `imeta` with no `dim`. And
 * until §25g, no segment carried a rotation at all -- see [TrainRotationTest]
 * for the rest of that: whether the turn actually reaches every segment's
 * trim.
 */
class TrainSaverTest {

    private val crop = StickerCrop.centred(1920, 1080)

    private fun row(measured: Pair<Int, Int>?, rotation: Int? = null) = trainSegmentClip(
        clipId = "clip-1",
        sourceId = "source-1",
        startMs = 2_000,
        endMs = 6_000,
        file = File("/tmp/clips/clip-1.mp4"),
        thumbnail = File("/tmp/thumbs/clip-1.jpg"),
        stickerOffsetMs = 2_000,
        crop = crop,
        measured = measured,
        sha256 = "a".repeat(64),
        createdAt = 1_700_000_000_000,
        rotation = rotation,
    )

    @Test
    fun `a measured segment carries its own width and height`() {
        val clip = row(1920 to 1080)

        assertEquals(1920, clip.width)
        assertEquals(1080, clip.height)
    }

    @Test
    fun `a segment the file would not measure records no size rather than a guess`() {
        val clip = row(null)

        assertNull(clip.width)
        assertNull(clip.height)
    }

    @Test
    fun `a segment carries no rotation until the rotate control gives it one`() {
        assertNull(row(1920 to 1080).rotation)
    }

    @Test
    fun `a segment carries the filmer's rotate control (§25g)`() {
        assertEquals(90, row(1080 to 1920, rotation = 90).rotation)
    }

    @Test
    fun `the rest of the row is still the segment that was cut`() {
        val clip = row(1080 to 1920)

        assertEquals("clip-1", clip.id)
        assertEquals("source-1", clip.sourceVideoId)
        assertEquals(2_000, clip.trimStartMs)
        assertEquals(6_000, clip.trimEndMs)
        assertEquals(2_000, clip.stickerFrameMs)
        assertEquals(crop.x, clip.stickerCropX)
        assertEquals(crop.size, clip.stickerCropSize)
        assertEquals("a".repeat(64), clip.sha256)
    }

    @Test
    fun `a measured landscape segment letterboxes instead of stretching`() {
        // Why the two columns matter at all: the player's first frames are
        // drawn from the row, before the decoder has said anything.
        val clip = row(1920 to 1080)
        val width = assertNotNull(clip.width)
        val height = assertNotNull(clip.height)

        val fitted = MediaGeometry.letterbox(1080, 2400, width, height)
        val stretched = MediaGeometry.letterbox(1080, 2400, 0, 0)

        assertEquals(1080, fitted.width)
        assertEquals(607, fitted.height)
        // What a row with no size gets: the whole box, and a stretched clip.
        assertEquals(2400, stretched.height)
    }
}
