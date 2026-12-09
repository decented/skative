package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.social.ClipOfferState
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What goes when a claim goes (§3, §15, §16).
 *
 * A delete used to leave three kinds of debris behind, none of which anything
 * ever came back for: an emptied session still drawn as a dated heading, the
 * imported source video the clip was cut from, and -- worst -- the offer the
 * rider accepted to make the claim, still ACCEPTED, still naming a claim id
 * that no longer resolves and still holding the content key for a blob nothing
 * renders.
 *
 * A real database rather than a fake, because the interesting half of this is
 * what `clips` cascading on `source_videos` does when the parent is deleted.
 */
class ScrapbookDeletesTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)

    // ---- what a claim leaves behind ---------------------------------------

    @Test
    fun `deleting the last claim in a session takes the session with it`() = runTest {
        seed()

        scrapbook.deleteClaim("claim-1")

        assertNull(db.sessionDao().byId("session-1"), "an emptied session is a heading nothing will ever fill")
    }

    @Test
    fun `a deleted claim is remembered, so a merge restore does not bring it back`() = runTest {
        seed()

        scrapbook.deleteClaim("claim-1")

        assertEquals(listOf("claim-1"), db.deletedClaimDao().ids())
    }

    @Test
    fun `only the newest deleted claims are remembered`() = runTest {
        (1..5).forEach { db.deletedClaimDao().upsert(DeletedClaimEntity("old-$it", it.toLong())) }
        db.deletedClaimDao().upsert(DeletedClaimEntity("newest", 100))

        db.deletedClaimDao().trim(keep = 2)

        assertEquals(setOf("newest", "old-5"), db.deletedClaimDao().ids().toSet())
    }

    @Test
    fun `a claim's withdrawals outlive it and one that gave up is tried again`() = runTest {
        seed()
        fun job(id: String, type: String, state: String) = OutboxEntity(
            id = id, type = type, claimId = "claim-1", payload = "{}", state = state, attempts = 5,
            lastError = "relay said no", progress = 0, createdAt = 1, updatedAt = 1, pubkey = "a".repeat(64),
        )
        db.outboxDao().upsert(job("withdraw-old-blob", "UNPUBLISH_CLAIM", "FAILED"))
        db.outboxDao().upsert(job("publish", "PUBLISH_CLAIM", "PENDING"))

        scrapbook.deleteClaim("claim-1")

        val kept = assertNotNull(db.outboxDao().byId("withdraw-old-blob"), "the only copy of an older blob's handle")
        assertEquals("PENDING", kept.state)
        assertEquals(0, kept.attempts)
        assertNull(db.outboxDao().byId("publish"), "a publish of a claim that is gone can only fail")
    }

    @Test
    fun `a session with another claim in it stays`() = runTest {
        seed()
        db.clipDao().upsert(clip("clip-2"))
        db.claimDao().upsert(claim("claim-2", clipId = "clip-2").toEntity())

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sessionDao().byId("session-1"))
    }

    @Test
    fun `a session a train still groups by keeps its heading when the last claim goes`() = runTest {
        seed()
        db.trainDao().insert(
            TrainEntity(
                id = "train-1", sourceVideoId = "source-1", sport = "skate", spotId = null,
                contextId = "flat", sessionId = "session-1", createdAt = 2,
            ),
        )

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sessionDao().byId("session-1"), "the train is still filed under that afternoon")
    }

    @Test
    fun `deleting the last clip cut from an imported video takes the import too`() = runTest {
        seed()

        scrapbook.deleteClaim("claim-1")

        assertNull(db.sourceVideoDao().byId("source-1"), "an import exists only for the clip cut from it")
    }

    @Test
    fun `a roll survives the last clip cut from it, because the shelf is the rider's`() = runTest {
        seed(origin = SourceOrigin.ROLL)

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sourceVideoDao().byId("source-1"), "a roll is footage the rider kept, not scaffolding")
    }

    @Test
    fun `a source another clip is still cut from is left alone`() = runTest {
        seed()
        db.clipDao().upsert(clip("clip-2"))

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sourceVideoDao().byId("source-1"))
        assertNotNull(db.clipDao().byId("clip-2"), "the other clip must not go down with the source")
    }

    @Test
    fun `deleting a claim made from an offer hands the offer back its no`() = runTest {
        seed()
        db.clipOfferDao().upsert(offer(state = ClipOfferState.ACCEPTED.name, claimId = "claim-1"))

        scrapbook.deleteClaim("claim-1")

        val row = assertNotNull(db.clipOfferDao().byId("offer-1"))
        assertEquals(ClipOfferState.DECLINED.name, row.state, "the inbox only shows PENDING; ACCEPTED dangles forever")
        assertNull(row.claimId, "the offer pointed at a claim that is gone")
        assertNull(row.contentKeyHex, "the key opens a blob nothing renders any more")
    }

    // ---- the sweep --------------------------------------------------------

    @Test
    fun `an import nothing was left cut from is swept up`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.IMPORT))

        assertEquals(1, scrapbook.removeDeadSources { true })

        assertNull(db.sourceVideoDao().byId("source-1"))
    }

    @Test
    fun `a roll whose file the rider deleted from their gallery is swept up`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.ROLL))

        assertEquals(1, scrapbook.removeDeadSources { false })

        assertNull(db.sourceVideoDao().byId("source-1"), "the shelf would show a tile that never opens")
    }

    @Test
    fun `a roll whose file is still there stays, clip or no clip`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.ROLL))

        assertEquals(0, scrapbook.removeDeadSources { true })

        assertNotNull(db.sourceVideoDao().byId("source-1"))
    }

    @Test
    fun `a source with clips is never swept, whatever its file says`() = runTest {
        seed(origin = SourceOrigin.ROLL)

        assertEquals(0, scrapbook.removeDeadSources { false })

        assertNotNull(db.sourceVideoDao().byId("source-1"), "clips cascade: sweeping the parent would take them")
        assertNotNull(db.clipDao().byId("clip-1"))
    }

    // ---- removing a roll from the shelf, by hand (§35 session 3, review) --

    @Test
    fun `removing a roll with no clips takes the row and reports success`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.ROLL))

        assertEquals(true, scrapbook.removeRoll("source-1"))

        assertNull(db.sourceVideoDao().byId("source-1"))
    }

    @Test
    fun `removing a roll with clips does nothing and reports failure`() = runTest {
        seed(origin = SourceOrigin.ROLL)

        assertEquals(false, scrapbook.removeRoll("source-1"), "a source with clips is never deleted this way")

        assertNotNull(db.sourceVideoDao().byId("source-1"))
        assertNotNull(db.clipDao().byId("clip-1"), "the clip -- and the claim it is evidence for -- must survive")
    }

    @Test
    fun `removing a roll that is already gone is a no-op, not a crash`() = runTest {
        assertEquals(false, scrapbook.removeRoll("no-such-source"))
    }

    // ---- a line's or train's source row is not scaffolding ------------------

    private suspend fun lineOn(sourceId: String) = db.lineDao().insert(
        LineEntity(id = "line-1", sport = "skate", sourceVideoId = sourceId, spotId = null, sessionId = "session-1", createdAt = 2),
    )

    private suspend fun trainOn(sourceId: String) = db.trainDao().insert(
        TrainEntity(
            id = "train-1", sourceVideoId = sourceId, sport = "skate", spotId = null,
            contextId = "flat", sessionId = "session-1", createdAt = 2,
        ),
    )

    @Test
    fun `the sweep leaves an import a line is waiting to cut from, and one a train is`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.IMPORT))
        db.sourceVideoDao().upsert(source("source-2", SourceOrigin.IMPORT).copy(sha256 = "c".repeat(64)))
        lineOn("source-1")
        trainOn("source-2")

        assertEquals(0, scrapbook.removeDeadSources { true })

        assertNotNull(db.sourceVideoDao().byId("source-1"), "the line has not made its first cut yet")
        assertNotNull(db.sourceVideoDao().byId("source-2"), "nor has the train")
    }

    @Test
    fun `the sweep leaves a roll whose file is gone while a line names it`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.ROLL))
        lineOn("source-1")

        assertEquals(0, scrapbook.removeDeadSources { false })

        assertNotNull(db.sourceVideoDao().byId("source-1"))
    }

    @Test
    fun `removing a roll is refused while a line or train waits to cut from it`() = runTest {
        db.sourceVideoDao().upsert(source("source-1", SourceOrigin.ROLL))
        db.sourceVideoDao().upsert(source("source-2", SourceOrigin.ROLL).copy(sha256 = "c".repeat(64)))
        lineOn("source-1")
        trainOn("source-2")

        assertEquals(false, scrapbook.removeRoll("source-1"))
        assertEquals(false, scrapbook.removeRoll("source-2"))

        assertNotNull(db.sourceVideoDao().byId("source-1"))
        assertNotNull(db.sourceVideoDao().byId("source-2"))
    }

    @Test
    fun `deleting the last clip cut from an import keeps the row a line still names`() = runTest {
        seed()
        lineOn("source-1")

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sourceVideoDao().byId("source-1"), "the line could no longer be finished or shared")
    }

    @Test
    fun `deleting the last clip cut from an import keeps the row a train still names`() = runTest {
        seed()
        trainOn("source-1")

        scrapbook.deleteClaim("claim-1")

        assertNotNull(db.sourceVideoDao().byId("source-1"))
    }

    // ---- a game of SKATE by post (§19) ------------------------------------

    @Test
    fun `deleting the clip of a move that never went out takes the move with it`() = runTest {
        seed()
        seedGame(claimPublishedAt = null)

        scrapbook.deleteClaim("claim-1")

        assertEquals(
            0,
            db.gameMoveDao().forGame("game-1").size,
            "the delete cancels the job that would have sent it, so a row left here is a move nobody gets",
        )
    }

    @Test
    fun `deleting the clip of a move that was delivered leaves the move standing`() = runTest {
        seed()
        seedGame(claimPublishedAt = 1_700_000_002)

        scrapbook.deleteClaim("claim-1")

        assertEquals(
            1,
            db.gameMoveDao().forGame("game-1").size,
            "the opponent has it and has answered against it; both phones must read the same game",
        )
    }

    private suspend fun seedGame(claimPublishedAt: Long?) {
        db.claimDao().upsert(claim("claim-1").copy(publishedAt = claimPublishedAt).toEntity())
        db.gameDao().upsert(
            GameEntity(
                id = "game-1",
                challengerPubkey = "a".repeat(64),
                opponentPubkey = "b".repeat(64),
                sport = "skate",
                letters = "SKATE",
                tries = 1,
                mode = "any",
                createdAt = 1_700_000_000,
                receivedAt = 1_700_000_000,
                mine = true,
            ),
        )
        db.gameMoveDao().upsert(
            GameMoveEntity(
                gameId = "game-1",
                claimAddress = "30580:${"a".repeat(64)}:claim-1",
                moveIndex = 0,
                riderPubkey = "a".repeat(64),
                role = "set",
                mode = "collection",
                sport = "skate",
                trickId = "ollie",
                contextId = "flat",
                modifierIds = "",
                label = "Ollie",
                outcome = "landed",
                capturedAt = 1_700_000_000,
                createdAt = 1_700_000_001,
                claimId = "claim-1",
            ),
        )
    }

    // ---- §25m: a whole-take clip is also the take on the rolls shelf -------

    @Test
    fun `deleting the claim gives a whole-take clip back to the rolls shelf`() = runTest {
        val root = Files.createTempDirectory("skative-reclaim").toFile()
        try {
            val clipFile = File(root, "clips/clip-1.mp4").apply {
                parentFile?.mkdirs()
                writeText("the whole run")
            }
            val takes = File(root, "takes")
            db.sourceVideoDao().upsert(
                source("source-1", SourceOrigin.ROLL).copy(contentUri = clipFile.toURI().toString()),
            )
            db.clipDao().upsert(clip("clip-1").copy(filePath = clipFile.absolutePath))
            db.sessionDao().upsert(
                SessionEntity(id = "session-1", date = "2026-09-07", spotId = null, spotName = null, createdAt = 1),
            )
            db.claimDao().upsert(claim("claim-1").toEntity())
            var deleted = 0

            reclaiming(takes) { deleted++ }.deleteClaim("claim-1")

            val take = File(takes, "source-1.mp4")
            assertEquals("the whole run", take.readText(), "the rider's take is not the claim's to delete")
            assertEquals(false, clipFile.exists())
            assertEquals(take.toURI().toString(), db.sourceVideoDao().byId("source-1")?.contentUri)
            // The thumbnail and the sticker are still the clip's, and still go.
            assertEquals(1, deleted)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a clip trimmed out of a take is deleted like any other clip`() = runTest {
        val root = Files.createTempDirectory("skative-reclaim-trimmed").toFile()
        try {
            val clipFile = File(root, "clips/clip-1.mp4").apply {
                parentFile?.mkdirs()
                writeText("three seconds")
            }
            val takes = File(root, "takes")
            // The row points at the take it was cut from, not at the clip.
            db.sourceVideoDao().upsert(
                source("source-1", SourceOrigin.ROLL).copy(contentUri = File(takes, "source-1.mp4").toURI().toString()),
            )
            db.clipDao().upsert(clip("clip-1").copy(filePath = clipFile.absolutePath))
            db.sessionDao().upsert(
                SessionEntity(id = "session-1", date = "2026-09-07", spotId = null, spotName = null, createdAt = 1),
            )
            db.claimDao().upsert(claim("claim-1").toEntity())

            var deleted = 0
            reclaiming(takes) { deleted++ }.deleteClaim("claim-1")

            // Nothing was reclaimed: the clip went the ordinary way, and the
            // take it was cut from is untouched wherever it is.
            assertEquals(1, deleted)
            assertEquals(false, clipFile.exists())
            assertEquals(false, File(takes, "source-1.mp4").exists())
            assertEquals(
                File(takes, "source-1.mp4").toURI().toString(),
                db.sourceVideoDao().byId("source-1")?.contentUri,
                "the row still points where it always did",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a swept take's row forgets its file, unless the rider kept it in their gallery`() = runTest {
        val root = Files.createTempDirectory("skative-cleared").toFile()
        try {
            val take = File(root, "takes/source-1.mp4")
            db.sourceVideoDao().upsert(
                source("source-1", SourceOrigin.ROLL).copy(contentUri = take.toURI().toString()),
            )

            scrapbook.clearSourceFile("source-1", take)
            assertNull(db.sourceVideoDao().byId("source-1")?.contentUri, "the tile would never open")

            // The other way round: the take was copied to the gallery first,
            // and the leftovers in `takes` being swept says nothing about it.
            db.sourceVideoDao().upsert(
                source("source-2", SourceOrigin.ROLL).copy(contentUri = "content://media/external/video/media/7"),
            )
            scrapbook.clearSourceFile("source-2", File(root, "takes/source-2.mp4"))
            assertEquals(
                "content://media/external/video/media/7",
                db.sourceVideoDao().byId("source-2")?.contentUri,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    /** A repository wired the way the container wires it (§25m). */
    private fun reclaiming(takes: File, onDelete: () -> Unit) = ScrapbookRepository(
        db = db,
        deleteClipFiles = { clip ->
            onDelete()
            File(clip.filePath).delete()
        },
        takeFileFor = { sourceId -> File(takes, "$sourceId.mp4") },
    )

    // ---- fixtures ---------------------------------------------------------

    private suspend fun seed(origin: String = SourceOrigin.IMPORT) {
        db.sourceVideoDao().upsert(source("source-1", origin))
        db.clipDao().upsert(clip("clip-1"))
        db.sessionDao().upsert(
            SessionEntity(id = "session-1", date = "2026-09-07", spotId = null, spotName = null, createdAt = 1),
        )
        db.claimDao().upsert(claim("claim-1").toEntity())
    }

    private fun source(id: String, origin: String) = SourceVideoEntity(
        id = id,
        sha256 = "a".repeat(64),
        capturedAt = 1_700_000_000,
        durationMs = 12_000,
        width = 1080,
        height = 1920,
        deviceMake = null,
        deviceModel = null,
        contentUri = "content://media/external/video/media/1",
        origin = origin,
    )

    private fun clip(id: String) = ClipEntity(
        id = id,
        sourceVideoId = "source-1",
        trimStartMs = 0,
        trimEndMs = 4_000,
        filePath = "/clips/$id.mp4",
        thumbnailPath = "/clips/$id.jpg",
        stickerFrameMs = 0,
        stickerCropX = 0f,
        stickerCropY = 0f,
        stickerCropSize = 1f,
        sha256 = "b".repeat(64),
        createdAt = 1,
    )

    private fun claim(id: String, clipId: String = "clip-1") = Claim(
        id = id,
        sport = Sport.fromId("skate"),
        trickId = "ollie",
        contextId = "flat",
        modifierIds = emptyList(),
        label = "Ollie",
        clipId = clipId,
        sessionId = "session-1",
        performedAt = 1_700_000_000,
        claimedAt = 1_700_000_001,
        publishedAt = null,
        visibility = Visibility.PRIVATE,
        outcome = Outcome.LANDED,
        caption = "",
    )

    private fun offer(state: String, claimId: String?) = ClipOfferEntity(
        id = "offer-1",
        filmerPubkey = "f".repeat(64),
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "",
        label = "Ollie",
        performed = "2026-09-07",
        spotId = null,
        trainId = "train-1",
        startMs = 0,
        endMs = 4_000,
        blobHash = "c".repeat(64),
        blobUrl = "https://blossom.example/c",
        imageUrl = null,
        contentKeyHex = "d".repeat(64),
        chunkSize = null,
        caption = "",
        state = state,
        createdAt = 1_700_000_000,
        receivedAt = 1_700_000_001,
        claimId = claimId,
    )
}
