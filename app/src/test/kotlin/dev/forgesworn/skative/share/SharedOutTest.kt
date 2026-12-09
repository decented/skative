package dev.forgesworn.skative.share

import java.io.File
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedOutTest {

    private val root = createTempDirectory("shared-out-test").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private val now = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    private fun file(dir: File, name: String, ageMs: Long): File =
        File(dir, name).also {
            it.parentFile.mkdirs()
            it.writeText("x")
            it.setLastModified(now - ageMs)
        }

    @Test
    fun `a part is named for the minute it was made`() {
        assertEquals("part-20261004-1530.mp4", ShareNames.partFile(java.time.LocalDateTime.of(2026, 10, 4, 15, 30, 59)))
        assertEquals("part-20260105-0905.mp4", ShareNames.partFile(java.time.LocalDateTime.of(2026, 1, 5, 9, 5)))
    }

    @Test
    fun `a free name is used as it is`() {
        val dir = SharedOut.directory(root)
        assertEquals(File(dir, "part-20261004-1530.mp4"), SharedOut.uniqueFile(dir, "part-20261004-1530.mp4"))
    }

    @Test
    fun `a taken name gets -2, -3 and so on before the extension, and nothing is overwritten`() {
        val dir = SharedOut.directory(root)
        val first = file(dir, "part-20261004-1530.mp4", 0L)
        assertEquals(File(dir, "part-20261004-1530-2.mp4"), SharedOut.uniqueFile(dir, "part-20261004-1530.mp4"))
        file(dir, "part-20261004-1530-2.mp4", 0L)
        assertEquals(File(dir, "part-20261004-1530-3.mp4"), SharedOut.uniqueFile(dir, "part-20261004-1530.mp4"))
        assertEquals("x", first.readText())
        file(dir, "skate-bag-20261004.pdf", 0L)
        assertEquals(File(dir, "skate-bag-20261004-2.pdf"), SharedOut.uniqueFile(dir, "skate-bag-20261004.pdf"))
    }

    @Test
    fun `the directory is shared-out under the cache`() {
        val dir = SharedOut.directory(root)
        assertEquals("shared-out", dir.name)
        assertTrue(dir.isDirectory)
        assertEquals(root, dir.parentFile)
    }

    @Test
    fun `files older than a day go and newer ones stay`() {
        val dir = SharedOut.directory(root)
        val old = file(dir, "skate-bag-20261001.pdf", 25 * hour)
        val fresh = file(dir, "skate-bag-20261004.pdf", 2 * hour)
        val edge = file(dir, "just-inside.png", 23 * hour)
        assertEquals(1, SharedOut.prune(dir, now))
        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(edge.exists())
    }

    @Test
    fun `old files in sub-folders go too, and a bare folder is removed`() {
        val dir = SharedOut.directory(root)
        val cards = File(dir, "part-cards")
        file(cards, "a.png", 30 * hour)
        file(cards, "b.png", 40 * hour)
        val keep = File(dir, "recent")
        file(keep, "c.png", hour)
        assertEquals(2, SharedOut.prune(dir, now))
        assertFalse(cards.exists())
        assertTrue(File(keep, "c.png").exists())
    }

    @Test
    fun `pruning an empty or missing directory is fine`() {
        assertEquals(0, SharedOut.prune(SharedOut.directory(root), now))
        assertEquals(0, SharedOut.prune(File(root, "nope"), now))
    }

    @Test
    fun `bag files are named for the sport and the day`() {
        assertEquals("skate-bag-20261004.pdf", ShareNames.bagFile("skate", LocalDate.of(2026, 10, 4), "pdf"))
        assertEquals("bmx-bag-20260105.png", ShareNames.bagFile("bmx", LocalDate.of(2026, 1, 5), "png"))
    }

    @Test
    fun `the rider's name is their profile name, then the persona, then nothing`() {
        assertEquals("Sam", ShareNames.riderName(" Sam ", "Persona"))
        assertEquals("Persona", ShareNames.riderName("", "Persona"))
        assertEquals("Persona", ShareNames.riderName(null, " Persona"))
        assertNull(ShareNames.riderName("  ", null))
        assertNull(ShareNames.riderName(null, ""))
    }
}
