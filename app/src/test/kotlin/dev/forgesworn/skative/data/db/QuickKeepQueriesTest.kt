package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * To sort's queries (decisions-v0.2 §38b, §38c): a quick keep is waiting
 * while nothing has been cut from it, no train is built from it and its row
 * has not been discarded -- read off the tables, not a flag kept beside them.
 */
class QuickKeepQueriesTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)

    private fun source(id: String, capturedAt: Long) = SourceVideo(
        id = id,
        sha256 = id.padEnd(64, '0'),
        capturedAt = capturedAt,
        durationMs = 15_000,
        width = 1080,
        height = 1920,
        contentUri = "file:///takes/$id.mp4",
        origin = SourceOrigin.ROLL,
    )

    @Test
    fun `quick keeps wait in to sort, newest first, and an ordinary keep never does`() = runTest {
        scrapbook.saveQuickKeep(source("older", 1_000), "roll-1")
        scrapbook.saveQuickKeep(source("newer", 2_000), "roll-1")
        scrapbook.saveSourceVideo(source("tagged-now", 3_000))

        val rows = scrapbook.observeToSort().first()

        assertEquals(listOf("newer", "older"), rows.map { it.source.id })
        assertEquals(listOf("roll-1", "roll-1"), rows.map { it.rollId })
        assertEquals(setOf("newer", "older"), scrapbook.toSortIds())
    }

    @Test
    fun `a take with a clip cut from it is sorted, and knows what it was tagged as`() = runTest {
        scrapbook.saveQuickKeep(source("take-1", 1_000), "roll-1")
        db.clipDao().upsert(clip("clip-1", "take-1"))
        db.sessionDao().upsert(
            SessionEntity(id = "session-1", date = "2026-09-23", spotId = null, spotName = null, createdAt = 1),
        )
        db.claimDao().upsert(claim("claim-1", "clip-1", "kickflip").toEntity())

        assertEquals(emptyList(), scrapbook.observeToSort().first())
        assertEquals(emptySet(), scrapbook.toSortIds())
        assertEquals("kickflip", scrapbook.latestTrickCutFrom("take-1"))
        assertNull(scrapbook.latestTrickCutFrom("never-cut"))
    }

    @Test
    fun `a take a train is built from is sorted`() = runTest {
        scrapbook.saveQuickKeep(source("take-2", 1_000), "roll-1")
        db.trainDao().insert(
            TrainEntity(
                id = "train-1", sourceVideoId = "take-2", sport = "skate", spotId = null,
                contextId = "flat", sessionId = "session-1", createdAt = 2,
            ),
        )

        assertEquals(emptySet(), scrapbook.toSortIds())
    }

    @Test
    fun `byte-identical footage is the row already kept, not a second one`() = runTest {
        val first = scrapbook.saveQuickKeep(source("take-4", 1_000), "roll-1")
        val twin = source("take-5", 2_000).copy(sha256 = first.sha256)

        val recorded = scrapbook.saveQuickKeep(twin, "roll-1")

        assertEquals("take-4", recorded.id)
        assertEquals(listOf("take-4"), scrapbook.observeToSort().first().map { it.source.id })
    }

    @Test
    fun `a discarded take is gone from to sort`() = runTest {
        scrapbook.saveQuickKeep(source("take-3", 1_000), "roll-1")

        scrapbook.removeRoll("take-3")

        assertEquals(emptyList(), scrapbook.observeToSort().first())
    }

    private fun clip(id: String, sourceId: String) = ClipEntity(
        id = id,
        sourceVideoId = sourceId,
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

    private fun claim(id: String, clipId: String, trickId: String) = Claim(
        id = id,
        sport = Sport.fromId("skate"),
        trickId = trickId,
        contextId = "flat",
        modifierIds = emptyList(),
        label = trickId,
        clipId = clipId,
        sessionId = "session-1",
        performedAt = 1_700_000_000,
        claimedAt = 1_700_000_001,
        publishedAt = null,
        visibility = Visibility.PRIVATE,
        outcome = Outcome.LANDED,
        caption = "",
    )
}
