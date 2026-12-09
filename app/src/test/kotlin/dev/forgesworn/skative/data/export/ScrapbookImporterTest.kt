package dev.forgesworn.skative.data.export

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SessionEntity
import dev.forgesworn.skative.data.db.SourceVideoEntity
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The staging directory, and the one thing in it that must not be left lying
 * about (decisions-v0.2 §7, §5).
 *
 * A restore extracts the whole zip -- a 0.3.x backup's secret key included,
 * when it carried one -- into the app's external files directory, which a
 * desktop can read over USB. The rule is that the entry is off the disk the
 * moment it has been read, whatever happens afterwards, and that only its
 * pubkey is ever kept (§45).
 */
class ScrapbookImporterTest : RoomTest() {

    private val media: MediaStorage get() = MediaStorage(ApplicationProvider.getApplicationContext())

    private val staging: File = Files.createTempDirectory("skative-restore").toFile()

    private val identity = BackupIdentity(pubkeyHex = "a".repeat(64))

    @AfterTest
    fun tidy() {
        staging.deleteRecursively()
    }

    private fun importer() = ScrapbookImporter(db, media)

    @Test
    fun `the key is off the disk the moment it has been parsed`() {
        val file = File(staging, BackupIdentity.ENTRY).apply { writeText(OLD_IDENTITY_JSON) }

        val parsed = importer().readIdentity(staging)

        assertEquals(identity, parsed)
        assertFalse(file.exists(), "everything after the parse can throw, and the key must not wait for it")
    }

    @Test
    fun `a key file this build cannot read is deleted rather than left in the clear`() {
        val file = File(staging, BackupIdentity.ENTRY).apply { writeText("not json at all") }

        assertNull(importer().readIdentity(staging))
        assertFalse(file.exists())
    }

    @Test
    fun `a backup with no key in it reads as no key`() {
        assertNull(importer().readIdentity(staging))
    }

    @Test
    fun `a restore leaves nothing of its own behind in staging`() = runTest {
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = identity)

        val summary = importer().restore(out.toByteArray().inputStream())

        assertEquals(identity, summary.identity)
        val leftovers = media.stagingDir.listFiles().orEmpty()
            .filter { it.name.startsWith(MediaStorage.RESTORE_PREFIX) }
        assertTrue(leftovers.isEmpty(), "found $leftovers")
    }

    /**
     * §45, plan part D: a 0.3.x backup carries its secret key in
     * `identity.json`. Nothing else in the zip is encrypted to that key, so the
     * key is not needed for anything: the clips and claims come back, and the
     * identity reads as the pubkey alone.
     */
    @Test
    fun `an old-format backup with a secret key restores its clips and keeps no key`() = runTest {
        fillOneClip()
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = identity)
        val oldFormat = withIdentityEntry(out.toByteArray(), OLD_IDENTITY_JSON)
        db.clearAllTables()
        media.clipFile("clip-1").delete()
        media.thumbFile("clip-1").delete()

        val summary = importer().restore(oldFormat.inputStream())

        assertEquals(1, summary.clips)
        assertEquals(1, summary.claims)
        assertNotNull(db.clipDao().byId("clip-1"))
        assertTrue(media.clipFile("clip-1").isFile, "the clip's media came back")
        assertEquals(identity, summary.identity)
        assertFalse(summary.toString().contains(OLD_SECRET), "the old key must not survive the restore")
    }

    @Test
    fun `a backup from another account is refused and adds nothing`() = runTest {
        fillOneClip()
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = identity)
        db.clearAllTables()
        media.clipFile("clip-1").delete()

        kotlin.test.assertFailsWith<ForeignBackupException> {
            importer().restore(out.toByteArray().inputStream(), owner = "b".repeat(64))
        }

        assertNull(db.clipDao().byId("clip-1"))
        assertFalse(media.clipFile("clip-1").exists(), "nothing of the refused backup lands")
    }

    @Test
    fun `a backup from this account restores`() = runTest {
        fillOneClip()
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = identity)
        db.clearAllTables()

        assertEquals(1, importer().restore(out.toByteArray().inputStream(), owner = identity.pubkeyHex).claims)
    }

    /**
     * The earlier shared scrapbook names nobody. A claim it cannot show is
     * the rider's comes back Private, but with its handles, and its usual
     * withdrawal queued as this rider's: if the video was theirs it comes
     * down; if not, the deletes fail harmlessly.
     */
    @Test
    fun `a claim a backup naming nobody cannot show is the rider's is made private and its withdrawal queued`() = runTest {
        fillOneClip()
        val other = "b".repeat(64)
        db.claimPublicationDao().setPublication(
            id = "claim-1", visibility = "PUBLIC", publishedAt = 5,
            eventJson = """{"pubkey":"$other","kind":30580}""", eventId = "e".repeat(64),
            blobSha256 = "c".repeat(64), blobUrl = "https://cdn.test/${"c".repeat(64)}", stickerUrl = null,
            videoEventId = "f".repeat(64), videoKind = 22, blobServer = "https://upload.test",
        )
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = null)
        db.clearAllTables()

        importer().restore(out.toByteArray().inputStream(), owner = identity.pubkeyHex)

        val row = db.claimPublicationDao().byId("claim-1")!!
        assertEquals("PRIVATE", row.visibility)
        assertNull(row.publishedAt)
        assertEquals("c".repeat(64), row.blobSha256)
        assertEquals("https://upload.test", row.blobServer)
        val job = db.outboxDao().runnable().single()
        assertEquals(dev.forgesworn.skative.social.OutboxJobType.UNPUBLISH_CLAIM.name, job.type)
        assertEquals(identity.pubkeyHex, job.pubkey)
        assertEquals(listOf(dev.forgesworn.skative.social.UnpublishPlan.BlobTarget("c".repeat(64), "https://upload.test")),
            dev.forgesworn.skative.social.UnpublishPlan.clearBlobs(job.payload, null))
        assertEquals("f".repeat(64), dev.forgesworn.skative.social.UnpublishPlan.targets(job.payload, null).videoEventId)
    }

    /** Review 0.5.2: an older backup merged back does not resurrect a claim the rider has deleted. */
    @Test
    fun `a merge restore skips a claim the rider deleted and says so`() = runTest {
        fillOneClip()
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"), identity = identity)
        dev.forgesworn.skative.data.ScrapbookRepository(db).deleteClaim("claim-1")

        val summary = importer().restore(out.toByteArray().inputStream(), owner = identity.pubkeyHex)

        assertNull(db.claimDao().byId("claim-1"))
        assertEquals(0, summary.claims)
        assertEquals(1, summary.skippedDeletedClaims)
        assertEquals(0, summary.skippedClaims)
    }

    private suspend fun fillOneClip() {
        db.sourceVideoDao().upsert(
            SourceVideoEntity(
                id = "source-1",
                sha256 = "a".repeat(64),
                capturedAt = 1_700_000_000,
                durationMs = 12_000,
                width = 1080,
                height = 1920,
                deviceMake = null,
                deviceModel = null,
                contentUri = null,
            ),
        )
        db.clipDao().upsert(
            ClipEntity(
                id = "clip-1",
                sourceVideoId = "source-1",
                trimStartMs = 0,
                trimEndMs = 3_000,
                filePath = media.clipFile("clip-1").absolutePath,
                thumbnailPath = media.thumbFile("clip-1").absolutePath,
                stickerFrameMs = 1_000,
                stickerCropX = 0f,
                stickerCropY = 0f,
                stickerCropSize = 1f,
                sha256 = "b".repeat(64),
                createdAt = 1_700_000_100,
            ),
        )
        media.clipFile("clip-1").apply { parentFile?.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3))
        media.thumbFile("clip-1").apply { parentFile?.mkdirs() }.writeBytes(byteArrayOf(4))
        db.sessionDao().upsert(SessionEntity(id = "session-1", date = "2026-09-01", spotId = null, spotName = null, createdAt = 1))
        db.claimDao().upsert(
            ClaimEntity(
                id = "claim-1",
                sport = "skate",
                trickId = "kickflip",
                contextId = "ledge",
                modifierIds = "",
                variantKey = "skate|kickflip|ledge|",
                label = "Kickflip",
                clipId = "clip-1",
                sessionId = "session-1",
                performedAt = 1_700_000_000,
                claimedAt = 1_700_000_100,
                publishedAt = null,
                visibility = "PRIVATE",
                spotId = null,
                filmedByPubkey = null,
                caption = null,
                outcome = "LANDED",
                videoEventId = null,
                videoKind = null,
                brandIds = "",
            ),
        )
    }

    /** The same zip, with its `identity.json` swapped for [json]. */
    private fun withIdentityEntry(zip: ByteArray, json: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { writer ->
            ZipInputStream(zip.inputStream()).use { reader ->
                var entry = reader.nextEntry
                while (entry != null) {
                    if (entry.name != BackupIdentity.ENTRY) {
                        writer.putNextEntry(ZipEntry(entry.name))
                        reader.copyTo(writer)
                        writer.closeEntry()
                    }
                    entry = reader.nextEntry
                }
            }
            writer.putNextEntry(ZipEntry(BackupIdentity.ENTRY))
            writer.write(json.toByteArray(Charsets.UTF_8))
            writer.closeEntry()
        }
        return out.toByteArray()
    }

    private companion object {
        val OLD_SECRET = "7".repeat(64)

        /** What 0.3.x wrote when "include my secret key" was ticked. */
        val OLD_IDENTITY_JSON = """{"secretKeyHex":"$OLD_SECRET","pubkeyHex":"${"a".repeat(64)}"}"""
    }
}
