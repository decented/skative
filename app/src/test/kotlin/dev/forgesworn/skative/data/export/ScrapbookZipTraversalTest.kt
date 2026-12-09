package dev.forgesworn.skative.data.export

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A zip is a file the rider picked with the document picker. It may not be one
 * Skative wrote, and an entry name is the attacker's to choose.
 */
class ScrapbookZipTraversalTest {

    private fun tempDir(): File = java.nio.file.Files.createTempDirectory("scrapbook-traversal").toFile()

    @Test
    fun `an entry that climbs out of its prefix has no media entry`() {
        assertNull(ScrapbookZip.mediaEntry("clips/../../../../data/data/dev.forgesworn.skative/x.mp4"))
        assertNull(ScrapbookZip.mediaEntry("clips/../evil.mp4"))
        assertNull(ScrapbookZip.mediaEntry("clips/nested/evil.mp4"))
        assertNull(ScrapbookZip.mediaEntry("clips/..\\evil.mp4"))
        assertNull(ScrapbookZip.mediaEntry("thumbs/a/b.jpg"))
        assertNull(ScrapbookZip.mediaEntry("stickers/...jpg"))
        assertNull(ScrapbookZip.mediaEntry("clips/.mp4"))
        assertNull(ScrapbookZip.mediaEntry("../manifest.json"))
        assertNull(ScrapbookZip.mediaEntry("elsewhere/clip.mp4"))
        assertNull(ScrapbookZip.mediaEntry("tutorials/../evil.mp4"))
        assertNull(ScrapbookZip.mediaEntry("tutorials/nested/evil.mp4"))
        assertNull(ScrapbookZip.mediaEntry("tutorials/evil.jpg"))
    }

    @Test
    fun `an ordinary media entry names its kind and its clip id`() {
        assertEquals(
            ScrapbookZip.MediaEntry(ScrapbookZip.MediaKind.CLIP, "clip-1"),
            ScrapbookZip.mediaEntry("clips/clip-1.mp4"),
        )
        assertEquals(
            ScrapbookZip.MediaEntry(ScrapbookZip.MediaKind.THUMB, "clip-1"),
            ScrapbookZip.mediaEntry("thumbs/clip-1.jpg"),
        )
        assertEquals(
            ScrapbookZip.MediaEntry(ScrapbookZip.MediaKind.STICKER, "clip-1"),
            ScrapbookZip.mediaEntry("stickers/clip-1.jpg"),
        )
        assertEquals(
            ScrapbookZip.MediaEntry(ScrapbookZip.MediaKind.TUTORIAL, "tutorial-1"),
            ScrapbookZip.mediaEntry("tutorials/tutorial-1.mp4"),
        )
    }

    @Test
    fun `a crafted zip cannot write outside the directory it was pointed at`() {
        val dir = tempDir()
        val zipFile = File(dir, "hostile.zip")
        ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(ScrapbookZip.MANIFEST_ENTRY))
            zip.write(
                ScrapbookZip.json
                    .encodeToString(ScrapbookManifest.serializer(), ScrapbookManifest(exportedAt = 1))
                    .toByteArray(Charsets.UTF_8),
            )
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("clips/../../pwned.mp4"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }

        val target = File(dir, "target").apply { mkdirs() }
        zipFile.inputStream().use { input ->
            ScrapbookZip.read(
                inputStream = input,
                // A caller that resolves the entry name naively -- exactly the
                // mistake -- still must not get a write outside the root.
                destinationFor = { entryName -> File(target, entryName) },
            )
        }

        assertFalse(File(dir, "pwned.mp4").exists())
        assertTrue(target.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a destination inside the directory it was given is written`() {
        val dir = tempDir()
        val zipFile = File(dir, "fine.zip")
        ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(ScrapbookZip.MANIFEST_ENTRY))
            zip.write(
                ScrapbookZip.json
                    .encodeToString(ScrapbookManifest.serializer(), ScrapbookManifest(exportedAt = 1))
                    .toByteArray(Charsets.UTF_8),
            )
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("clips/clip-1.mp4"))
            zip.write(byteArrayOf(9, 9))
            zip.closeEntry()
        }

        val target = File(dir, "target").apply { mkdirs() }
        zipFile.inputStream().use { input ->
            ScrapbookZip.read(inputStream = input, destinationFor = { File(target, "clip-1.mp4") })
        }

        assertTrue(File(target, "clip-1.mp4").readBytes().contentEquals(byteArrayOf(9, 9)))
    }
}
