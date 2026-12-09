package dev.forgesworn.skative.ui.clip

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `saveTags`/`saveSticker` used to show "Re-published" beside an error --
 * the failure branch set the error and the success-shaped update after it
 * set the share message regardless, so both landed in state together
 * (review round 6). [saveOutcome] is the pure decision the fix turned that
 * into: an error and a "Re-published" message are mutually exclusive.
 */
class ClipViewModelTest {

    private val failure = Result.failure<Unit>(RuntimeException("network is down"))
    private val success = Result.success(Unit)

    private val claim = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = listOf("switch"),
        label = "Switch kickflip on flat",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_788_696_000_000,
        claimedAt = 1_788_700_000_000,
        outcome = Outcome.LANDED,
        caption = "old note",
    )

    @Test
    fun `a failed save reports the error and no share message`() {
        val (error, shareMessage) = saveOutcome(
            result = failure,
            previousShareMessage = "Re-published. Vouches given for the old version no longer count.",
            republishedMessage = "Re-published. Vouches given for the old version no longer count.",
        )
        assertEquals("network is down", error)
        assertNull(shareMessage)
    }

    @Test
    fun `a successful republish clears any earlier error`() {
        val (error, shareMessage) = saveOutcome(
            result = success,
            previousShareMessage = null,
            republishedMessage = "Re-published with the new spot. Your vouches still count.",
        )
        assertNull(error)
        assertEquals("Re-published with the new spot. Your vouches still count.", shareMessage)
    }

    @Test
    fun `a successful save of a claim that was never published keeps the previous share message`() {
        val (error, shareMessage) = saveOutcome(
            result = success,
            previousShareMessage = "Moved.",
            republishedMessage = null,
        )
        assertNull(error)
        assertEquals("Moved.", shareMessage)
    }

    @Test
    fun `a failed save on a never-published claim still clears any old share message`() {
        val (error, shareMessage) = saveOutcome(
            result = failure,
            previousShareMessage = "Moved.",
            republishedMessage = null,
        )
        assertEquals("network is down", error)
        assertNull(shareMessage)
    }

    // --- §31: an optional note on a trick -----------------------------------
    //
    // [captionToWrite] is the pure decision `saveTags` makes about the note
    // field: what a changed caption becomes, and that an unchanged one comes
    // back exactly as it was rather than being perturbed by the round trip.

    @Test
    fun `a changed caption is trimmed and written`() {
        assertEquals("wind was strong, third try", captionToWrite("  wind was strong, third try  "))
    }

    @Test
    fun `an unchanged caption round-trips exactly, untouched`() {
        val existing = "foot slipped on the first two"
        assertEquals(existing, captionToWrite(existing))
    }

    @Test
    fun `a blank note saves as no caption at all`() {
        assertNull(captionToWrite("   "))
    }

    @Test
    fun `an empty note saves as no caption at all`() {
        assertNull(captionToWrite(""))
    }

    // --- §31 review round 1: a caption-only edit is not a retag ------------
    //
    // [isRetagged] is the pure decision behind `saveTags`' `retagged` --
    // exactly the fields inside `SkativeClaim.contentHash` (trick, context,
    // modifiers, outcome). `SkativeClaimTest`'s "excludes" case already shows
    // a changed caption leaves `contentHash()` itself untouched; this is the
    // same guarantee one layer up, where the message that would tell a rider
    // their vouches no longer count gets decided.

    @Test
    fun `a caption-only edit -- same trick, context, modifiers and outcome -- is not a retag`() {
        assertFalse(
            isRetagged(
                trickId = claim.trickId,
                contextId = claim.contextId,
                modifierIds = claim.modifierIds,
                outcome = claim.outcome,
                claim = claim,
            ),
        )
    }

    @Test
    fun `a changed trick is a retag`() {
        assertTrue(
            isRetagged(
                trickId = "heelflip",
                contextId = claim.contextId,
                modifierIds = claim.modifierIds,
                outcome = claim.outcome,
                claim = claim,
            ),
        )
    }

    @Test
    fun `a changed outcome is a retag`() {
        assertTrue(
            isRetagged(
                trickId = claim.trickId,
                contextId = claim.contextId,
                modifierIds = claim.modifierIds,
                outcome = Outcome.BAIL,
                claim = claim,
            ),
        )
    }

    @Test
    fun `re-ordered modifiers are not a retag`() {
        assertFalse(
            isRetagged(
                trickId = claim.trickId,
                contextId = claim.contextId,
                modifierIds = claim.modifierIds.reversed(),
                outcome = claim.outcome,
                claim = claim,
            ),
        )
    }

    // --- §31 review round 1: the republish message names what actually moved

    @Test
    fun `an unpublished claim gets no republish message at all`() {
        assertNull(republishedMessage(wasPublished = false, retagged = true, spotChanged = true, captionChanged = true))
    }

    @Test
    fun `a retag always says vouches no longer count, whatever else moved`() {
        assertEquals(
            "Re-published. Vouches given for the old version no longer count.",
            republishedMessage(wasPublished = true, retagged = true, spotChanged = false, captionChanged = false),
        )
    }

    @Test
    fun `a caption-only republish names the note, not a spot that never changed`() {
        assertEquals(
            "Re-published with the new note. Your vouches still count.",
            republishedMessage(wasPublished = true, retagged = false, spotChanged = false, captionChanged = true),
        )
    }

    @Test
    fun `a spot-only republish still names the spot`() {
        assertEquals(
            "Re-published with the new spot. Your vouches still count.",
            republishedMessage(wasPublished = true, retagged = false, spotChanged = true, captionChanged = false),
        )
    }

    @Test
    fun `a spot and a note together are both named`() {
        assertEquals(
            "Re-published with the new spot and note. Your vouches still count.",
            republishedMessage(wasPublished = true, retagged = false, spotChanged = true, captionChanged = true),
        )
    }

    @Test
    fun `a republish that changed neither the spot nor the note stays plain`() {
        assertEquals(
            "Re-published. Your vouches still count.",
            republishedMessage(wasPublished = true, retagged = false, spotChanged = false, captionChanged = false),
        )
    }
}
