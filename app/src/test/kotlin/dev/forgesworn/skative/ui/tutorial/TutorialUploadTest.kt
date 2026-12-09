package dev.forgesworn.skative.ui.tutorial

import dev.forgesworn.skative.R
import dev.forgesworn.skative.net.BlossomRefused
import dev.forgesworn.skative.protocol.TutorialVideo
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.OutboxJobType
import dev.forgesworn.skative.social.OutboxState
import dev.forgesworn.skative.social.SaveUploadResult
import dev.forgesworn.skative.ui.trick.TutorialUploads
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The upload flow's pure parts: the 3 minute cap, the save's result as a line, the outbox line, the row copy. */
class TutorialUploadTest {

    private val cap = TutorialUploads.MAX_LENGTH_MS

    @Test
    fun `the cap is the wire's three minutes`() {
        assertEquals(TutorialVideo.MAX_SECONDS * 1000L, cap)
    }

    @Test
    fun `a long source opens on its first three minutes with the notice`() {
        val cut = TutorialTrim.opening(10 * 60_000L)
        assertEquals(0L, cut.startMs)
        assertEquals(cap, cut.endMs)
        assertTrue(cut.capped)
        assertFalse(TutorialTrim.opening(90_000L).capped)
        assertEquals(90_000L, TutorialTrim.opening(90_000L).endMs)
    }

    @Test
    fun `dragging the end past the cap stops it there, the start stays`() {
        val cut = TutorialTrim.Cut(10_000L, 100_000L, capped = false)
        val moved = TutorialTrim.moved(cut, 10_000L, 300_000L, sourceDurationMs = 600_000L)
        assertEquals(10_000L, moved.startMs)
        assertEquals(10_000L + cap, moved.endMs)
        assertTrue(moved.capped)
    }

    @Test
    fun `dragging the start back past the cap stops it there, the end stays`() {
        val cut = TutorialTrim.Cut(200_000L, 300_000L, capped = false)
        val moved = TutorialTrim.moved(cut, 0L, 300_000L, sourceDurationMs = 600_000L)
        assertEquals(300_000L, moved.endMs)
        assertEquals(300_000L - cap, moved.startMs)
        assertTrue(moved.capped)
    }

    @Test
    fun `a move inside the cap clears the notice and keeps the shared floor`() {
        val cut = TutorialTrim.Cut(0L, cap, capped = true)
        val moved = TutorialTrim.moved(cut, 0L, 60_000L, sourceDurationMs = 600_000L)
        assertEquals(60_000L, moved.endMs)
        assertFalse(moved.capped)
        // The floor is the shared bar's: the end stops half a second after the start.
        assertEquals(500L, TutorialTrim.moved(moved, 0L, 100L, sourceDurationMs = 600_000L).lengthMs)
    }

    @Test
    fun `each save result maps to its line`() {
        assertEquals("t1", assertIs<TutorialUploads.SaveOutcome.Saved>(TutorialUploads.outcome(SaveUploadResult.Saved("t1"))).id)
        fun problem(result: SaveUploadResult) = assertIs<TutorialUploads.SaveOutcome.Refused>(TutorialUploads.outcome(result)).problem

        assertEquals(R.string.tutorial_trim_cap, problem(SaveUploadResult.TooLong).message)
        assertEquals(R.string.tutorial_upload_too_big, problem(SaveUploadResult.TooBig).message)
        assertEquals(R.string.share_failed, problem(SaveUploadResult.Failed("boom")).message)
        assertEquals(R.string.share_failed, problem(SaveUploadResult.Failed(null)).message)
    }

    @Test
    fun `rows read m colon ss`() {
        assertEquals("0:05", TutorialUploads.duration(5_000))
        assertEquals("1:05", TutorialUploads.duration(65_000))
        assertEquals("3:00", TutorialUploads.duration(cap))
    }

    @Test
    fun `worked for names two friends and counts from three`() {
        assertNull(TutorialUploads.workedFor(emptyList()))
        assertEquals("Worked for Sam", TutorialUploads.workedFor(listOf("Sam")))
        assertEquals("Worked for Sam, Alex", TutorialUploads.workedFor(listOf("Sam", "Alex")))
        assertEquals("Worked for 3 friends", TutorialUploads.workedFor(listOf("Sam", "Alex", "Bo")))
    }

    private fun job(state: OutboxState, attempts: Int = 0, error: String? = null, progress: Int = 0) = OutboxJob(
        id = "j", type = OutboxJobType.PUBLISH_TUTORIAL_VIDEO, claimId = "t", payload = "{}", state = state,
        attempts = attempts, lastError = error, progress = progress, createdAt = 0, updatedAt = 0,
    )

    /** The delete of a blob the share gave up on, which shares the tutorial's claim id. */
    private fun deleteJob(state: OutboxState, attempts: Int = 0) = OutboxJob(
        id = "d", type = OutboxJobType.PUBLISH_TUTORIAL_VIDEO, claimId = "t",
        payload = """{"rowId":"t","deleteOnly":"true","blobHash":"aa","server":"https://old.example"}""", state = state,
        attempts = attempts, lastError = "Unable to resolve host old.example", progress = 0, createdAt = 0, updatedAt = 0,
    )

    @Test
    fun `the delete of an old copy is not the share's line`() {
        assertEquals(TutorialJobLine.Idle, TutorialJobLine.of(listOf(deleteJob(OutboxState.FAILED, attempts = 5))))
        assertEquals(TutorialJobLine.Idle, TutorialJobLine.of(listOf(deleteJob(OutboxState.PENDING, attempts = 2))))
        assertEquals(
            TutorialJobLine.Publishing,
            TutorialJobLine.of(listOf(deleteJob(OutboxState.FAILED, attempts = 5), job(OutboxState.RUNNING))),
        )
        assertEquals(
            TutorialJobLine.Failed("offline", tooBig = false, jobId = "j"),
            TutorialJobLine.of(listOf(deleteJob(OutboxState.FAILED, attempts = 5), job(OutboxState.FAILED, attempts = 5, error = "offline"))),
        )
    }

    @Test
    fun `only a 413 reads as too big, by the code the refusal left`() {
        val tooBig = BlossomRefused(413, "https://b.example", "Payload Too Large").message
        assertTrue(TutorialJobLine.tooBig(tooBig))
        for (code in listOf(401, 403, 429, 503)) {
            assertFalse(TutorialJobLine.tooBig(BlossomRefused(code, "https://b.example", "no").message), "$code")
        }
        assertFalse(TutorialJobLine.tooBig("Unable to resolve host b.example"))
        assertFalse(TutorialJobLine.tooBig(null))
        assertEquals(
            TutorialJobLine.Failed("x", tooBig = false, jobId = "j"),
            TutorialJobLine.of(listOf(job(OutboxState.FAILED, attempts = 5, error = "x"))),
        )
        val unauthorised = BlossomRefused(401, "https://b.example", "Unauthorized").message!!
        assertEquals(
            TutorialJobLine.Failed(unauthorised, tooBig = false, jobId = "j"),
            TutorialJobLine.of(listOf(job(OutboxState.FAILED, attempts = 5, error = unauthorised))),
            "a refusal that is not 413 gets the generic line",
        )
    }

    @Test
    fun `the outbox line follows the job`() {
        assertEquals(TutorialJobLine.Idle, TutorialJobLine.of(emptyList()))
        assertEquals(TutorialJobLine.Uploading(40), TutorialJobLine.of(listOf(job(OutboxState.RUNNING, progress = 40))))
        assertEquals(TutorialJobLine.Publishing, TutorialJobLine.of(listOf(job(OutboxState.RUNNING))))
        assertEquals(TutorialJobLine.Queued, TutorialJobLine.of(listOf(job(OutboxState.PENDING))))
        val refusal = BlossomRefused(413, "https://b.example", "x").message!!
        assertEquals(
            TutorialJobLine.Retrying(refusal, tooBig = true),
            TutorialJobLine.of(listOf(job(OutboxState.PENDING, attempts = 1, error = refusal))),
        )
        assertEquals(
            TutorialJobLine.Failed("offline", tooBig = false, jobId = "j"),
            TutorialJobLine.of(listOf(job(OutboxState.FAILED, attempts = 5, error = "offline"))),
        )
    }
}
