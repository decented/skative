package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.db.RoomTest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which session a clip lands in when something else made the session first
 * (decisions-v0.2 §3, §15).
 *
 * Two call sites mint a session before a single claim exists: a train, filed
 * before any of its segments has been cut, and marking a friend present at an
 * in-person scan. `SessionDao.captureTimes` reads times out of `claims`, so a
 * window like that had none, matched nothing, and the afternoon's first clip
 * started a *second* session -- leaving the train pointing at one session and
 * its clips sitting in another, and the friend attached to the empty one.
 */
class ScrapbookSessionsTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)

    /** Wednesday afternoon, in whatever zone this machine is in. */
    private val afternoon = 1_757_000_000_000L

    private suspend fun saveClip(id: String, performedAt: Long, sessionId: String? = null): String =
        scrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(
                    id = "source-$id",
                    sha256 = id.padEnd(64, 'a'),
                    capturedAt = performedAt,
                    durationMs = 4_000,
                    width = 1080,
                    height = 1920,
                ),
                clip = Clip(
                    id = id,
                    sourceVideoId = "source-$id",
                    trimStartMs = 0,
                    trimEndMs = 4_000,
                    filePath = "/dev/null/$id.mp4",
                    thumbnailPath = "/dev/null/$id.jpg",
                    stickerFrameMs = 2_000,
                    stickerCropX = 0.2f,
                    stickerCropY = 0.2f,
                    stickerCropSize = 0.6f,
                    sha256 = id.padEnd(64, 'b'),
                    createdAt = performedAt,
                ),
                sport = Sport.SKATE,
                trickId = "kickflip",
                contextId = "flat",
                modifierIds = emptyList(),
                label = "Kickflip",
                outcome = Outcome.LANDED,
                performedAt = performedAt,
                sessionId = sessionId,
            ),
            now = performedAt,
        )

    @Test
    fun `a train's segments land in the session the train was filed under`() = runTest {
        // A train cut from footage filmed a week before it was tagged: the
        // session is filed under the day of the footage, and made today.
        val trainSession = scrapbook.sessionFor(
            performedAt = afternoon,
            spotName = "Flo",
            spotId = null,
            now = afternoon + 7 * 24 * 60 * 60 * 1000L,
        )

        val claimId = saveClip("clip-1", afternoon, sessionId = trainSession)

        assertEquals(trainSession, db.claimDao().byId(claimId)?.claim?.sessionId)
        assertEquals(1, db.sessionDao().all().size, "one afternoon is one session")
    }

    @Test
    fun `a session made before any clip existed is joined by the clips filmed around it`() = runTest {
        // The friend-marked-present case: a session minted at the park, with
        // nothing in it yet, then the first clip of the day.
        val scanned = scrapbook.sessionFor(
            performedAt = afternoon,
            spotName = null,
            spotId = null,
            now = afternoon,
        )

        val claimId = saveClip("clip-1", afternoon + 60 * 60 * 1000L)

        assertEquals(scanned, db.claimDao().byId(claimId)?.claim?.sessionId)
        assertEquals(1, db.sessionDao().all().size)
    }

    @Test
    fun `a sessionId naming a session that is not there falls back to the ordinary rule`() = runTest {
        val claimId = saveClip("clip-1", afternoon, sessionId = "no-such-session")

        val sessionId = db.claimDao().byId(claimId)?.claim?.sessionId
        assertEquals(1, db.sessionDao().all().size)
        assertEquals(db.sessionDao().all().single().id, sessionId, "a claim must never name a session that is gone")
    }
}
