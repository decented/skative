package dev.forgesworn.skative.core

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §18i's one rule, which is the whole feature: a cancellation counts only when
 * its attester is a **verified owner of the spot the event is at**, checked at
 * read time.
 *
 * Everything else in §18i falls out of it -- "riders never cancel" is not a
 * separate check, it is what "not a verified owner" means.
 */
class EventCancellationsTest {

    private val calendarKey = "a".repeat(64)
    private val venue = "b".repeat(64)
    private val rider = "c".repeat(64)
    private val otherVenue = "d".repeat(64)

    private val spotId = "osm:way:123456"

    private val aggregated = SpotEvent(
        address = "31923:$calendarKey:unit23:womens:2026-09-13",
        id = "unit23:womens:2026-09-13",
        authorPubkey = calendarKey,
        title = "Women & girls session",
        whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 13)),
        spotId = spotId,
        source = "https://unit23.co.uk/whats-on",
        fromCalendar = true,
    )

    private fun cancellation(by: String, at: Long = 1_788_000_000, reason: String? = null) =
        EventCancellation(aggregated.address, by, reason, at)

    private val owners = mapOf(spotId to listOf(venue))

    @Test
    fun `a verified owner of the spot cancels the crawler's listing`() {
        val found = EventCancellations.verifiedCancellation(
            aggregated,
            listOf(cancellation(venue, reason = "The coach is off sick")),
            owners,
        )
        assertEquals(venue, found?.attesterPubkey)
        assertEquals("The coach is off sick", found?.reason)
        assertTrue(aggregated.copy(cancellation = found).cancelled)
        assertEquals("The coach is off sick", aggregated.copy(cancellation = found).cancelReason)
    }

    @Test
    fun `a rider's cancellation of somebody else's event counts for nothing`() {
        // §18i.3: "Riders never cancel. A rider's report is not trusted."
        assertNull(EventCancellations.verifiedCancellation(aggregated, listOf(cancellation(rider)), owners))
        assertFalse(aggregated.copy(cancellation = null).cancelled)
    }

    @Test
    fun `the owner of another spot cannot cancel an event at this one`() {
        val elsewhere = mapOf("osm:way:999" to listOf(otherVenue))
        assertNull(EventCancellations.verifiedCancellation(aggregated, listOf(cancellation(otherVenue)), elsewhere))
    }

    @Test
    fun `it is checked at read time, so a park that verifies later is believed`() {
        val attestations = listOf(cancellation(venue))
        // Before the claim was verified: nothing on this device says the venue
        // owns the park, so the attestation is inert.
        assertNull(EventCancellations.verifiedCancellation(aggregated, attestations, emptyMap()))
        // The same attestation, the same event, after the claim verified.
        assertEquals(venue, EventCancellations.verifiedCancellation(aggregated, attestations, owners)?.attesterPubkey)
    }

    @Test
    fun `an event at no spot cannot be cancelled this way at all`() {
        // There is no spot to be the verified owner of, so nobody's word about
        // it would count -- and a listing with no place is the one a stranger
        // could most easily forge a venue for.
        val placeless = aggregated.copy(spotId = null)
        assertNull(EventCancellations.verifiedCancellation(placeless, listOf(cancellation(venue)), owners))
    }

    @Test
    fun `a cancellation about a different event is not this event's`() {
        val other = EventCancellation("31923:$calendarKey:someone-else:2026-09-13", venue, null, 1_788_000_000)
        assertNull(EventCancellations.verifiedCancellation(aggregated, listOf(other), owners))
    }

    @Test
    fun `two owners of one park, and the last word is the current one`() {
        val both = mapOf(spotId to listOf(venue, otherVenue))
        val found = EventCancellations.verifiedCancellation(
            aggregated,
            listOf(
                cancellation(venue, at = 1_788_000_000, reason = "flooded"),
                cancellation(otherVenue, at = 1_788_900_000, reason = "no, the coach is ill"),
            ),
            both,
        )
        assertEquals(otherVenue, found?.attesterPubkey)
        assertEquals("no, the coach is ill", found?.reason)
    }

    @Test
    fun `keys are compared without regard to case`() {
        val found = EventCancellations.verifiedCancellation(
            aggregated.copy(address = aggregated.address.uppercase()),
            listOf(cancellation(venue.uppercase())),
            mapOf(spotId to listOf(venue)),
        )
        assertEquals(venue.uppercase(), found?.attesterPubkey)
    }

    @Test
    fun `the venue's own event is cancelled by its status, with no attestation at all`() {
        val theirs = aggregated.copy(
            address = "31923:$venue:autumn-jam",
            authorPubkey = venue,
            source = null,
            fromCalendar = false,
            status = SpotEvent.STATUS_CANCELLED,
            statusReason = "The park has flooded",
        )
        assertTrue(theirs.cancelled)
        assertEquals("The park has flooded", theirs.cancelReason)
    }

    @Test
    fun `a status reason on an event that is not cancelled is not shown`() {
        val odd = aggregated.copy(status = "postponed", statusReason = "who knows")
        assertFalse(odd.cancelled)
        assertNull(odd.cancelReason)
    }

    @Test
    fun `who may offer to cancel is the host, or a verified owner of the spot`() {
        // The host of their own event, always: nobody else could sign the
        // replacement anyway.
        assertTrue(EventCancellations.mayCancel(aggregated, calendarKey, owners))
        // A verified owner of the spot, for the crawler's copy of their session.
        assertTrue(EventCancellations.mayCancel(aggregated, venue, owners))
        // A rider looking at somebody else's event: never (§18i.3).
        assertFalse(EventCancellations.mayCancel(aggregated, rider, owners))
        // An owner of some other park.
        assertFalse(EventCancellations.mayCancel(aggregated, otherVenue, owners))
        // Nobody signed in.
        assertFalse(EventCancellations.mayCancel(aggregated, "", owners))
        // An event with no spot: only its own author.
        val placeless = aggregated.copy(spotId = null)
        assertTrue(EventCancellations.mayCancel(placeless, calendarKey, owners))
        assertFalse(EventCancellations.mayCancel(placeless, venue, owners))
    }
}
