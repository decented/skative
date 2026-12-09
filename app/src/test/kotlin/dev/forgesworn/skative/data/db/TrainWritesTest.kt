package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.TrainsRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A train is only ever written *at*, never rewritten (decisions-v0.2 §15).
 *
 * `train_segments` cascades on its train, and the whole review finding is one
 * sentence: an `@Insert(REPLACE)` of a row that already exists is a DELETE and
 * an INSERT, so every REPLACE of a train silently emptied it. Publishing a
 * train destroyed the record of who was in it; writing the whole-run clip id
 * mid-save destroyed the segments the rest of the save was about to fill in.
 *
 * The segments are what these tests count, because the segments are what was
 * being lost.
 */
class TrainWritesTest : RoomTest() {

    private val trainId = "train-1"

    private fun train(): Train = Train(
        id = trainId,
        sourceVideoId = "source-1",
        sport = Sport.fromId("skate"),
        spotId = "osm:way:1",
        contextId = "ledge",
        sessionId = "session-1",
        createdAt = 1_700_000_000,
    )

    private fun segments(): List<TrainSegment> = listOf(
        TrainSegment(id = "seg-1", trainId = trainId, startMs = 0, endMs = 3_000, trickId = "kickflip", contextId = "ledge"),
        TrainSegment(
            id = "seg-2",
            trainId = trainId,
            startMs = 3_000,
            endMs = 6_000,
            riderPubkey = "b".repeat(64),
            trickId = "ollie",
            contextId = "ledge",
        ),
    )

    private fun source(id: String = "source-1") = SourceVideo(
        id = id, sha256 = "a".repeat(64), durationMs = 12_000, width = 1080, height = 1920,
    )

    private suspend fun saved(): TrainsRepository =
        TrainsRepository(db).also { it.save(train(), segments(), source()) }

    @Test
    fun `a train has its source row the moment it is saved, before any cut`() = runTest {
        saved()

        assertNotNull(db.sourceVideoDao().byId("source-1"))
        assertEquals("source-1", db.trainDao().byId(trainId)?.train?.sourceVideoId)
    }

    @Test
    fun `a video imported before is reused, and the train names that row, not the fresh id`() = runTest {
        db.sourceVideoDao().upsert(source("older").toEntity())

        val resolved = TrainsRepository(db).save(train(), segments(), source())

        assertEquals("older", resolved.id)
        assertEquals("older", db.trainDao().byId(trainId)?.train?.sourceVideoId)
        assertEquals(1, db.sourceVideoDao().all().size, "no second row for the same video")
    }

    @Test
    fun `a train that has cut nothing yet survives the launch sweep`() = runTest {
        saved()
        db.sessionDao().upsert(SessionEntity(id = "session-1", date = "2026-09-07", spotId = null, spotName = null, createdAt = 1))

        assertEquals(0, ScrapbookRepository(db).removeDeadSources { true })

        assertNotNull(db.sourceVideoDao().byId("source-1"))
    }

    @Test
    fun `writing the whole-run clip id keeps the segments the save is about to fill in`() = runTest {
        val trains = saved()

        trains.updateTrain(train().copy(clipId = "clip-train"))

        assertEquals(2, db.trainSegmentDao().forTrain(trainId).size, "the segments are the train")
        assertEquals("clip-train", db.trainDao().byId(trainId)?.train?.clipId)
    }

    @Test
    fun `publishing a train keeps the record of who was in it`() = runTest {
        saved()

        db.trainDao().setPublication(
            id = trainId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            videoEventId = "e".repeat(64),
            videoKind = 22,
        )

        assertEquals(2, db.trainSegmentDao().forTrain(trainId).size)
        val row = db.trainDao().byId(trainId)?.train
        assertEquals("PUBLIC", row?.visibility)
        assertEquals(1_700_000_500, row?.publishedAt)
        assertEquals("e".repeat(64), row?.videoEventId)
        assertEquals(22, row?.videoKind)
    }

    @Test
    fun `naming the clip a train was cut into keeps its segments`() = runTest {
        saved()

        db.trainDao().setClipId(trainId, "clip-train")

        assertEquals(2, db.trainSegmentDao().forTrain(trainId).size)
        assertEquals("clip-train", db.trainDao().byId(trainId)?.train?.clipId)
    }

    /**
     * The finding itself, spelled as SQL.
     *
     * Without this the three tests above pass whether or not foreign keys are
     * enforced, and a green suite would mean nothing. This is the failure they
     * are protecting against, reproduced deliberately.
     */
    @Test
    fun `a REPLACE of a train really does empty it`() = runTest {
        saved()

        db.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO trains
                (id, sourceVideoId, sport, spotId, contextId, sessionId, createdAt, clipId, visibility, brandIds)
            VALUES ('$trainId', 'source-1', 'skate', NULL, 'ledge', 'session-1', 1, 'clip-train', 'PRIVATE', '')
            """.trimIndent(),
        )

        assertEquals(0, db.trainSegmentDao().forTrain(trainId).size, "the cascade is why nothing here may REPLACE")
    }

    /**
     * The reusable Friends blob, and the two things a write of it must not do:
     * take the segments with it, or lose the tier and the video handle that
     * live one UPDATE over.
     */
    @Test
    fun `recording a train's encrypted blob keeps the run and everything else on the row`() = runTest {
        saved()
        db.trainDao().setPublication(
            id = trainId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            videoEventId = "e".repeat(64),
            videoKind = 22,
        )

        db.trainDao().setBlob(
            id = trainId,
            blobUrl = "https://blossom.example/${"b".repeat(64)}.mp4",
            blobHash = "b".repeat(64),
            contentKeyHex = "k".repeat(64),
            stickerUrl = "https://blossom.example/${"c".repeat(64)}.jpg",
            stickerHash = "c".repeat(64),
            publishedClipSha256 = "d".repeat(64),
        )

        assertEquals(2, db.trainSegmentDao().forTrain(trainId).size, "the segments are the train")
        val row = db.trainDao().byId(trainId)?.train!!
        assertEquals("k".repeat(64), row.contentKeyHex, "the key a retry reuses rather than re-drawing")
        assertEquals("b".repeat(64), row.blobHash)
        assertEquals("d".repeat(64), row.publishedClipSha256, "what makes 'unchanged' answerable")
        assertEquals("e".repeat(64), row.videoEventId, "the publication columns are somebody else's UPDATE")
        assertEquals("PUBLIC", row.visibility)
    }

    @Test
    fun `a train the rider never published keeps its columns null`() = runTest {
        saved()

        val row = db.trainDao().byId(trainId)?.train
        assertEquals("PRIVATE", row?.visibility)
        assertNull(row?.publishedAt)
        assertNull(row?.videoEventId)
    }
}
