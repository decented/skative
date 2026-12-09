package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Nip52RsvpTest {

    private val host = "b".repeat(64)
    private val eventAddress = "31923:$host:7c31"

    private val rsvp = SkativeRsvp(
        eventAddress = eventAddress,
        status = RsvpStatus.ACCEPTED,
        freeBusy = RsvpFreeBusy.BUSY,
        hostPubkey = host,
        note = "See you there.",
    )

    @Test
    fun `the kind is 31925`() {
        assertEquals(31925, SkativeRsvp.KIND)
    }

    @Test
    fun `tags match NIP-52`() {
        assertEquals(
            listOf(
                listOf("a", eventAddress),
                listOf("d", eventAddress),
                listOf("status", "accepted"),
                listOf("fb", "busy"),
                listOf("p", host),
                listOf("client", "skative"),
            ),
            rsvp.toTags(),
        )
    }

    @Test
    fun `the note is the content`() {
        assertEquals("See you there.", rsvp.toUnsigned(1_700_000_000).content)
        assertEquals(31925, rsvp.toUnsigned(1_700_000_000).kind)
    }

    @Test
    fun `the d tag defaults to the event, so one rider has one answer per event`() {
        assertEquals(eventAddress, rsvp.id)
        val rider = "c".repeat(64)
        assertEquals("31925:$rider:$eventAddress", rsvp.address(rider))
    }

    @Test
    fun `a revision-specific rsvp carries the e tag with its relay hint`() {
        val revision = "d".repeat(64)
        val tags = rsvp.copy(eventId = revision, relayHint = "wss://relay.example").toTags()
        assertEquals(listOf("e", revision, "wss://relay.example"), tags.first { it[0] == "e" })
        assertEquals(listOf("a", eventAddress, "wss://relay.example"), tags.first { it[0] == "a" })
    }

    @Test
    fun `declining says nothing about being free or busy`() {
        val tags = rsvp.copy(status = RsvpStatus.DECLINED).toTags()
        assertEquals(listOf("status", "declined"), tags.first { it[0] == "status" })
        assertNull(tags.firstOrNull { it[0] == "fb" })
    }

    @Test
    fun `an rsvp round-trips through its tags`() {
        assertEquals(rsvp, SkativeRsvp.parseTags(rsvp.toTags(), rsvp.note))
    }

    @Test
    fun `parse takes a signed rsvp`() {
        val signer = LocalSigner("1".repeat(63) + "3")
        assertEquals(rsvp, SkativeRsvp.parse(signer.signBlocking(rsvp.toUnsigned(1_700_000_000))))
    }

    @Test
    fun `parse refuses an event of another kind`() {
        val signer = LocalSigner("1".repeat(63) + "3")
        assertNull(SkativeRsvp.parse(signer.signBlocking(UnsignedEvent(kind = 31923, tags = rsvp.toTags()))))
    }

    @Test
    fun `an rsvp to something that is not a calendar event is not an rsvp`() {
        val tags = rsvp.toTags().map { if (it[0] == "a") listOf("a", "30581:$host:osm:way:1") else it }
        assertNull(SkativeRsvp.parseTags(tags, ""))
    }

    @Test
    fun `an unknown status is not an answer`() {
        val tags = rsvp.toTags().map { if (it[0] == "status") listOf("status", "maybe") else it }
        assertNull(SkativeRsvp.parseTags(tags, ""))
    }

    @Test
    fun `an rsvp with no a tag or no d tag is not an rsvp`() {
        assertNull(SkativeRsvp.parseTags(rsvp.toTags().filterNot { it[0] == "a" }, ""))
        assertNull(SkativeRsvp.parseTags(rsvp.toTags().filterNot { it[0] == "d" }, ""))
    }

    @Test
    fun `an fb on a declined rsvp is ignored on the way in`() {
        val tags = rsvp.toTags().map { if (it[0] == "status") listOf("status", "declined") else it }
        val parsed = assertNotNull(SkativeRsvp.parseTags(tags, ""))
        assertEquals(RsvpStatus.DECLINED, parsed.status)
        assertNull(parsed.freeBusy)
    }

    @Test
    fun `every status and free-busy value has its NIP-52 spelling`() {
        assertEquals(listOf("accepted", "declined", "tentative"), RsvpStatus.entries.map { it.tagValue })
        assertEquals(listOf("free", "busy"), RsvpFreeBusy.entries.map { it.tagValue })
        assertEquals(RsvpStatus.TENTATIVE, RsvpStatus.fromTag("tentative"))
        assertNull(RsvpFreeBusy.fromTag("maybe"))
    }
}
