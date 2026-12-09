package dev.forgesworn.skative.ui.timeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * "Here with you: A, B" (decisions-v0.2 §5, review round 6 gap survey item
 * 9). `FriendsViewModel.markPresentToday` writes a `session_attendees` row
 * per in-person QR scan and nothing ever read them back -- `SessionAttendeeDao
 * .observeForSession` and `.forFriend` existed, unused. [TimelineAttendees
 * .line] is the pure formatting a session's own row now shows; the query
 * behind it (`TimelineViewModel.buildState`) needs a real container and is
 * exercised by hand, the same way the rest of that combine is.
 */
class TimelineViewModelTest {

    @Test
    fun `nobody scanned in says nothing`() {
        assertNull(TimelineAttendees.line(emptyList()))
    }

    @Test
    fun `one friend gets one name`() {
        assertEquals("Here with you: Alex", TimelineAttendees.line(listOf("Alex")))
    }

    @Test
    fun `more than one friend is a comma list`() {
        assertEquals("Here with you: Alex, Sam", TimelineAttendees.line(listOf("Alex", "Sam")))
    }
}
