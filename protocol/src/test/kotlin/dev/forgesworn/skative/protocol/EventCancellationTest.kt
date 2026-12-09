package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The wire half of decisions v0.2 §18i: "a verified owner of the spot (§12)
 * publishes a kind 31000 attestation, `type` = `dev.skative:cancelled`, `a` =
 * the event's address, optional `reason`".
 *
 * Nothing here says whether a cancellation *counts* -- that is the app's, at
 * read time, against the spot's verified owners. These are about the shape.
 */
class EventCancellationTest {

    private val venue = "a".repeat(64)
    private val calendarKey = "b".repeat(64)
    private val eventAddress = "31923:$calendarKey:unit23:unit23:womens:2026-09-13"

    private fun signed(tags: List<List<String>>, content: String = "", pubkey: String = venue) =
        NostrEvent(
            id = "c".repeat(64),
            pubkey = pubkey,
            createdAt = 1_788_000_000,
            kind = SkativeKinds.ATTESTATION,
            tags = tags,
            content = content,
            sig = "d".repeat(128),
        )

    @Test
    fun `the tags are the ones section 18i names`() {
        val tags = EventCancellation(eventAddress, reason = "The coach is off sick").toTags()
        fun value(name: String) = tags.firstOrNull { it[0] == name }?.get(1)

        assertEquals("dev.skative:cancelled", value("type"))
        assertEquals(eventAddress, value("a"))
        assertEquals("The coach is off sick", value("reason"))
        // One live statement per attester per event, which is what addressable
        // semantics give: cancel, un-cancel and cancel again is one record.
        assertEquals("dev.skative:cancelled:$eventAddress", value("d"))
        // Discoverable as a NIP-VA attestation like every other one Skative signs.
        assertEquals(NipVa.LABEL_NAMESPACE, value("L"))
        assertEquals(SkativeClaim.CLIENT, value("client"))
    }

    @Test
    fun `the a tag carries no assertion marker`() {
        // A direct claim, not assertion-first: the venue originates "this is
        // off", it does not endorse something the calendar key asserted. The
        // tag is still `a`, which is what `#a` subscribes by.
        val tag = EventCancellation(eventAddress).toTags().first { it[0] == "a" }
        assertEquals(2, tag.size)
        assertFalse(tag.contains(NipVa.ASSERTION_MARKER))
    }

    @Test
    fun `the type is one NIP-VA allows`() {
        assertTrue(NipVa.isWellFormedType(EventCancellation.TYPE))
        val parsed = NipVa.parse(signed(EventCancellation(eventAddress).toTags()))
        assertNotNull(parsed)
        assertTrue(parsed.isValid())
    }

    @Test
    fun `a round trip keeps the address, the reason and who signed it`() {
        val original = EventCancellation(eventAddress, reason = "The park has flooded", comment = "Sorry.")
        val parsed = EventCancellation.parse(signed(original.toTags(), original.comment))

        assertNotNull(parsed)
        assertEquals(eventAddress, parsed.eventAddress)
        assertEquals("The park has flooded", parsed.reason)
        assertEquals("Sorry.", parsed.comment)
        // The attester comes off the event's own pubkey and is never a tag: a
        // second copy in a tag is a copy that can disagree with the signature.
        assertEquals(venue, parsed.attesterPubkey)
        assertTrue(original.toTags().none { it[0] == "p" })
        assertTrue(parsed.stands)
    }

    @Test
    fun `a locally built record has no attester until something signs it`() {
        assertNull(EventCancellation(eventAddress).attesterPubkey)
    }

    @Test
    fun `a revocation is a replacement in the same slot, and does not stand`() {
        val back = EventCancellation(eventAddress, revoked = true)
        assertEquals(EventCancellation(eventAddress).dTag(), back.dTag())
        val parsed = EventCancellation.parse(signed(back.toTags()))
        assertNotNull(parsed)
        assertTrue(parsed.revoked)
        assertFalse(parsed.stands)
    }

    @Test
    fun `anything that is not a cancellation of a calendar event parses to null`() {
        // The wrong type.
        assertNull(
            EventCancellation.parse(
                signed(listOf(listOf("d", "x"), listOf("type", "ownership"), listOf("a", eventAddress))),
            ),
        )
        // No `a` at all.
        assertNull(
            EventCancellation.parse(
                signed(listOf(listOf("d", "dev.skative:cancelled:x"), listOf("type", EventCancellation.TYPE))),
            ),
        )
        // An `a` that is not a NIP-52 calendar coordinate. A kind 31000 saying
        // "cancelled" over a spot record is not a cancelled event, and a `#a`
        // subscription must not be able to strike out something that is not one.
        assertNull(
            EventCancellation.parse(
                signed(
                    listOf(
                        listOf("d", "dev.skative:cancelled:30581:$venue:osm:way:1"),
                        listOf("type", EventCancellation.TYPE),
                        listOf("a", "30581:$venue:osm:way:1"),
                    ),
                ),
            ),
        )
        // The wrong kind entirely.
        assertNull(
            EventCancellation.parse(
                signed(listOf(listOf("type", EventCancellation.TYPE))).copy(kind = SkativeKinds.EVENT_TIME),
            ),
        )
    }

    @Test
    fun `a d tag naming a different event from the a tag is refused`() {
        // Otherwise one venue's statement could occupy another event's slot.
        val other = "31923:$calendarKey:someone-else:2026-09-13"
        assertNull(
            EventCancellation.parse(
                signed(
                    listOf(
                        listOf("d", "${EventCancellation.TYPE}:$other"),
                        listOf("type", EventCancellation.TYPE),
                        listOf("a", eventAddress),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `the address is the coordinate the app subscribes to`() {
        assertEquals(
            "${SkativeKinds.ATTESTATION}:$venue:${EventCancellation.TYPE}:$eventAddress",
            EventCancellation(eventAddress).address(venue),
        )
    }
}

/**
 * §18i's other path: "for the venue's own events, a republish with `status` =
 * `cancelled` does the same and keeps the event visible rather than gone".
 */
class Nip52EventStatusTest {

    private val calendar = SkativeEvent(
        id = "unit23:womens:2026-09-13",
        title = "Women & girls session",
        schedule = EventSchedule.Dates("2026-09-13"),
        spotId = "osm:way:123456",
    )

    @Test
    fun `a status and its reason survive a round trip`() {
        val off = calendar.copy(status = SkativeEvent.STATUS_CANCELLED, cancelReason = "The park has flooded")
        val parsed = SkativeEvent.parseTags(off.kind, off.toTags(), off.description)

        assertNotNull(parsed)
        assertEquals(SkativeEvent.STATUS_CANCELLED, parsed.status)
        assertEquals("The park has flooded", parsed.cancelReason)
        assertTrue(parsed.cancelled)
    }

    @Test
    fun `an event with no status is not cancelled and carries neither tag`() {
        val tags = calendar.toTags()
        assertTrue(tags.none { it[0] == "status" || it[0] == "reason" })
        assertNotNull(SkativeEvent.parseTags(calendar.kind, tags, "")).let { assertFalse(it.cancelled) }
    }

    @Test
    fun `a reason with no status is neither published nor read`() {
        // A bare `reason` is not a cancellation, and showing it as the
        // sentence under a strike-through would invent one.
        val stray = calendar.copy(cancelReason = "who knows")
        assertTrue(stray.toTags().none { it[0] == "reason" })

        val handRolled = calendar.toTags() + listOf(listOf("reason", "who knows"))
        val parsed = SkativeEvent.parseTags(calendar.kind, handRolled, "")
        assertNotNull(parsed)
        assertNull(parsed.cancelReason)
        assertFalse(parsed.cancelled)
    }

    @Test
    fun `an unfamiliar status is kept and is not a cancellation`() {
        val odd = calendar.copy(status = "postponed")
        val parsed = SkativeEvent.parseTags(odd.kind, odd.toTags(), "")
        assertNotNull(parsed)
        assertEquals("postponed", parsed.status)
        assertFalse(parsed.cancelled)
    }
}
