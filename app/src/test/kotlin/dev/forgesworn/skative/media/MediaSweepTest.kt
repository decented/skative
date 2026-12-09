package dev.forgesworn.skative.media

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the launch-time sweep is allowed to delete (decisions-v0.2 §7).
 *
 * The files are written before the rows that name them, so anything the
 * scrapbook has never heard of is litter -- unless it is new enough to be a
 * save that is still running, which is the one case where deleting is
 * deleting a rider's clip out from under them.
 */
class MediaSweepTest {

    private val root: File = Files.createTempDirectory("skative-sweep").toFile()

    private val now = 1_800_000_000_000L

    @AfterTest
    fun tidy() {
        root.deleteRecursively()
    }

    private fun file(dir: String, name: String, ageMillis: Long): File =
        File(root, dir).also { it.mkdirs() }.resolve(name).apply {
            writeText("x")
            setLastModified(now - ageMillis)
        }

    private val old = MediaSweep.GRACE_MILLIS * 2

    @Test
    fun `a clip file no row names is swept`() {
        val stray = file("clips", "stray.mp4", old)

        val removed = MediaSweep.sweep(listOf(File(root, "clips") to emptySet<String>()), now)

        assertEquals(1, removed)
        assertFalse(stray.exists())
    }

    @Test
    fun `a clip a row still names is left alone`() {
        val kept = file("clips", "kept.mp4", old)

        val removed = MediaSweep.sweep(listOf(File(root, "clips") to setOf("kept")), now)

        assertEquals(0, removed)
        assertTrue(kept.exists())
    }

    @Test
    fun `a file younger than the grace period is a save in flight`() {
        val inFlight = file("clips", "half-written.mp4", MediaSweep.GRACE_MILLIS / 2)

        val removed = MediaSweep.sweep(listOf(File(root, "clips") to emptySet<String>()), now)

        assertEquals(0, removed)
        assertTrue(inFlight.exists())
    }

    @Test
    fun `thumbnails stickers and roll thumbnails are swept by their own ids`() {
        file("clips", "a.mp4", old)
        file("thumbs", "a.jpg", old)
        file("stickers", "a.jpg", old)
        val orphanThumb = file("thumbs", "gone.jpg", old)
        val orphanSticker = file("stickers", "gone.jpg", old)
        val rollThumb = file("rollthumbs", "source-1.jpg", old)
        val orphanRollThumb = file("rollthumbs", "source-2.jpg", old)

        val removed = MediaSweep.sweep(
            listOf(
                File(root, "clips") to setOf("a"),
                File(root, "thumbs") to setOf("a"),
                File(root, "stickers") to setOf("a"),
                File(root, "rollthumbs") to setOf("source-1"),
            ),
            now,
        )

        assertEquals(3, removed)
        assertFalse(orphanThumb.exists())
        assertFalse(orphanSticker.exists())
        assertFalse(orphanRollThumb.exists())
        assertTrue(rollThumb.exists())
        assertTrue(File(root, "clips/a.mp4").exists())
    }

    @Test
    fun `an abandoned staging directory is swept`() {
        val abandoned = File(root, "staging/restore-1700000000000").also { it.mkdirs() }
        abandoned.resolve("identity.json").writeText("""{"secretKeyHex":"deadbeef"}""")
        abandoned.setLastModified(now - old)

        val removed = MediaSweep.sweepStale(File(root, "staging"), "restore-", now)

        assertEquals(1, removed)
        assertFalse(abandoned.exists(), "the key must not be left in the clear for ever")
    }

    @Test
    fun `a restore still extracting is not swept out from under itself`() {
        val running = File(root, "staging/restore-1799999999999").also { it.mkdirs() }
        running.resolve("CLIP__clip-1.mp4").writeText("x")
        running.setLastModified(now - MediaSweep.GRACE_MILLIS / 2)

        assertEquals(0, MediaSweep.sweepStale(File(root, "staging"), "restore-", now))
        assertTrue(running.exists())
    }

    @Test
    fun `only the restore directories are swept, not whatever else lives in staging`() {
        val other = File(root, "staging/something-else").also { it.mkdirs() }
        other.setLastModified(now - old)

        assertEquals(0, MediaSweep.sweepStale(File(root, "staging"), "restore-", now))
        assertTrue(other.exists())
    }

    @Test
    fun `a directory that was never created sweeps nothing`() {
        assertEquals(0, MediaSweep.sweep(listOf(File(root, "never") to emptySet<String>()), now))
    }
}
