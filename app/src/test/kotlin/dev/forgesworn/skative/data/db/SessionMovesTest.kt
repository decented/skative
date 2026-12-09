package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Moving a clip into another session (decisions-v0.2 §3).
 *
 * A real database rather than a fake, because the two things worth checking
 * are both properties of SQLite: that the claim moves by a targeted UPDATE
 * and so keeps the publication columns and the vouches that hang off it, and
 * that the session it leaves is dropped only when nothing at all still points
 * at it.
 */
class SessionMovesTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)

    /** An afternoon in September, which SessionGrouper dates 2025-09-04. */
    private val filmedAt = 1_757_000_000_000L

    @Test
    fun `a claim moved into another session says so`() = runTest {
        seed()

        val landed = scrapbook.moveClaimToSession("claim-1", "session-2")

        assertEquals("session-2", landed)
        assertEquals("session-2", db.claimDao().byId("claim-1")?.claim?.sessionId)
    }

    @Test
    fun `the session a claim was the last thing in goes with it`() = runTest {
        seed()

        scrapbook.moveClaimToSession("claim-1", "session-2")

        assertNull(db.sessionDao().byId("session-1"), "an emptied session is a heading nothing will ever fill")
    }

    @Test
    fun `a session with another claim still in it stays`() = runTest {
        seed()
        db.clipDao().upsert(clip("clip-2"))
        db.claimDao().upsert(claim("claim-2", clipId = "clip-2").toEntity())

        scrapbook.moveClaimToSession("claim-1", "session-2")

        assertNotNull(db.sessionDao().byId("session-1"))
        assertEquals("session-1", db.claimDao().byId("claim-2")?.claim?.sessionId, "the other claim did not move")
    }

    @Test
    fun `a session a train still groups by is not swept away`() = runTest {
        // §15: a train groups by session too, so "no claims left" is not the
        // same fact as "nothing left".
        seed()
        db.trainDao().insert(train("train-1", sessionId = "session-1"))

        scrapbook.moveClaimToSession("claim-1", "session-2")

        assertNotNull(db.sessionDao().byId("session-1"), "the train view would lose its heading")
    }

    @Test
    fun `moving a claim keeps what is hanging off its row`() = runTest {
        // The reason this is an UPDATE and not an upsert: REPLACE deletes the
        // row first, and the publication columns and the outbox job that names
        // the claim have nothing to do with which evening it was filmed on.
        seed()
        db.claimPublicationDao().setPublication(
            id = "claim-1",
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            eventJson = null,
            eventId = "e".repeat(64),
            blobSha256 = null,
            blobUrl = "https://blossom.example/clip",
            stickerUrl = null,
        )

        scrapbook.moveClaimToSession("claim-1", "session-2")

        assertEquals("session-2", db.claimDao().byId("claim-1")?.claim?.sessionId)
        val publication = assertNotNull(db.claimPublicationDao().byId("claim-1"))
        assertEquals("e".repeat(64), publication.nostrEventId, "a REPLACE would have blanked the publication")
        assertEquals(1_700_000_500, publication.publishedAt)
    }

    @Test
    fun `starting a new session takes the claim out of a busy one`() = runTest {
        seed()
        db.clipDao().upsert(clip("clip-2"))
        db.claimDao().upsert(claim("claim-2", clipId = "clip-2").toEntity())

        val landed = assertNotNull(scrapbook.moveClaimToSession("claim-1", targetSessionId = null))

        assertTrue(landed != "session-1" && landed != "session-2", "a session of its own means a new one")
        val session = assertNotNull(db.sessionDao().byId(landed))
        assertEquals("2025-09-04", session.date, "dated from when the clip was filmed")
        assertEquals("Manchester", session.spotName, "the spot came with it")
        assertNotNull(db.sessionDao().byId("session-1"), "claim-2 is still in the old one")
    }

    @Test
    fun `a claim already alone in its session is left exactly where it is`() = runTest {
        seed()

        val landed = scrapbook.moveClaimToSession("claim-1", targetSessionId = null)

        assertEquals("session-1", landed, "a new id for no change would be churn")
        assertNotNull(db.sessionDao().byId("session-1"))
    }

    @Test
    fun `a session that has gone since the sheet was drawn moves nothing`() = runTest {
        seed()

        assertNull(scrapbook.moveClaimToSession("claim-1", "session-that-never-was"))

        assertEquals("session-1", db.claimDao().byId("claim-1")?.claim?.sessionId)
    }

    @Test
    fun `a claim that is not there moves nothing`() = runTest {
        seed()
        assertNull(scrapbook.moveClaimToSession("claim-nowhere", "session-2"))
    }

    @Test
    fun `the sessions offered are the ones within a day either side`() = runTest {
        seed()
        db.sessionDao().upsert(session("session-3", date = "2025-09-03"))
        db.sessionDao().upsert(session("session-4", date = "2025-09-05"))
        db.sessionDao().upsert(session("session-far", date = "2025-09-01"))

        val offered = scrapbook.sessionsAround(filmedAt).map { it.id }.toSet()

        // A session that starts at ten at night ends on tomorrow's date, which
        // is why a day either side and not the same date only.
        assertEquals(setOf("session-1", "session-2", "session-3", "session-4"), offered)
    }

    // ---- fixtures ---------------------------------------------------------

    private suspend fun seed() {
        db.sourceVideoDao().upsert(source())
        db.clipDao().upsert(clip("clip-1"))
        db.sessionDao().upsert(session("session-1", date = "2025-09-04", spotName = "Manchester"))
        db.sessionDao().upsert(session("session-2", date = "2025-09-04", spotName = "Stockport"))
        db.claimDao().upsert(claim("claim-1").toEntity())
    }

    private fun session(id: String, date: String, spotName: String? = null) = SessionEntity(
        id = id,
        date = date,
        spotId = null,
        spotName = spotName,
        createdAt = 1,
    )

    private fun source() = SourceVideoEntity(
        id = "source-1",
        sha256 = "a".repeat(64),
        capturedAt = filmedAt,
        durationMs = 12_000,
        width = 1080,
        height = 1920,
        deviceMake = null,
        deviceModel = null,
        contentUri = "content://media/external/video/media/1",
        origin = SourceOrigin.IMPORT,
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
        sport = Sport.SKATE,
        trickId = "ollie",
        contextId = "flat",
        modifierIds = emptyList(),
        label = "Ollie",
        clipId = clipId,
        sessionId = "session-1",
        performedAt = filmedAt,
        claimedAt = filmedAt + 1_000,
        publishedAt = null,
        visibility = Visibility.PRIVATE,
        outcome = Outcome.LANDED,
        caption = "",
    )

    private fun train(id: String, sessionId: String) = TrainEntity(
        id = id,
        sourceVideoId = "source-1",
        sport = Sport.SKATE.id,
        spotId = null,
        contextId = "flat",
        sessionId = sessionId,
        createdAt = 1,
    )
}
