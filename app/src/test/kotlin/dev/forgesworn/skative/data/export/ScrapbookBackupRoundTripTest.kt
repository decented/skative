package dev.forgesworn.skative.data.export

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.GameAngleRequestEntity
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SessionAttendeeEntity
import dev.forgesworn.skative.data.db.SessionEntity
import dev.forgesworn.skative.data.db.SourceVideoEntity
import dev.forgesworn.skative.data.db.SponsorshipEntity
import dev.forgesworn.skative.data.db.SpotEntity
import dev.forgesworn.skative.data.db.LineEntity
import dev.forgesworn.skative.data.db.LineSegmentEntity
import dev.forgesworn.skative.data.db.TutorialLinkEntity
import dev.forgesworn.skative.data.db.TutorialMarkEntity
import dev.forgesworn.skative.data.db.TutorialVideoEntity
import dev.forgesworn.skative.data.db.TutorialVideoTombstoneEntity
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A backup, written and read back through a real database (decisions-v0.2 §7).
 *
 * The manifest tests hold the shape of the JSON; this one holds the thing the
 * rider actually cares about, which is that what went into the zip comes out
 * of it and lands in the tables -- and that restoring twice does not overwrite
 * what the device already has.
 */
class ScrapbookBackupRoundTripTest : RoomTest() {

    private val media: MediaStorage get() = MediaStorage(ApplicationProvider.getApplicationContext())

    private suspend fun fill() {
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
        db.sessionDao().upsert(SessionEntity(id = "session-1", date = "2026-09-01", spotId = "spot-1", spotName = null, createdAt = 1))
        db.spotDao().upsert(
            SpotEntity(
                id = "spot-1",
                name = "The bank behind Tesco",
                geohash = "gcpuvz0",
                precision = 7,
                kind = "street",
                latitude = 51.5,
                longitude = -0.12,
                tz = "Europe/London",
                editedLocally = true,
            ),
        )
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
                publishedAt = 1_700_000_200,
                visibility = "PUBLIC",
                spotId = "spot-1",
                filmedByPubkey = null,
                caption = null,
                outcome = "LANDED",
                videoEventId = "4".repeat(64),
                videoKind = 22,
                brandIds = "isle",
            ),
        )
        db.friendDao().upsert(
            FriendEntity(
                pubkey = "b".repeat(64),
                name = "Ollie",
                nip05 = null,
                addedAt = 1_700_000_000,
                source = "QR",
                sharedSecret = "s".repeat(64),
            ),
        )
        db.remoteClaimDao().upsert(
            RemoteClaimEntity(
                address = "30580:${"b".repeat(64)}:claim-9",
                authorPubkey = "b".repeat(64),
                claimId = "claim-9",
                // A Friends claim arrives in a gift wrap: no signed event, so no id.
                eventId = null,
                eventJson = """{"kind":30580}""",
                sport = "skate",
                trickId = "ollie",
                contextId = null,
                modifierIds = "",
                label = null,
                performed = null,
                caption = "",
                visibility = "FRIENDS",
                clipHash = "1".repeat(64),
                clipUrl = "https://blossom.example/1.blob",
                imageUrl = null,
                contentHash = "2".repeat(64),
                contentKeyHex = "3".repeat(64),
                chunkSize = null,
                createdAt = 1_700_000_000,
                receivedAt = 1_700_000_001,
            ),
        )
        db.vouchDao().upsert(
            VouchEntity(
                id = "vouch-1",
                claimAddress = "30580:${"b".repeat(64)}:claim-9",
                voucherPubkey = "c".repeat(64),
                claimantPubkey = "b".repeat(64),
                claimContentHash = "2".repeat(64),
                method = "in-person",
                clean = true,
                comment = "was there",
                createdAt = 1_700_000_200,
                eventJson = null,
            ),
        )
        db.sponsorshipDao().upsertAll(
            listOf(
                SponsorshipEntity(
                    riderPubkey = "b".repeat(64),
                    brandId = "isle",
                    level = "flow",
                    proof = "ATTESTATION",
                    proofEventId = "f".repeat(64),
                ),
            ),
        )
        // §19's game of SKATE by post: the three tables `GameTables.kt` says
        // are "for the export", which they were not until now.
        db.gameDao().upsert(
            GameEntity(
                id = "game-1",
                challengerPubkey = "b".repeat(64),
                opponentPubkey = "c".repeat(64),
                sport = "skate",
                letters = "SKATE",
                tries = 3,
                mode = "any",
                createdAt = 1_700_000_000,
                receivedAt = 1_700_000_000_000,
                mine = true,
            ),
        )
        db.gameMoveDao().upsert(
            GameMoveEntity(
                gameId = "game-1",
                claimAddress = "30580:${"b".repeat(64)}:claim-1",
                moveIndex = 0,
                riderPubkey = "b".repeat(64),
                role = "set",
                mode = "collection",
                sport = "skate",
                trickId = "kickflip",
                contextId = "ledge",
                modifierIds = "",
                label = "Kickflip",
                outcome = "landed",
                capturedAt = 1_700_000_000,
                createdAt = 1_700_000_100,
                claimId = "claim-1",
            ),
        )
        db.gameAngleRequestDao().upsert(
            GameAngleRequestEntity(
                gameId = "game-1",
                moveIndex = 0,
                askerPubkey = "c".repeat(64),
                note = "the landing is off screen",
                createdAt = 1_700_000_200,
            ),
        )
        // The offers inbox (§15): the content key came in one gift wrap and
        // is never sent again, and the state is the answer the rider gave.
        db.clipOfferDao().upsert(
            ClipOfferEntity(
                id = "offer-1",
                filmerPubkey = "b".repeat(64),
                sport = "skate",
                trickId = "kickflip",
                contextId = "ledge",
                modifierIds = "",
                label = "Kickflip",
                performed = "2026-09-01",
                spotId = "spot-1",
                trainId = "train-1",
                startMs = 0,
                endMs = 3_000,
                blobHash = "9".repeat(64),
                blobUrl = "https://blossom.example/9.blob",
                imageUrl = null,
                contentKeyHex = "8".repeat(64),
                chunkSize = null,
                caption = "",
                state = "ACCEPTED",
                createdAt = 1_700_000_000,
                receivedAt = 1_700_000_001,
                claimId = "claim-1",
                stickerPath = "/data/user/0/dev.forgesworn.skative/cache/offer-1-sticker.jpg",
            ),
        )
        // Who was here with the rider (§5): no relay holds a copy of this.
        db.sessionAttendeeDao().upsert(
            SessionAttendeeEntity(sessionId = "session-1", pubkey = "b".repeat(64), addedAt = 1_700_000_300),
        )
    }

    private fun tutorial(id: String, from: String, shared: Boolean = false) = TutorialLinkEntity(
        id = id,
        ownerPubkey = "a".repeat(64),
        fromPubkey = from,
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        kind = "VIDEO",
        title = "How to ollie ($id)",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "",
        shared = shared,
        createdAt = 1_700_000_000,
        updatedAt = 1_700_000_100,
    )

    /** One of the rider's own saves, shared, and one a friend shared with them. */
    private suspend fun fillTutorials() {
        db.tutorialLinkDao().upsert(tutorial("mine", from = "", shared = true))
        db.tutorialLinkDao().upsert(tutorial("theirs", from = "b".repeat(64)))
    }

    @Test
    fun `the rider's own saved links are in the backup, and a friend's are not`() = runTest {
        fill()
        fillTutorials()
        val zip = exported()

        db.clearAllTables()
        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(1, summary.tutorialLinks)
        val restored = db.tutorialLinkDao().observeForTrick("a".repeat(64), "skate", "ollie").first()
        assertEquals(listOf("mine"), restored.map { it.id }, "what a friend shared is not backed up")
        assertEquals("", restored.single().fromPubkey)
        assertTrue(restored.single().shared, "which saves the rider chose to share is kept")
    }

    @Test
    fun `restoring over saved links already there changes nothing`() = runTest {
        fill()
        fillTutorials()
        val zip = exported()
        db.tutorialLinkDao().upsert(tutorial("mine", from = "", shared = true).copy(title = "edited since"))

        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(0, summary.tutorialLinks)
        assertEquals("edited since", db.tutorialLinkDao().byKey("a".repeat(64), "", "mine")?.title)
        assertNotNull(db.tutorialLinkDao().byKey("a".repeat(64), "b".repeat(64), "theirs"), "a received row is left where it is")
    }

    private val owner = "a".repeat(64)
    private val friend = "b".repeat(64)
    private val blobHash = "c".repeat(64)

    private fun video(id: String, from: String, shared: Boolean = true, file: java.io.File? = null) = TutorialVideoEntity(
        id = id,
        ownerPubkey = owner,
        fromPubkey = from,
        title = "How to ollie ($id)",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "fakie",
        filePath = file?.absolutePath,
        durationMs = 62_000,
        width = 720,
        height = 1280,
        blobHash = blobHash.takeIf { shared },
        blobUrl = "https://blossom.example/$blobHash".takeIf { shared },
        contentKey = """{"v":1,"alg":"AES-256-GCM","x":"$blobHash","key":"${"d".repeat(64)}","chunk":65536}""".takeIf { shared },
        blobServer = "https://upload.example".takeIf { shared },
        shared = shared,
        notForU18 = false,
        createdAt = 1_700_000_000,
        updatedAt = 1_700_000_100,
        workedAt = 1_700_000_200L.takeIf { from.isNotEmpty() },
    )

    /** One of the rider's own uploads with its video on disk, one a friend shared, a tombstone and a mark. */
    private suspend fun fillVideos(): java.io.File {
        val file = media.tutorialFile("mine").also { it.writeBytes(ByteArray(2048) { i -> (i * 5).toByte() }) }
        db.tutorialVideoDao().upsert(video("mine", from = "", file = file))
        db.tutorialVideoDao().upsert(video("theirs", from = friend))
        db.tutorialVideoDao().putTombstone(TutorialVideoTombstoneEntity("gone", owner, friend, 5, 6))
        db.tutorialVideoDao().putMark(TutorialMarkEntity(owner, "mine", friend, 7))
        return file
    }

    @Test
    fun `the rider's own uploaded tutorials and their files are in the backup, nothing else`() = runTest {
        val file = fillVideos()
        val bytes = file.readBytes()
        val zip = exported()
        file.delete()

        db.clearAllTables()
        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(1, summary.tutorialVideos)
        val restored = db.tutorialVideoDao().observeForTrick(owner, "skate", "ollie").first()
        assertEquals(listOf("mine"), restored.map { it.id }, "what a friend shared is not backed up")
        val row = restored.single()
        assertEquals("", row.fromPubkey)
        assertTrue(row.shared)
        assertEquals(blobHash, row.blobHash)
        assertNotNull(row.contentKey, "the key comes back, so it can be re-sent without a second upload")
        assertEquals("https://upload.example", row.blobServer, "and the server it went to")
        assertNull(row.workedAt)
        assertEquals(media.tutorialFile("mine").absolutePath, row.filePath)
        assertEquals(bytes.toList(), media.tutorialFile("mine").readBytes().toList(), "the video is in the zip")
        assertNull(db.tutorialVideoDao().tombstone(owner, friend, "gone"), "tombstones are a phone's own bookkeeping")
        assertNull(db.tutorialVideoDao().mark(owner, "mine", friend), "marks are friends' statements, not the rider's scrapbook")
    }

    @Test
    fun `a restored tutorial sends nothing`() = runTest {
        fillVideos()
        val zip = exported()
        db.clearAllTables()

        ScrapbookImporter(db, media).restore(zip.inputStream())

        assertTrue(db.outboxDao().observeAll(100).first().isEmpty())
    }

    @Test
    fun `restoring over an upload changes nothing, and one with no video is dropped`() = runTest {
        val file = fillVideos()
        val zip = exported()
        db.tutorialVideoDao().upsert(video("mine", from = "", file = file).copy(title = "edited since"))

        val again = ScrapbookImporter(db, media).restore(zip.inputStream())
        assertEquals(0, again.tutorialVideos)
        assertEquals("edited since", db.tutorialVideoDao().byKey(owner, "", "mine")?.title)

        // A zip whose tutorial file is missing: the row would play nothing, so it is not restored.
        file.delete()
        val noFile = exported()
        db.clearAllTables()
        val summary = ScrapbookImporter(db, media).restore(noFile.inputStream())
        assertEquals(0, summary.tutorialVideos)
        assertEquals(1, summary.skippedTutorials)
        assertTrue(summary.hasSkipped)
        assertNull(db.tutorialVideoDao().byKey(owner, "", "mine"))
    }

    /** A line of two tricks, the first with `claim-1` (filled in by [fill]), cut from `source-1` in `session-1`. */
    private suspend fun fillLine() {
        db.claimDao().upsert(db.claimDao().byId("claim-1")!!.claim.copy(lineId = "line-1"))
        db.lineDao().insert(
            LineEntity(id = "line-1", sport = "skate", sourceVideoId = "source-1", spotId = "spot-1", sessionId = "session-1", createdAt = 5),
        )
        db.lineSegmentDao().upsertAll(
            listOf(
                LineSegmentEntity(
                    id = "seg-a", lineId = "line-1", idx = 0, startMs = 0, endMs = 3_000, trickId = "kickflip",
                    contextId = "stairs", modifierIds = "", outcome = "LANDED", claimId = "claim-1", clipId = "clip-1",
                ),
                LineSegmentEntity(
                    id = "seg-b", lineId = "line-1", idx = 1, startMs = 4_000, endMs = 8_000, trickId = "ollie",
                    contextId = "rail", modifierIds = "switch", outcome = "BAIL",
                ),
            ),
        )
    }

    @Test
    fun `a line and its tricks survive a backup`() = runTest {
        fill()
        fillLine()
        val zip = exported()

        db.clearAllTables()
        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(1, summary.lines)
        val line = db.lineDao().byId("line-1")
        assertNotNull(line)
        assertEquals(listOf("seg-a", "seg-b"), line.segments.map { it.id }.sorted())
        assertEquals("rail", line.segments.single { it.id == "seg-b" }.contextId, "each trick keeps its own obstacle")
        assertEquals("claim-1", line.segments.single { it.id == "seg-a" }.claimId)
        assertNull(line.segments.single { it.id == "seg-b" }.claimId)
        assertEquals("line-1", db.claimDao().byId("claim-1")?.claim?.lineId)
    }

    @Test
    fun `restoring over a line already there changes nothing`() = runTest {
        fill()
        fillLine()
        val zip = exported()
        db.lineSegmentDao().upsert(db.lineSegmentDao().byId("seg-b")!!.copy(trickId = "edited"))

        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(0, summary.lines)
        assertEquals("edited", db.lineSegmentDao().byId("seg-b")?.trickId)
    }

    private suspend fun exported(): ByteArray {
        val out = ByteArrayOutputStream()
        ScrapbookExporter(db, media).export(out, enabledSports = setOf("skate"))
        return out.toByteArray()
    }

    @Test
    fun `everything a relay could not hand back comes out of the zip again`() = runTest {
        fill()
        val zip = exported()

        // A fresh scrapbook: everything in the backup is new to it.
        db.clearAllTables()
        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(1, summary.friends)
        assertEquals(1, summary.remoteClaims)
        assertEquals(1, summary.vouches)
        assertEquals(1, summary.sponsorships)
        assertEquals(1, summary.games)
        assertEquals(1, summary.gameMoves)
        assertEquals(1, summary.gameAngleRequests)
        assertEquals(1, summary.clipOffers)
        assertEquals(1, summary.sessionAttendees)

        val offer = db.clipOfferDao().byId("offer-1")
        assertEquals("ACCEPTED", offer?.state, "an offer already answered must not be offered again")
        assertEquals("8".repeat(64), offer?.contentKeyHex, "the key that opens the blob arrives once")
        assertEquals("claim-1", offer?.claimId)
        assertNull(offer?.stickerPath, "the decrypted sticker is a cache file, not a backup")

        val attendee = db.sessionAttendeeDao().all().single()
        assertEquals("session-1", attendee.sessionId)
        assertEquals("b".repeat(64), attendee.pubkey)

        val game = db.gameDao().byId("game-1")
        assertEquals("SKATE", game?.letters)
        assertTrue(game?.mine == true, "which side opened the game is this device's own reading of it")
        val move = db.gameMoveDao().forGame("game-1").single()
        assertEquals("claim-1", move.claimId)
        assertEquals("set", move.role)
        val ask = db.gameAngleRequestDao().all().single()
        assertEquals("the landing is off screen", ask.note)

        val friend = db.friendDao().byPubkey("b".repeat(64))
        assertEquals("s".repeat(64), friend?.sharedSecret, "the in-person scan happens once")
        val remote = db.remoteClaimDao().byAddress("30580:${"b".repeat(64)}:claim-9")
        assertEquals("3".repeat(64), remote?.contentKeyHex, "a friend's clip key arrives once, in the wrap")
        assertNotNull(db.vouchDao().mine("30580:${"b".repeat(64)}:claim-9", "c".repeat(64)))
        assertEquals(1, db.sponsorshipDao().all().size)

        val claim = db.claimDao().byId("claim-1")?.claim
        assertEquals("4".repeat(64), claim?.videoEventId, "a restored phone must be able to unpublish the video")
        assertEquals("isle", claim?.brandIds)

        val spot = db.spotDao().byId("spot-1")
        assertEquals("street", spot?.kind)
        assertEquals(51.5, spot?.latitude)
        assertTrue(spot?.editedLocally == true, "the rider's own spot must not come back as a seed's to overwrite")
    }

    @Test
    fun `restoring over what is already there adds nothing and changes nothing`() = runTest {
        fill()
        val zip = exported()

        val summary = ScrapbookImporter(db, media).restore(zip.inputStream())

        assertEquals(0, summary.claims)
        assertEquals(0, summary.friends)
        assertEquals(0, summary.remoteClaims)
        assertEquals(0, summary.vouches)
        assertEquals(0, summary.sponsorships)
        assertEquals(0, summary.games)
        assertEquals(0, summary.gameMoves)
        assertEquals(0, summary.gameAngleRequests)
        assertEquals(0, summary.clipOffers)
        assertEquals(0, summary.sessionAttendees)
        assertEquals(
            "/data/user/0/dev.forgesworn.skative/cache/offer-1-sticker.jpg",
            db.clipOfferDao().byId("offer-1")?.stickerPath,
            "the sticker this install already decrypted is not thrown away by a restore over the top",
        )
        assertEquals(1, db.claimDao().all().size)
        assertEquals(1, db.gameDao().all().size)
        assertEquals("s".repeat(64), db.friendDao().byPubkey("b".repeat(64))?.sharedSecret)
    }
}
