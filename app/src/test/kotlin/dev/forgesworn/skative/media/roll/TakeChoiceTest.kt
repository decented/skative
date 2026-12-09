package dev.forgesworn.skative.media.roll

import dev.forgesworn.skative.media.ClipRotation
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two decisions §25m turns on: what becomes of the take once a clip has
 * been cut out of it, and whether the clip has to be a second file at all.
 */
class TakeChoiceTest {

    private val root: File = Files.createTempDirectory("skative-take-choice").toFile()

    /** Old enough that a file carrying this timestamp is past every grace period. */
    private val aWhileAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1_000L

    @AfterTest
    fun tidy() {
        root.deleteRecursively()
    }

    // --- the rider's choice ------------------------------------------------

    @Test
    fun `discarding leaves the take where it is, for the sweep`() {
        val disposal = TakeChoice.disposalOf(keepInGallery = false, reusedAsClip = false)

        assertEquals(TakeChoice.TakeHome.TAKE, disposal.home)
        assertFalse(disposal.copyToGallery)
        assertFalse(disposal.deleteTakeFile)
    }

    @Test
    fun `discarding a take that became the clip points the shelf at the clip`() {
        val disposal = TakeChoice.disposalOf(keepInGallery = false, reusedAsClip = true)

        assertEquals(TakeChoice.TakeHome.CLIP, disposal.home)
        assertFalse(disposal.copyToGallery)
        // There is nothing left in `takes` to delete: it *is* the clip now.
        assertFalse(disposal.deleteTakeFile)
    }

    @Test
    fun `keeping copies the take to the gallery and drops the app's own copy`() {
        val disposal = TakeChoice.disposalOf(keepInGallery = true, reusedAsClip = false)

        assertEquals(TakeChoice.TakeHome.GALLERY, disposal.home)
        assertTrue(disposal.copyToGallery)
        assertTrue(disposal.deleteTakeFile)
    }

    @Test
    fun `keeping a take that became the clip copies it and has nothing to delete`() {
        val disposal = TakeChoice.disposalOf(keepInGallery = true, reusedAsClip = true)

        assertEquals(TakeChoice.TakeHome.GALLERY, disposal.home)
        assertTrue(disposal.copyToGallery)
        assertFalse(disposal.deleteTakeFile)
    }

    // --- whether a second file is needed at all ----------------------------

    private fun reuses(
        takeInHand: Boolean = true,
        startMs: Long = 0,
        endMs: Long = 20_000,
        durationMs: Long = 20_000,
        rotation: Int = ClipRotation.NONE,
        width: Int = 1920,
        height: Int = 1080,
    ) = TakeChoice.reusesTake(
        takeInHand = takeInHand,
        trimStartMs = startMs,
        trimEndMs = endMs,
        durationMs = durationMs,
        rotationDegrees = rotation,
        width = width,
        height = height,
    )

    @Test
    fun `the whole of an unturned take inside the cap is the clip`() {
        assertTrue(reuses())
    }

    @Test
    fun `a cut out of the middle is not`() {
        assertFalse(reuses(startMs = 4_000))
        assertFalse(reuses(endMs = 16_000))
    }

    @Test
    fun `a quarter turn has to be baked in, so the export runs`() {
        assertFalse(reuses(rotation = 90))
    }

    @Test
    fun `a take bigger than the export cap is re-encoded like any other source`() {
        assertFalse(reuses(width = 3840, height = 2160))
    }

    @Test
    fun `somebody else's file is never ours to move`() {
        assertFalse(reuses(takeInHand = false))
    }

    // --- the seam ----------------------------------------------------------

    @Test
    fun `a whole-take clip is the take's own file, and nothing is re-encoded`() = runTest {
        val take = File(root, "takes/source-1.mp4").apply {
            parentFile?.mkdirs()
            writeText("the footage")
        }
        val clip = File(root, "clips/clip-1.mp4")
        var trims = 0
        var announced = 0

        val marker = TakeChoice.markerFor(take.parentFile!!, "source-1")

        val reused = TakeChoice.clipFileFrom(
            take = take,
            clipFile = clip,
            reuse = true,
            marker = marker,
            onReuse = { announced++ },
        ) { trims++ }

        assertTrue(reused)
        assertEquals(0, trims)
        // Whoever tidies up after a failed save has to know the clip file is
        // the rider's only copy of the take.
        assertEquals(1, announced)
        assertFalse(take.exists())
        assertEquals("the footage", clip.readText())
        // And it has to survive the process dying, so it is on disk.
        assertEquals("clip-1", marker.readText())
        // A rename carries the old timestamp, which would put the clip file
        // outside the orphan sweep's grace period the moment it landed.
        assertTrue(clip.lastModified() > aWhileAgo)
    }

    @Test
    fun `a move that cannot happen leaves no note saying it did`() = runTest {
        val takes = File(root, "takes").also { it.mkdirs() }
        val marker = TakeChoice.markerFor(takes, "source-gone")

        val reused = TakeChoice.clipFileFrom(
            take = File(takes, "source-gone.mp4"),
            clipFile = File(root, "clips/clip-gone.mp4"),
            reuse = true,
            marker = marker,
        ) { }

        assertFalse(reused)
        assertFalse(marker.exists())
    }

    // --- where a row says its file is --------------------------------------

    @Test
    fun `a file's uri round-trips, however it was spelled`() {
        val file = File(root, "takes/source-9.mp4")

        assertEquals(file.absolutePath, TakeChoice.fileAt(TakeChoice.uriOf(file))?.absolutePath)
        assertEquals(file.absolutePath, TakeChoice.fileAt("file://" + file.absolutePath)?.absolutePath)
        assertNull(TakeChoice.fileAt("content://media/external/video/media/42"))
        assertNull(TakeChoice.fileAt(null))
    }

    @Test
    fun `reclaiming a clip turns it back into a take`() {
        val clip = File(root, "clips/clip-4.mp4").apply {
            parentFile?.mkdirs()
            writeText("the whole run")
            setLastModified(aWhileAgo)
        }
        val take = File(root, "takes/source-4.mp4")

        assertTrue(TakeChoice.reclaim(clip, take))
        assertFalse(clip.exists())
        assertEquals("the whole run", take.readText())
        // The few days it gets start now, not when it was filmed.
        assertTrue(take.lastModified() > aWhileAgo)
    }

    @Test
    fun `there is nothing to reclaim from a clip that is not there`() {
        assertFalse(TakeChoice.reclaim(File(root, "clips/never.mp4"), File(root, "takes/source-5.mp4")))
    }

    @Test
    fun `a real trim writes its own file and leaves the take alone`() = runTest {
        val take = File(root, "takes/source-2.mp4").apply {
            parentFile?.mkdirs()
            writeText("the footage")
        }
        val clip = File(root, "clips/clip-2.mp4")
        var trims = 0

        val reused = TakeChoice.clipFileFrom(take = take, clipFile = clip, reuse = false) {
            trims++
            clip.parentFile?.mkdirs()
            clip.writeText("three seconds of it")
        }

        assertFalse(reused)
        assertEquals(1, trims)
        assertTrue(take.exists())
        assertEquals("three seconds of it", clip.readText())
    }

    @Test
    fun `a take that has gone falls back to the trim rather than failing the save`() = runTest {
        val clip = File(root, "clips/clip-3.mp4")
        var trims = 0

        var announced = 0
        val reused = TakeChoice.clipFileFrom(
            take = File(root, "takes/never-written.mp4"),
            clipFile = clip,
            reuse = true,
            onReuse = { announced++ },
        ) {
            trims++
            clip.parentFile?.mkdirs()
            clip.writeText("exported")
        }

        assertFalse(reused)
        assertEquals(1, trims)
        assertEquals(0, announced)
        assertEquals("exported", clip.readText())
    }
}
