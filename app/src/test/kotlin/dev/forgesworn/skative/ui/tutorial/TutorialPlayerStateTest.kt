package dev.forgesworn.skative.ui.tutorial

import dev.forgesworn.skative.core.UploadedTutorial
import dev.forgesworn.skative.protocol.FlagReason
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.SaveUploadResult
import dev.forgesworn.skative.social.UploadedTutorialItem
import dev.forgesworn.skative.ui.player.PlayerVideo
import dev.forgesworn.skative.ui.trick.TutorialUploads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the tutorial player is allowed to draw, and when (the review's S3). */
class TutorialPlayerStateTest {

    private val me = "a".repeat(64)
    private val friend = "f".repeat(64)

    private fun item(own: Boolean): UploadedTutorialItem {
        val author = if (own) me else friend
        return UploadedTutorialItem(
            id = "t1",
            tutorial = UploadedTutorial(
                TutorialWorked.address(author, "t1"), "Ollie", if (own) null else friend, 100, 65_000, "skate", "ollie",
            ),
            authorPubkey = author,
            notForU18 = false,
            filePath = if (own) "/own/t1.mp4" else null,
            width = 1080,
            height = 1920,
            workedAt = null,
        )
    }

    /** The filter's [verdict] on the item as it stands. */
    private fun TutorialVideoUiState.judgedAs(verdict: Verdict) =
        copy(judgement = TutorialJudgement(ReportItems.filterItem(item!!), verdict))

    @Test
    fun `a cached tutorial does not play before the verdict is in`() {
        val received = TutorialVideoUiState(loading = false, item = item(own = false), localPath = "/cache/t1.mp4")

        assertFalse(received.judged)
        assertEquals(PlayerVideo.None, received.video)
        assertNull(received.flag)

        val shown = received.judgedAs(Verdict.Show)
        assertTrue(shown.judged)
        assertIs<PlayerVideo.Local>(shown.video)
    }

    @Test
    fun `the rider's own waits for the verdict too, and is plain Show once known`() {
        val own = TutorialVideoUiState(loading = false, item = item(own = true))

        assertFalse(own.judged)
        assertEquals(PlayerVideo.None, own.video)
        assertEquals("/own/t1.mp4", assertIs<PlayerVideo.Local>(own.judgedAs(Verdict.Show).video).path)
        assertNull(own.judgedAs(Verdict.Show).flag)
    }

    @Test
    fun `a verdict on the old version does not play an edited one`() {
        val shown = TutorialVideoUiState(loading = false, item = item(own = false), localPath = "/cache/t1.mp4")
            .judgedAs(Verdict.Show)
        // The friend's edit ticking "Not for under-18s" lands before the filter has judged it again.
        val edited = shown.copy(item = shown.item!!.copy(notForU18 = true))

        assertFalse(edited.judged)
        assertEquals(PlayerVideo.None, edited.video)
        assertTrue(edited.judgedAs(Verdict.Show).judged)
    }

    @Test
    fun `a changed video drops the old copy, not one fetched meanwhile`() {
        assertNull(TutorialPlayerActions.localPathAfter("/cache/old.mp4", "/cache/old.mp4", "h1", "h2", null), "back to the gate")
        assertEquals("/cache/new.mp4", TutorialPlayerActions.localPathAfter("/cache/old.mp4", "/cache/old.mp4", "h1", "h2", "/cache/new.mp4"))
        assertEquals("/cache/new.mp4", TutorialPlayerActions.localPathAfter(null, "/cache/new.mp4", "h2", "h2", null), "a fetch that landed")
    }

    @Test
    fun `a fetch of the old video is not kept`() {
        // The fetch passed its last look on h1, then a share of h2 landed while the cache was asked.
        assertNull(TutorialPlayerActions.localPathAfter(null, "/cache/old.mp4", "h1", "h2", null), "the gate for h2")
        assertFalse(TutorialPlayerActions.keepsFetch("h1", "h2"), "nor set once the item names h2")
        assertTrue(TutorialPlayerActions.keepsFetch("h2", "h2"))
    }

    // ---- S4: the sharer's title -----------------------------------------------------------

    @Test
    fun `a covered tutorial's title is not shown`() {
        assertEquals("Reported clip", TutorialUploads.shownTitle("The abuse itself", covered = true, hidden = "Reported clip"))
        assertEquals("Ollie", TutorialUploads.shownTitle("Ollie", covered = false, hidden = "Reported clip"))
    }

    @Test
    fun `a blur flags the trick page row, which gates its words`() {
        val blur = Verdict.Blur(FlagReason(ReportTier.B, listOf(ReportType.HARASSMENT), true, 1, false))
        val row = TutorialUploads.row(item(own = false), blur, "Fay", null)

        assertIs<Verdict.Blur>(row.flag?.verdict)
        assertNull(TutorialUploads.row(item(own = false), Verdict.Show, "Fay", null).flag)
    }

    // ---- S6: a thrown action is a line, not a crash ---------------------------------------

    @Test
    fun `a save that throws is a failed save`() {
        val refused = assertIs<TutorialUploads.SaveOutcome.Refused>(
            TutorialUploads.outcome(runCatching<SaveUploadResult> { throw IllegalStateException("not logged in") }),
        )
        assertEquals(TutorialUploads.Problem.FAILED, refused.problem)
        assertIs<TutorialUploads.SaveOutcome.Saved>(TutorialUploads.outcome(Result.success(SaveUploadResult.Saved("t1"))))
        assertFailsWith<CancellationException> { TutorialUploads.outcome(Result.failure(CancellationException("scope gone"))) }
    }

    @Test
    fun `an action that throws gives the fallback line, one that works none`() = runBlocking {
        assertEquals("Try again", TutorialPlayerActions.failureLine("Try again") { throw IOException("logged out") })
        assertNull(TutorialPlayerActions.failureLine("Try again") { })
        assertFailsWith<CancellationException> {
            TutorialPlayerActions.failureLine("Try again") { throw CancellationException("scope gone") }
        }
        Unit
    }

    @Test
    fun `a fetch that threw says what the repository said, else the fallback`() {
        val changed = IOException("That tutorial changed while it downloaded. Try again.")
        assertEquals(changed.message, TutorialPlayerActions.fetchLine(changed, "fallback"))
        assertEquals("That tutorial is gone.", TutorialPlayerActions.fetchLine(IOException("That tutorial is gone."), "fallback"))
        assertEquals("fallback", TutorialPlayerActions.fetchLine(IOException(), "fallback"))
        assertEquals("fallback", TutorialPlayerActions.fetchLine(IOException("Software caused connection abort"), "fallback"))
    }

    @Test
    fun `download consent waits for its verdict and cannot download a covered video`() {
        val consent = TutorialDownloadConsent(friend, "t1", "h1")
        val received = TutorialVideoUiState(loading = false, item = item(own = false).copy(blobHash = "h1"))
        assertEquals(TutorialDownloadConsent.Decision.WAIT, consent.decide(received, covered = false, consumed = false))
        val blur = Verdict.Blur(FlagReason(ReportTier.B, listOf(ReportType.HARASSMENT), true, 1, false))
        val covered = received.judgedAs(blur)
        assertEquals(TutorialDownloadConsent.Decision.WAIT, consent.decide(covered, covered = true, consumed = false))
        // Only the permitted Show interaction clears the UI cover; the same explicit consent may then run.
        assertEquals(TutorialDownloadConsent.Decision.DOWNLOAD, consent.decide(covered, covered = false, consumed = false))
    }

    @Test
    fun `download consent is one shot and never applies to another author tutorial or blob`() {
        val consent = TutorialDownloadConsent(friend, "t1", "h1")
        val shown = TutorialVideoUiState(loading = false, item = item(own = false).copy(blobHash = "h1")).judgedAs(Verdict.Show)
        assertEquals(TutorialDownloadConsent.Decision.DOWNLOAD, consent.decide(shown, covered = false, consumed = false))
        // The screen saves consumption before starting, including a failed fetch or restored navigation.
        assertEquals(TutorialDownloadConsent.Decision.CONSUME, consent.decide(shown, covered = false, consumed = true))
        for (changed in listOf(
            shown.copy(item = shown.item!!.copy(blobHash = "h2")),
            shown.copy(item = shown.item!!.copy(id = "another")),
            shown.copy(item = shown.item!!.copy(authorPubkey = me)),
        )) {
            assertEquals(TutorialDownloadConsent.Decision.CONSUME, consent.decide(changed, covered = false, consumed = false))
        }
        assertEquals(TutorialDownloadConsent.Decision.CONSUME, consent.decide(shown.copy(localPath = "/cached/t1.mp4"), false, false))
        assertEquals(TutorialDownloadConsent.Decision.CONSUME, consent.decide(shown.copy(fetchPercent = 5), false, false))
    }

    @Test
    fun `a download tap cannot inherit a changed blob tag or stricter verdict`() {
        val shown = TutorialVideoUiState(loading = false, item = item(own = false).copy(blobHash = "h1")).judgedAs(Verdict.Show)
        val gate = TutorialFetchGate.of(shown, revealed = true)!!
        val blur = Verdict.Blur(FlagReason(ReportTier.B, listOf(ReportType.HARASSMENT), true, 1, false))
        assertTrue(gate.allows(shown, Verdict.Show, dependant = false))
        assertFalse(gate.allows(shown.copy(item = shown.item!!.copy(blobHash = "h2")), Verdict.Show, false))
        assertFalse(gate.allows(shown.copy(item = shown.item!!.copy(notForU18 = true)), Verdict.Show, false))
        assertFalse(gate.allows(shown, freshVerdict = blur, dependant = false), "a fresh stricter verdict invalidates the old tap")
        assertFalse(gate.allows(shown.judgedAs(blur), freshVerdict = blur, dependant = false))

        val flagged = shown.judgedAs(blur)
        val revealed = TutorialFetchGate.of(flagged, revealed = true)!!
        assertTrue(revealed.allows(flagged, blur, dependant = false))
        assertFalse(revealed.allows(flagged, blur, dependant = true), "adult reveal cannot be reused for a supervised rider")
        assertFalse(TutorialFetchGate.of(flagged, revealed = false)!!.allows(flagged, blur, false))
    }
}
