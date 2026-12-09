package dev.forgesworn.skative.data.export

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.PartSourceChapter
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.protocol.*
import dev.forgesworn.skative.social.FriendTrains
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.*

class PartsBackupTest : RoomTest() {
    private val owner = "a".repeat(64)
    private val hash = "c".repeat(64)
    private val media get() = MediaStorage(ApplicationProvider.getApplicationContext())
    private fun part(id: String = "p1") = PartEntity(id, owner, "Two minute part", "skate", "", "", 120000, 1280, 720,
        Json.encodeToString(listOf(PartSourceChapter("source", 1000, 6000, "Ollie", "skate", "ollie"))),
        renderSha256 = Digests.sha256("saved render".toByteArray()).toHex(), hasMusic = true, notForU18 = true,
        visibility = "PRIVATE", createdAt = 1)
    private fun remote(at: Long = 100) = RemotePartEntity(SkativePart.address(owner, "remote"), owner, "remote", "Received part", "skate",
        hash, "https://blossom.test/$hash", null, "b".repeat(64), 65536,
        SkativePart.encodeChapters(listOf(PartChapter(1000, 6000, "Ollie", "skate", "ollie"))),
        120000, true, false, at, 1, null, "")
    /** The smallest thing that reads as a whole JPEG: start of image ... end of image. */
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
    private fun friendClaim(at: Long) = ManifestRemoteClaim(address = "30580:$owner:friend-clip", authorPubkey = owner, claimId = "friend-clip",
        eventJson = "{}", sport = "skate", trickId = "ollie", modifierIds = "", caption = "", visibility = "FRIENDS", contentHash = hash,
        contentKeyHex = "b".repeat(64), createdAt = at, receivedAt = 1)
    private fun friendTrain(at: Long) = ManifestRemoteTrain("t1", owner, "Train", "skate", "https://blossom.test/$hash", hash,
        contentKeyHex = "b".repeat(64), eventJson = "{}", createdAt = at, receivedAt = 1)
    @AfterTest fun cleanup() { media.partFile("p1").delete(); media.partPosterFile("p1").delete() }

    @Test fun `saved video poster and encrypted received metadata survive real ZIP export restore`() = runBlocking<Unit> {
        val local = part().copy(filePath = media.partFile("p1").absolutePath, posterPath = media.partPosterFile("p1").absolutePath)
        File(local.filePath).writeText("saved render"); File(local.posterPath!!).writeBytes(jpeg)
        db.partDao().upsert(local); db.remotePartDao().upsert(remote())
        val output = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(output, setOf("skate"))
        var manifest: ScrapbookManifest? = null
        ScrapbookZip.read(output.toByteArray().inputStream(), onManifest = { manifest = it }, destinationFor = { null })
        assertEquals("", assertNotNull(manifest).parts.single().filePath)
        assertEquals(13, assertNotNull(manifest).schemaVersion)
        db.clearAllTables(); File(local.filePath).delete(); File(local.posterPath!!).delete()
        ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        val restored = assertNotNull(db.partDao().byId("p1"))
        assertEquals("saved render", File(restored.filePath).readText())
        assertContentEquals(jpeg, File(restored.posterPath!!).readBytes())
        assertEquals(local.renderSha256, restored.renderSha256); assertTrue(restored.hasMusic && restored.notForU18)
        assertEquals(remote().contentKeyHex, db.remotePartDao().byAddress(remote().address)?.contentKeyHex)
        assertTrue(db.outboxDao().runnable().isEmpty(), "Restore must not re-share anything")
    }

    @Test fun `missing or tampered video is not inserted and no file is installed`() = runBlocking<Unit> {
        val local = part(); val file = media.partFile("p1").apply { writeText("corrupted render") }
        val output = ByteArrayOutputStream()
        ScrapbookZip.write(output, ScrapbookManifest(exportedAt = 1, parts = listOf(local)), partFilesFor = { file to null }) { error("No source clips in this backup") }
        file.delete(); ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        assertNull(db.partDao().byId("p1")); assertFalse(file.exists())
        val missing = ByteArrayOutputStream()
        ScrapbookZip.write(missing, ScrapbookManifest(exportedAt = 1, parts = listOf(local))) { error("No source clips in this backup") }
        ScrapbookImporter(db, media).restore(missing.toByteArray().inputStream())
        assertNull(db.partDao().byId("p1"))
    }

    @Test fun `a failed media install rolls back the rows and a retry restores the file`() = runBlocking<Unit> {
        val destination = media.partFile("p1")
        destination.writeText("saved render")
        val output = ByteArrayOutputStream()
        ScrapbookZip.write(output, ScrapbookManifest(exportedAt = 1, parts = listOf(part())),
            partFilesFor = { destination to null }) { error("No source clips") }
        check(destination.delete() && destination.mkdir())
        try {
            assertFailsWith<java.io.IOException> { ScrapbookImporter(db, media).restore(output.toByteArray().inputStream()) }
            assertNull(db.partDao().byId("p1"))
        } finally {
            destination.delete()
        }
        val restored = ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        assertEquals(1, restored.parts)
        assertEquals("saved render", destination.readText())
    }

    @Test fun `a withdrawal arriving while the ZIP is read prevents a stale restore`() = runBlocking<Unit> {
        val clip = friendClaim(99)
        val output = ByteArrayOutputStream()
        ScrapbookZip.write(output, ScrapbookManifest(exportedAt = 1, remoteClaims = listOf(clip))) { error("No source clips") }
        val stream = object : java.io.FilterInputStream(output.toByteArray().inputStream()) {
            override fun close() {
                super.close()
                runBlocking { db.remoteWithdrawalDao().upsert(RemoteWithdrawalEntity(owner, clip.address, 100, 100)) }
            }
        }
        val summary = ScrapbookImporter(db, media).restore(stream)
        assertEquals(0, summary.remoteClaims)
        assertTrue(db.remoteClaimDao().all().isEmpty())
    }

    @Test fun `restore respects local and backup withdrawals and cannot assert public proof`() {
        val row = remote().copy(contentKeyHex = null, arrivedPublic = true, eventId = "e".repeat(64))
        val manifest = ScrapbookManifest(exportedAt = 1, remoteParts = listOf(row))
        val restored = RestorePlan.of(manifest, RestorePlan.Existing())
        assertFalse(restored.newRemoteParts.single().arrivedPublic)
        assertTrue(RestorePlan.of(manifest, RestorePlan.Existing(withdrawals = mapOf((owner to row.address) to 100L))).newRemoteParts.isEmpty())
        val withdrawn = manifest.copy(partWithdrawals = listOf(ManifestPartWithdrawal(owner, row.address, 101, 1)))
        assertTrue(RestorePlan.of(withdrawn, RestorePlan.Existing()).newRemoteParts.isEmpty())
        assertEquals(1, RestorePlan.of(withdrawn.copy(remoteParts = listOf(row.copy(createdAt = 102))), RestorePlan.Existing()).newRemoteParts.size)
    }

    @Test fun `unsafe part names and malformed chapters cannot become installed files`() {
        for (bad in listOf(part("../outside"), part().copy(chapters = "bad"), part().copy(renderSha256 = "invalid"),
            part().copy(ownerPubkey = "invalid"), part().copy(durationMs = -1))) {
            assertTrue(RestorePlan.of(ScrapbookManifest(exportedAt = 1, parts = listOf(bad)), RestorePlan.Existing()).newParts.isEmpty())
        }
        assertNull(ScrapbookZip.mediaEntry("parts/../outside.mp4"))
        assertNull(ScrapbookZip.mediaEntry("partposters/../../outside.jpg"))
        val old = Json { ignoreUnknownKeys = true }.decodeFromString<ScrapbookManifest>("""{"schemaVersion":12,"exportedAt":1}""")
        assertTrue(old.parts.isEmpty() && old.remoteParts.isEmpty() && old.partWithdrawals.isEmpty())
    }

    @Test fun `restore drops friends claims and trains withdrawn since the backup but keeps newer re-shares`() {
        val manifest = ScrapbookManifest(exportedAt = 1, remoteClaims = listOf(friendClaim(100)), remoteTrains = listOf(friendTrain(100)))
        val withdrawn = RestorePlan.Existing(withdrawals = mapOf(
            (owner to friendClaim(100).address) to 100L, (owner to FriendTrains.address("t1")) to 100L))
        val older = ScrapbookManifest(exportedAt = 1, remoteClaims = listOf(friendClaim(99)), remoteTrains = listOf(friendTrain(99)))
        val plan = RestorePlan.of(older, withdrawn)
        assertTrue(plan.newRemoteClaims.isEmpty()); assertTrue(plan.newRemoteTrains.isEmpty())
        // A share made after the withdrawal, or in the same second (live ingest keeps a tie), comes back.
        for (at in listOf(100L, 101L)) {
            val reshared = ScrapbookManifest(exportedAt = 1, remoteClaims = listOf(friendClaim(at)), remoteTrains = listOf(friendTrain(at)))
            val back = RestorePlan.of(reshared, withdrawn)
            assertEquals(1, back.newRemoteClaims.size); assertEquals(1, back.newRemoteTrains.size)
        }
        // The tombstone belongs to one owner: another author's train with the same id is untouched.
        val other = ScrapbookManifest(exportedAt = 1, remoteTrains = listOf(friendTrain(100).copy(authorPubkey = "d".repeat(64))))
        assertEquals(1, RestorePlan.of(other, withdrawn).newRemoteTrains.size)
        // Nothing withdrawn: both come back.
        val plain = RestorePlan.of(manifest, RestorePlan.Existing())
        assertEquals(1, plain.newRemoteClaims.size); assertEquals(1, plain.newRemoteTrains.size)
    }

    @Test fun `a truncated or foreign poster is not installed but the part and its render are`() = runBlocking<Unit> {
        val local = part().copy(filePath = media.partFile("p1").absolutePath, posterPath = media.partPosterFile("p1").absolutePath)
        File(local.filePath).writeText("saved render"); File(local.posterPath!!).writeText("not a jpeg")
        db.partDao().upsert(local)
        val output = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(output, setOf("skate"))
        db.clearAllTables(); File(local.filePath).delete(); File(local.posterPath!!).delete()
        ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        val restored = assertNotNull(db.partDao().byId("p1"))
        assertEquals("saved render", File(restored.filePath).readText())
        assertNull(restored.posterPath); assertFalse(media.partPosterFile("p1").exists())
    }

    @Test fun `poster check accepts a whole JPEG only`() {
        val directory = java.nio.file.Files.createTempDirectory("poster-check").toFile()
        try {
            fun file(bytes: ByteArray) = File(directory, "p.jpg").apply { writeBytes(bytes) }
            assertTrue(PartPosters.valid(file(jpeg)))
            assertFalse(PartPosters.valid(file(jpeg.copyOf(jpeg.size - 1))), "truncated: no end of image")
            assertFalse(PartPosters.valid(file("not a jpeg".toByteArray())))
            assertFalse(PartPosters.valid(file(ByteArray(0))))
            assertFalse(PartPosters.valid(File(directory, "missing.jpg")))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `restore caps received parts per author and keeps the newest`() = runBlocking<Unit> {
        val rows = (1..105).map { remote(1000L + it).copy(address = SkativePart.address(owner, "r$it"), partId = "r$it") }
        val output = ByteArrayOutputStream()
        ScrapbookZip.write(output, ScrapbookManifest(exportedAt = 1, remoteParts = rows)) { error("No source clips in this backup") }
        ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        val kept = db.remotePartDao().all()
        assertEquals(100, kept.size)
        assertTrue(kept.all { it.createdAt > 1005 })
    }

    @Test fun `restore bounds the tombstones it brings back`() = runBlocking<Unit> {
        val now = System.currentTimeMillis() / 1000
        val withdrawals = (1..250).map { ManifestPartWithdrawal(owner, SkativePart.address(owner, "w$it"), now - 10, now - it) } +
            ManifestPartWithdrawal(owner, SkativePart.address(owner, "ancient"), 5, 5)
        val output = ByteArrayOutputStream()
        ScrapbookZip.write(output, ScrapbookManifest(exportedAt = 1, partWithdrawals = withdrawals)) { error("No source clips in this backup") }
        ScrapbookImporter(db, media).restore(output.toByteArray().inputStream())
        val kept = db.remoteWithdrawalDao().all()
        assertEquals(200, kept.size)
        assertTrue(kept.none { it.address.endsWith(":ancient") })
    }
}
