package dev.forgesworn.skative.ui.events

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Call it off" used to delete the rider's own event on a single tap, with
 * no confirmation, immediately above a confirmed "Cancel this event" (review
 * round 6, P2). It now goes through the same two-tap gate: one tap shows the
 * confirmation card via [EventDetailUiState.confirmingCallOff], and nothing
 * calls the delete until a second, explicit tap.
 */
class EventDetailUiStateTest {

    @Test
    fun `a fresh event screen shows no confirmation`() {
        assertFalse(EventDetailUiState().confirmingCallOff)
    }

    @Test
    fun `one tap on Call it off shows the confirmation and deletes nothing`() {
        val asked = askCallOffState(EventDetailUiState())

        assertTrue(asked.confirmingCallOff, "the card must show before anything is deleted")
    }

    @Test
    fun `Keep it dismisses the card without deleting`() {
        val asked = askCallOffState(EventDetailUiState())

        val dismissed = dismissCallOffState(asked)

        assertFalse(dismissed.confirmingCallOff)
    }

    @Test
    fun `dismissing does not touch anything else in the state`() {
        val withMessage = EventDetailUiState(message = "Answer saved.")

        val asked = askCallOffState(withMessage)
        val dismissed = dismissCallOffState(asked)

        assertEquals("Answer saved.", dismissed.message)
    }
}
