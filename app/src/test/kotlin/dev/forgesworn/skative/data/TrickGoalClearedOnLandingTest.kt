package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.db.RoomTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Working on this" is cleared by landing the trick, not only hidden from
 * the Bag's row (§35 session 3, review).
 *
 * [BagViewModel] already stopped *showing* a goal once the trick had a claim
 * of its own -- but the underlying [dev.forgesworn.skative.data.db.TrickGoalEntity]
 * row survived: the trick page's toggle stayed stuck on, and deleting the
 * landed claim afterwards brought the "working on" row back from nowhere.
 * This is the fix, at the one layer both screens read from.
 */
class TrickGoalClearedOnLandingTest : RoomTest() {

    private val scrapbook: ScrapbookRepository get() = ScrapbookRepository(db)
    private val performedAt = 1_757_000_000_000L

    private suspend fun saveClip(id: String, outcome: Outcome, trickId: String = "kickflip"): String =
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
                trickId = trickId,
                contextId = "flat",
                modifierIds = emptyList(),
                label = "Kickflip",
                outcome = outcome,
                performedAt = performedAt,
            ),
            now = performedAt,
        )

    @Test
    fun `filing a landed claim clears the goal it matches`() = runTest {
        scrapbook.setGoal(Sport.SKATE, "kickflip", "flat")

        saveClip("clip-1", Outcome.LANDED)

        assertTrue(scrapbook.observeGoals(Sport.SKATE).first().isEmpty(), "the mark should be gone, not just hidden")
    }

    @Test
    fun `a bail or a fail leaves the goal exactly as it was`() = runTest {
        scrapbook.setGoal(Sport.SKATE, "kickflip", "flat")

        saveClip("clip-1", Outcome.BAIL)

        assertEquals(1, scrapbook.observeGoals(Sport.SKATE).first().size, "an attempt is not a landing")
    }

    @Test
    fun `a goal on a different trick or context is untouched`() = runTest {
        scrapbook.setGoal(Sport.SKATE, "heelflip", "flat")

        saveClip("clip-1", Outcome.LANDED, trickId = "kickflip")

        assertEquals(1, scrapbook.observeGoals(Sport.SKATE).first().size)
    }

    @Test
    fun `re-tagging a bail as landed clears the goal exactly as landing it fresh does`() = runTest {
        scrapbook.setGoal(Sport.SKATE, "kickflip", "flat")
        val claimId = saveClip("clip-1", Outcome.BAIL)
        assertEquals(1, scrapbook.observeGoals(Sport.SKATE).first().size, "still working on it after the bail")

        val bailed = scrapbook.claim(claimId)!!.claim
        scrapbook.updateClaim(bailed.copy(outcome = Outcome.LANDED))

        assertTrue(
            scrapbook.observeGoals(Sport.SKATE).first().isEmpty(),
            "\"Mark as landed\" clears the mark the same way a fresh landed clip does",
        )
    }
}
