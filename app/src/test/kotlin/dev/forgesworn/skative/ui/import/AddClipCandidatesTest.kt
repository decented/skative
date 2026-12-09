package dev.forgesworn.skative.ui.import

import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.media.VideoPoster
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The pick step's candidate machine (decisions-v0.2 §7).
 *
 * The dogfood report these guard: several near-identical tries of the same
 * trick in the camera roll, the picker's thumbnails too small to tell them
 * apart, and the wrong one chosen -- but only found out after the sha256 of
 * the whole file, the metadata read and the trim. So two rules have tests
 * here and nowhere else:
 *
 * - **Nothing is imported until the rider says so.** Candidates are URIs and
 *   nothing more; no source row, no hash, until "Use this one".
 * - **Backing out of the trim goes back to the shelf, not out of the door.**
 *   The candidates the rider was choosing between have to survive it, or
 *   realising the mistake costs them the picker all over again.
 *
 * Candidates are held as content URI strings rather than `android.net.Uri` --
 * the same shape `SourceVideo.contentUri` has already -- so the decisions above
 * are ordinary Kotlin, tested here without Robolectric and without a phone.
 */
class AddClipCandidatesTest {

    private val first = "content://media/external/video/media/101"
    private val second = "content://media/external/video/media/102"
    private val third = "content://media/external/video/media/103"

    private fun freshScreen() = AddClipUiState(sport = Sport.SKATE)

    @Test
    fun `picking three candidates plays the first of them`() {
        val state = freshScreen().withCandidates(listOf(first, second, third))

        assertEquals(listOf(first, second, third), state.candidates)
        assertEquals(first, state.selectedCandidate)
        assertEquals(AddClipStep.PICK, state.step)
    }

    @Test
    fun `picking one video still stops at the preview`() {
        val state = freshScreen().withCandidates(listOf(second))

        assertEquals(second, state.selectedCandidate)
        assertEquals(AddClipStep.PICK, state.step)
        assertNull(state.sourceUri, "a single pick is still a candidate, not an import")
    }

    @Test
    fun `selecting another candidate swaps the preview and keeps the shelf`() {
        val state = freshScreen()
            .withCandidates(listOf(first, second, third))
            .withCandidateSelected(third)

        assertEquals(third, state.selectedCandidate)
        assertEquals(listOf(first, second, third), state.candidates)
    }

    @Test
    fun `a video that is not on the shelf cannot be selected`() {
        val shelf = freshScreen().withCandidates(listOf(first, second))
        val after = shelf.withCandidateSelected(third)

        assertSame(shelf, after, "a stale tap must not select a candidate that has been replaced")
    }

    @Test
    fun `use this one has one candidate to import and has imported nothing yet`() {
        val state = freshScreen()
            .withCandidates(listOf(first, second, third))
            .withCandidateSelected(second)

        // What "Use this one" hands to the import path, and all it hands:
        assertEquals(second, state.selectedCandidate)
        assertEquals(3, state.candidates.size)
        // The whole point of the step: no source row, so no sha256 has run.
        assertNull(state.source)
        assertNull(state.sourceUri)
    }

    @Test
    fun `back from the trim step returns to the pick step with the candidates intact`() {
        val trimming = freshScreen()
            .withCandidates(listOf(first, second, third))
            .withCandidateSelected(second)
            .copy(step = AddClipStep.TRIM)

        val back = trimming.steppedBack()

        assertEquals(AddClipStep.PICK, back?.step)
        assertEquals(listOf(first, second, third), back?.candidates)
        assertEquals(second, back?.selectedCandidate)
    }

    @Test
    fun `back from the sticker step returns to the pick step too`() {
        val back = freshScreen()
            .withCandidates(listOf(first, second))
            .copy(step = AddClipStep.STICKER)
            .steppedBack()

        assertEquals(AddClipStep.PICK, back?.step)
    }

    @Test
    fun `a second back leaves the screen`() {
        val onThePickStep = freshScreen().withCandidates(listOf(first, second))

        assertNull(onThePickStep.steppedBack(), "back from the pick step is back out of add-clip")
    }

    @Test
    fun `back during a save is left to the save-cancelling handler`() {
        val saving = freshScreen()
            .withCandidates(listOf(first))
            .copy(step = AddClipStep.TAG, saving = true)

        assertNull(saving.steppedBack(), "back falls through to cancelSave, which is what cleans up a half-written save")
    }

    @Test
    fun `choosing different videos replaces the set`() {
        val state = freshScreen()
            .withCandidates(listOf(first, second, third))
            .withCandidateSelected(third)
            .withCandidates(listOf(second))

        assertEquals(listOf(second), state.candidates)
        assertEquals(second, state.selectedCandidate)
    }

    @Test
    fun `a replaced candidate does not keep its frame in memory`() {
        val state = freshScreen()
            .withCandidates(listOf(first, second))
            .copy(candidateFrames = mapOf(first to VideoPoster(frame = null, durationMs = 4_000)))
            .withCandidates(listOf(third))

        assertTrue(state.candidateFrames.isEmpty(), "a frame for a video nobody is looking at is a bitmap held for nothing")
    }
}
