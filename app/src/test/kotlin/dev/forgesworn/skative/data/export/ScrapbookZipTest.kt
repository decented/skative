package dev.forgesworn.skative.data.export

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The manifest/zip round trip (spec §28): everything [ScrapbookZip.write]
 * puts in a zip comes back unchanged from [ScrapbookZip.read], using real
 * files in a temp dir rather than mocks.
 */
class ScrapbookZipTest {

    private fun tempDir(): File = java.nio.file.Files.createTempDirectory("scrapbook-zip-test").toFile()

    private fun sampleManifest(): ScrapbookManifest = ScrapbookManifest(
        exportedAt = 1_700_000_000_000L,
        enabledSports = listOf("skate", "bmx"),
        sourceVideos = listOf(
            ManifestSourceVideo(
                id = "src-1",
                sha256 = "abc123",
                capturedAt = 1_699_000_000_000L,
                durationMs = 12_000,
                width = 1920,
                height = 1080,
                deviceMake = "Google",
                deviceModel = "Pixel 8",
                contentUri = null,
            ),
        ),
        clips = listOf(
            ManifestClip(
                id = "clip-1",
                sourceVideoId = "src-1",
                trimStartMs = 1000,
                trimEndMs = 4000,
                stickerFrameMs = 2000,
                stickerCropX = 0.1f,
                stickerCropY = 0.2f,
                stickerCropSize = 0.6f,
                sha256 = "def456",
                createdAt = 1_699_000_500_000L,
            ),
        ),
        sessions = listOf(
            ManifestSession(id = "session-1", date = "2026-09-01", spotId = "spot-1", spotName = "Manchester", createdAt = 1_699_000_000_000L),
        ),
        spots = listOf(ManifestSpot(id = "spot-1", name = "Manchester", geohash = "gcw2j", precision = 5)),
        claims = listOf(
            ManifestClaim(
                id = "claim-1",
                sport = "skate",
                trickId = "kickflip",
                contextId = "flat",
                modifierIds = "",
                variantKey = "skate|kickflip|flat|",
                label = "Kickflip on Flat ground",
                clipId = "clip-1",
                sessionId = "session-1",
                performedAt = 1_699_000_000_000L,
                claimedAt = 1_699_000_600_000L,
                publishedAt = null,
                visibility = "PRIVATE",
                spotId = "spot-1",
                filmedByPubkey = null,
                caption = null,
                outcome = "LANDED",
                nostrEventJson = """{"id":"abc"}""",
                nostrEventId = "abc",
                blobSha256 = null,
                blobUrl = null,
                stickerUrl = null,
            ),
        ),
        goals = listOf(ManifestGoal(id = "goal-1", sport = "skate", trickId = "ollie", contextId = "flat", createdAt = 1_699_000_000_000L)),
    )

    @Test
    fun `the manifest round trips through a zip byte for byte`() {
        val dir = tempDir()
        val clipFile = File(dir, "source-clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val thumbFile = File(dir, "source-thumb.jpg").apply { writeBytes(byteArrayOf(5, 6)) }
        val stickerFile = File(dir, "source-sticker.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        val zipFile = File(dir, "export.zip")
        val manifest = sampleManifest()
        zipFile.outputStream().use { out ->
            ScrapbookZip.write(out, manifest) { clipId ->
                assertEquals("clip-1", clipId)
                ExportMediaFiles(clip = clipFile, thumb = thumbFile, sticker = stickerFile)
            }
        }

        val restoreDir = File(dir, "restored").apply { mkdirs() }
        var manifestSeenEarly: ScrapbookManifest? = null
        val readManifest = zipFile.inputStream().use { input ->
            ScrapbookZip.read(
                inputStream = input,
                onManifest = { manifestSeenEarly = it },
                destinationFor = { entryName -> File(restoreDir, entryName.replace('/', '_')) },
            )
        }

        assertEquals(manifest, readManifest)
        assertEquals(manifest, manifestSeenEarly)

        assertTrue(File(restoreDir, "clips_clip-1.mp4").readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertTrue(File(restoreDir, "thumbs_clip-1.jpg").readBytes().contentEquals(byteArrayOf(5, 6)))
        assertTrue(File(restoreDir, "stickers_clip-1.jpg").readBytes().contentEquals(byteArrayOf(7, 8, 9)))
    }

    @Test
    fun `a destination of null skips copying that entry`() {
        val dir = tempDir()
        val clipFile = File(dir, "source-clip.mp4").apply { writeBytes(byteArrayOf(1)) }
        val thumbFile = File(dir, "source-thumb.jpg").apply { writeBytes(byteArrayOf(2)) }
        val stickerFile = File(dir, "source-sticker.jpg").apply { writeBytes(byteArrayOf(3)) }

        val zipFile = File(dir, "export.zip")
        zipFile.outputStream().use { out ->
            ScrapbookZip.write(out, sampleManifest()) { ExportMediaFiles(clipFile, thumbFile, stickerFile) }
        }

        val restoreDir = File(dir, "restored").apply { mkdirs() }
        zipFile.inputStream().use { input ->
            ScrapbookZip.read(inputStream = input, destinationFor = { null })
        }

        assertFalse(restoreDir.listFiles()?.isNotEmpty() ?: false)
    }

    @Test
    fun `media before the manifest is refused rather than silently dropped`() {
        val dir = tempDir()
        val zipFile = File(dir, "reordered.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("clips/clip-1.mp4"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry(ScrapbookZip.MANIFEST_ENTRY))
            zip.write(ScrapbookZip.json.encodeToString(ScrapbookManifest.serializer(), sampleManifest()).toByteArray())
            zip.closeEntry()
        }

        kotlin.test.assertFailsWith<IllegalArgumentException> {
            zipFile.inputStream().use { ScrapbookZip.read(inputStream = it, destinationFor = { null }) }
        }
    }

    @Test
    fun `a clip whose video is not on the phone is reported`() {
        val dir = tempDir()
        val thumbFile = File(dir, "thumb.jpg").apply { writeBytes(byteArrayOf(2)) }
        val missing = java.io.ByteArrayOutputStream().use { out ->
            ScrapbookZip.write(out, sampleManifest()) { ExportMediaFiles(File(dir, "gone.mp4"), thumbFile, thumbFile) }
        }
        assertEquals(listOf("clip-1"), missing)
    }

    @Test
    fun `reading a zip with no manifest fails clearly`() {
        val dir = tempDir()
        val zipFile = File(dir, "not-a-scrapbook.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("hello.txt"))
            zip.write("hi".toByteArray())
            zip.closeEntry()
        }

        val error = kotlin.runCatching {
            zipFile.inputStream().use { input -> ScrapbookZip.read(inputStream = input, destinationFor = { null }) }
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    /**
     * A backup from a newer build is refused, and says so.
     *
     * The schema version was being written and never read, which made it
     * decoration. Reading on is the one thing that must not happen: unknown
     * fields are dropped silently, so the restore would look like it worked
     * and would quietly discard whatever the newer version had added -- and
     * nothing would ever tell the rider. Older zips still read, which is the
     * other half of the rule.
     */
    @Test
    fun `a backup from a newer version of Skative is refused rather than half read`() {
        val dir = tempDir()
        val zipFile = File(dir, "from-the-future.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry(ScrapbookZip.MANIFEST_ENTRY))
            zip.write(
                """{"schemaVersion": ${MANIFEST_SCHEMA_VERSION + 1}, "exportedAt": 1}""".toByteArray(),
            )
            zip.closeEntry()
        }

        val error = kotlin.runCatching {
            zipFile.inputStream().use { input -> ScrapbookZip.read(inputStream = input, destinationFor = { null }) }
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException, "a newer backup must not be half restored")
        assertTrue(error.message.orEmpty().contains("newer version"), "the rider has to be told why")
    }

    @Test
    fun `a backup from an older version still reads`() {
        val dir = tempDir()
        val zipFile = File(dir, "old.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry(ScrapbookZip.MANIFEST_ENTRY))
            zip.write("""{"schemaVersion": 1, "exportedAt": 1}""".toByteArray())
            zip.closeEntry()
        }

        val manifest = zipFile.inputStream().use { input ->
            ScrapbookZip.read(inputStream = input, destinationFor = { null })
        }

        assertEquals(1, manifest.schemaVersion)
    }
}
