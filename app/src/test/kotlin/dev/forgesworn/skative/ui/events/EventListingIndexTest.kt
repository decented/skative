package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.EventDay
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Tapping a day in the calendar grid before the diary's first upcoming day
 * used to scroll to the top of the list and stop: [EventListing.indexOfDay]
 * only ever walked `upcoming`, so the first day there always satisfied
 * `!isBefore(date)` and item zero came back for a day that had already
 * happened (P3, review round 6). The grid draws dots on those days
 * (`upcoming + elsewhere + past`), so the tap looked live.
 *
 * [indexOfDay] now says "not mine" (`null`) for a day before the diary, and
 * [pastDayPosition] + [pastSectionStart] are what `EventCalendarView` uses
 * instead, once "Already happened" is expanded.
 */
class EventListingIndexTest {

    private val zone: ZoneId = ZoneId.of("Europe/London")

    private fun event(id: String, date: LocalDate) = SpotEvent(
        address = "31922:pubkey:$id",
        id = id,
        authorPubkey = "pubkey",
        title = id,
        whenIs = EventWhen.OnDates(date),
    )

    // --- indexOfDay ----------------------------------------------------------

    @Test
    fun `a day before the diary's first upcoming day is not this list's to answer`() {
        val listing = EventListing(
            upcoming = listOf(EventDay(LocalDate.of(2026, 9, 20), listOf(event("sat", LocalDate.of(2026, 9, 20))))),
            past = listOf(event("old", LocalDate.of(2026, 9, 1))),
        )

        assertNull(listing.indexOfDay(LocalDate.of(2026, 9, 10)), "that date belongs to the past section, not here")
    }

    @Test
    fun `no upcoming at all is also not this list's to answer`() {
        val listing = EventListing(upcoming = emptyList(), past = listOf(event("old", LocalDate.of(2026, 9, 1))))

        assertNull(listing.indexOfDay(LocalDate.of(2026, 9, 10)))
    }

    @Test
    fun `the diary's own days still resolve exactly as before`() {
        val day1 = EventDay(LocalDate.of(2026, 9, 20), listOf(event("a", LocalDate.of(2026, 9, 20))))
        val day2 = EventDay(
            LocalDate.of(2026, 9, 22),
            listOf(event("b", LocalDate.of(2026, 9, 22)), event("c", LocalDate.of(2026, 9, 22))),
        )
        val listing = EventListing(upcoming = listOf(day1, day2), past = emptyList())

        assertEquals(0, listing.indexOfDay(LocalDate.of(2026, 9, 20)))
        // day1's header (0) plus its one event (1) = day2's header at 2.
        assertEquals(2, listing.indexOfDay(LocalDate.of(2026, 9, 22)))
        // A gap day lands on the next day that has something.
        assertEquals(2, listing.indexOfDay(LocalDate.of(2026, 9, 21)))
        // Past the end of the diary: the last header, same as before.
        assertEquals(2, listing.indexOfDay(LocalDate.of(2026, 10, 1)))
    }

    // --- pastDayPosition -------------------------------------------------------

    @Test
    fun `an exact match in the past is found by date`() {
        val past = listOf(
            event("newest", LocalDate.of(2026, 9, 9)),
            event("middle", LocalDate.of(2026, 9, 5)),
            event("oldest", LocalDate.of(2026, 9, 1)),
        )

        assertEquals(1, pastDayPosition(past, LocalDate.of(2026, 9, 5), zone))
    }

    @Test
    fun `a gap in the past lands on the nearest day at or before it`() {
        val past = listOf(
            event("newest", LocalDate.of(2026, 9, 9)),
            event("oldest", LocalDate.of(2026, 9, 1)),
        )

        // Sept 5 has nothing; the next day going further back that has
        // something is Sept 1.
        assertEquals(1, pastDayPosition(past, LocalDate.of(2026, 9, 5), zone))
    }

    @Test
    fun `a date older than every past event falls back to the oldest`() {
        val past = listOf(event("newest", LocalDate.of(2026, 9, 9)), event("oldest", LocalDate.of(2026, 9, 5)))

        assertEquals(1, pastDayPosition(past, LocalDate.of(2026, 1, 1), zone))
    }

    @Test
    fun `no past events at all has nowhere to land`() {
        assertNull(pastDayPosition(emptyList(), LocalDate.of(2026, 9, 5), zone))
    }

    // --- pastSectionStart --------------------------------------------------

    @Test
    fun `pastSectionStart counts every row the diary drew first`() {
        val day1 = EventDay(LocalDate.of(2026, 9, 20), listOf(event("a", LocalDate.of(2026, 9, 20))))
        val listing = EventListing(upcoming = listOf(day1), past = listOf(event("old", LocalDate.of(2026, 9, 1))))

        // day1's header (1) + its one event (1) = 2, then the
        // "Already happened" header itself = 3.
        assertEquals(3, listing.pastSectionStart(loading = false))
    }

    @Test
    fun `an empty diary still counts its own placeholder row`() {
        val listing = EventListing(upcoming = emptyList(), past = listOf(event("old", LocalDate.of(2026, 9, 1))))

        // The "nothing upcoming" message (1) + the past header (1).
        assertEquals(2, listing.pastSectionStart(loading = false))
    }
}
