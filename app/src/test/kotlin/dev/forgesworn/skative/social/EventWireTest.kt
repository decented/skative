package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.RsvpAnswer
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.protocol.RsvpStatus
import dev.forgesworn.skative.protocol.SkativeEvent
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A Skative event onto the wire and back (decisions-v0.2 §13).
 *
 * The round trip through [SkativeEvent.toTags] and back through the parser is
 * the point: a mapping that only ever talks to itself would not notice that
 * the tag it writes is not the tag it reads.
 */
class EventWireTest {

    private val author = "a".repeat(64)

    private fun roundTrip(event: SpotEvent): SpotEvent {
        val record = EventWire.toRecord(event)
        val parsed = checkNotNull(SkativeEvent.parseTags(record.kind, record.toTags(), record.description)) {
            "the record this app writes did not parse back"
        }
        return EventWire.toEvent(parsed, author, event.createdAt)
    }

    private fun jam() = SpotEvent(
        address = "31922:$author:jam-1",
        id = "jam-1",
        authorPubkey = author,
        title = "Saturday jam",
        whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 12)),
        type = EventVocabulary.TYPE_JAM,
        sports = listOf("scooter", "skate"),
        spotId = "osm:way:1",
        spotAddress = "30581:$author:osm:way:1",
        geohash = "gcpvj0du",
        summary = "Everyone welcome",
        image = "https://example.invalid/jam.jpg",
        urls = listOf("https://example.invalid/entry"),
        prices = listOf(SpotPrice("Entry", "5.00", "GBP")),
        description = "Bring a scooter.",
        createdAt = 1_760_000_000,
    )

    @Test
    fun `a date-based jam round-trips as kind 31922 with everything on it`() {
        val original = jam()
        assertEquals(SkativeEvent.KIND_DATE_BASED, EventWire.toRecord(original).kind)
        val back = roundTrip(original)
        assertEquals(original.title, back.title)
        assertEquals(original.whenIs, back.whenIs)
        assertEquals(original.type, back.type)
        assertEquals(original.sports, back.sports)
        assertEquals(original.spotId, back.spotId)
        assertEquals(original.spotAddress, back.spotAddress)
        assertEquals(original.geohash, back.geohash)
        assertEquals(original.summary, back.summary)
        assertEquals(original.image, back.image)
        assertEquals(original.urls, back.urls)
        assertEquals(original.prices, back.prices)
        assertEquals(original.description, back.description)
        assertEquals(original.address, back.address)
    }

    @Test
    fun `a timed session round-trips as kind 31923 and keeps its instants`() {
        val start = Instant.parse("2026-09-12T17:00:00Z")
        val session = jam().copy(
            id = "session-1",
            address = "31923:$author:session-1",
            whenIs = EventWhen.AtTimes(start, start.plusSeconds(7_200), "Europe/London", "Europe/London"),
            type = EventVocabulary.TYPE_SESSION,
        )
        assertEquals(SkativeEvent.KIND_TIME_BASED, EventWire.toRecord(session).kind)
        val back = roundTrip(session)
        assertEquals(session.whenIs, back.whenIs)
        assertEquals("31923:$author:session-1", back.address)
    }

    @Test
    fun `every event this app publishes carries the skative hashtag, or nothing would find it`() {
        val tags = EventWire.toRecord(jam()).toTags()
        assertTrue(tags.any { it[0] == "t" && it[1] == SkativeEvent.HASHTAG })
    }

    @Test
    fun `the geohash goes out at its region prefixes too, so a regional query can match`() {
        val tags = EventWire.toRecord(jam()).toTags()
        val geohashes = tags.filter { it[0] == "g" }.map { it[1] }
        assertEquals(listOf("gcpvj0du", "gcpvj0", "gcpv"), geohashes)
    }

    @Test
    fun `a type this build has never heard of is not turned into one it has`() {
        // "workshop" used to be the example here. §22 made it the sixth type,
        // so it now survives the round trip -- and the rule it was written to
        // pin still needs a word the enum does not hold.
        assertEquals("workshop", roundTrip(jam().copy(type = "workshop")).type)
        // The wire drops the rest -- SkativeEventType is a closed set -- and
        // what comes back is "no type", never a wrong one.
        assertNull(roundTrip(jam().copy(type = "masterclass")).type)
    }

    @Test
    fun `an aggregated listing keeps its audience, source and series through the wire`() {
        val listing = jam().copy(
            audiences = listOf("beginners", "kids"),
            source = "https://example.invalid/whats-on",
            series = "example:derby:beginners-night",
        )
        val back = roundTrip(listing)
        assertEquals(listOf("beginners", "kids"), back.audiences)
        assertEquals("https://example.invalid/whats-on", back.source)
        assertEquals("example:derby:beginners-night", back.series)
    }

    @Test
    fun `a rider's own event carries none of §18a's aggregator tags`() {
        val tags = EventWire.toRecord(jam()).toTags()
        assertTrue(tags.none { it[0] == "audience" || it[0] == "source" || it[0] == "series" })
    }

    @Test
    fun `official is never on the wire, because it is not the author's to claim`() {
        val boasting = jam().copy(official = true)
        val tags = EventWire.toRecord(boasting).toTags()
        assertTrue(tags.none { it.any { value -> value.contains("official", ignoreCase = true) } })
        assertEquals(false, roundTrip(boasting).official)
    }

    @Test
    fun `an answer maps to the NIP-52 status and back`() {
        RsvpAnswer.entries.forEach { answer ->
            val status = assertNotNull(RsvpStatus.fromTag(answer.tagValue), "no status for $answer")
            assertEquals(answer, EventWire.answerOf(status))
        }
    }

    @Test
    fun `an RSVP names the event, the host and one slot per rider`() {
        val rsvp = EventWire.toRsvp("31922:$author:jam-1", RsvpAnswer.GOING, hostPubkey = author)
        assertEquals("31922:$author:jam-1", rsvp.eventAddress)
        assertEquals(
            rsvp.eventAddress,
            rsvp.id,
            "the d tag is the event's coordinate, so a rider who changes their mind replaces their answer",
        )
        val tags = rsvp.toTags()
        assertTrue(tags.any { it[0] == "status" && it[1] == "accepted" })
        assertTrue(tags.any { it[0] == "p" && it[1] == author })
    }

    @Test
    fun `declining says nothing about the rider's afternoon`() {
        val no = EventWire.toRsvp("31922:$author:jam-1", RsvpAnswer.NOT_GOING, hostPubkey = null)
        assertTrue(no.toTags().none { it[0] == "fb" })
    }
}
