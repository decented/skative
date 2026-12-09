package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The edit form against the event it was opened from (loose-ends plan, part B).
 *
 * What has to hold is that opening an event and saving it untouched changes
 * nothing, and that changing one field changes only that field: the form
 * shows a good deal less than an event can carry.
 */
class EventEditFormTest {

    private val auckland = "Pacific/Auckland"

    private fun dated(end: LocalDate?) = EventWhen.OnDates(LocalDate.of(2026, 10, 10), end)

    /** 2026-10-10 06:00 to 08:00 in Auckland (NZDT, UTC+13): the 9th, 17:00Z to 19:00Z. */
    private val timed = EventWhen.AtTimes(
        start = Instant.parse("2026-10-09T17:00:00Z"),
        end = Instant.parse("2026-10-09T19:00:00Z"),
        startZone = auckland,
        endZone = auckland,
    )

    private fun event(whenIs: EventWhen = dated(null)) = SpotEvent(
        address = "31922:${"a".repeat(64)}:jam",
        id = "jam",
        authorPubkey = "a".repeat(64),
        title = "Saturday jam",
        whenIs = whenIs,
        type = "jam",
        sports = listOf("skate", "made-up-sport"),
        spotId = "osm:way:1",
        spotAddress = "30580:${"b".repeat(64)}:osm:way:1",
        geohash = "gcpvj0du",
        summary = "a summary",
        image = "https://blossom.example/pic",
        urls = listOf("https://example.org/a", "https://example.org/b"),
        prices = listOf(SpotPrice("Entry", "5", "EUR", "cash"), SpotPrice("Spectator", "0")),
        audiences = listOf("beginners", "made-up-audience"),
        source = "https://example.org/listing",
        series = "saturday-jam",
        topic = "made-up-topic",
        weatherDependent = true,
        description = "bring a helmet",
        createdAt = 1_788_000_000,
        status = SpotEvent.STATUS_CANCELLED,
        statusReason = "rain",
    )

    private fun form(event: SpotEvent) = editFormOf(event)

    @Test
    fun `saving an event untouched changes nothing`() {
        for (whenIs in listOf(dated(null), dated(LocalDate.of(2026, 10, 11)), dated(LocalDate.of(2026, 10, 12)), timed)) {
            val original = event(whenIs)
            assertEquals(original, form(original).toEdited(), "for $whenIs")
        }
    }

    @Test
    fun `an exclusive end shows as the last day, and only when it runs over several`() {
        assertEquals("", form(event(dated(null))).lastDate)
        assertEquals("", form(event(dated(LocalDate.of(2026, 10, 11)))).lastDate, "one day, end = start + 1")
        assertEquals("2026-10-11", form(event(dated(LocalDate.of(2026, 10, 12)))).lastDate, "end - 1 day")
    }

    @Test
    fun `typing a last day goes back out as the day after it`() {
        val edited = form(event()).copy(lastDate = "2026-10-12").toEdited()

        assertEquals(dated(LocalDate.of(2026, 10, 13)), edited.whenIs)
    }

    @Test
    fun `clearing the last day makes it a one-day event again`() {
        val edited = form(event(dated(LocalDate.of(2026, 10, 14)))).copy(lastDate = "").toEdited()

        assertEquals(dated(null), edited.whenIs)
    }

    @Test
    fun `a timed event shows in its own zone, and an edit keeps that zone`() {
        val state = form(event(timed))
        assertEquals("2026-10-10", state.date)
        assertEquals("06:00", state.startTime)
        assertEquals("08:00", state.endTime)
        assertTrue(state.timed)

        val later = state.copy(endTime = "09:30").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(timed.start, later.start)
        assertEquals(Instant.parse("2026-10-09T20:30:00Z"), later.end)
        assertEquals(auckland, later.startZone)
        assertEquals(auckland, later.endZone)
    }

    @Test
    fun `the form keeps what it cannot show`() {
        val edited = form(event()).copy(title = "  Renamed  ", description = "new words").toEdited()

        assertEquals("Renamed", edited.title)
        assertEquals("new words", edited.description)
        assertEquals("saturday-jam", edited.series)
        assertEquals("https://example.org/listing", edited.source)
        assertEquals(SpotEvent.STATUS_CANCELLED, edited.status)
        assertEquals("rain", edited.statusReason)
        assertEquals("a summary", edited.summary)
        assertEquals("30580:${"b".repeat(64)}:osm:way:1", edited.spotAddress)
        assertEquals("gcpvj0du", edited.geohash)
        assertEquals("made-up-topic", edited.topic, "a topic outside the chips is not the form's to drop")
        assertEquals(event().id, edited.id)
        assertEquals(event().address, edited.address)
    }

    @Test
    fun `the first link is the form's, and the others are kept`() {
        val state = form(event())
        assertEquals("https://example.org/a", state.url)

        assertEquals(
            listOf("https://example.org/new", "https://example.org/b"),
            state.copy(url = "https://example.org/new").toEdited().urls,
        )
        assertEquals(listOf("https://example.org/b"), state.copy(url = "").toEdited().urls)
    }

    @Test
    fun `a changed price keeps its currency and the prices after it`() {
        val state = form(event())
        assertEquals("5", state.priceAmount)

        val edited = state.copy(priceAmount = "7").toEdited()

        assertEquals(listOf(SpotPrice("Entry", "7", "EUR", "cash"), SpotPrice("Spectator", "0")), edited.prices)
        assertEquals(listOf(SpotPrice("Spectator", "0")), state.copy(priceAmount = "").toEdited().prices)
    }

    @Test
    fun `chips change what they show and leave what they cannot show`() {
        val edited = form(event()).copy(
            sports = setOf("made-up-sport", "scooter"),
            audiences = setOf("made-up-audience", "women"),
        ).toEdited()

        assertEquals(listOf("scooter", "made-up-sport"), edited.sports)
        assertEquals(listOf("women", "made-up-audience"), edited.audiences)
    }

    @Test
    fun `the picture is kept, replaced or removed`() {
        val state = form(event())
        assertEquals("https://blossom.example/pic", state.copy().toEdited().image, "kept")
        assertEquals(
            "https://blossom.example/pic",
            state.copy(imagePath = "/cache/new.jpg").toEdited().image,
            "replaced: the old url stands until the upload swaps it",
        )
        assertNull(state.copy(imageRemoved = true).toEdited().image, "removed")
    }

    @Test
    fun `changing the place takes the new spot's, and leaves the spot's own tag when it did not change`() {
        val state = form(event())
        assertTrue(state.copy(spotChanged = false).toEdited().spotId == "osm:way:1")

        val cleared = state.copy(spotChanged = true, spot = null, coarseGeohash = "gcpvj0dv").toEdited()

        assertNull(cleared.spotId)
        assertNull(cleared.spotAddress)
        assertEquals("gcpvj0dv", cleared.geohash)
    }

    @Test
    fun `an event with no spot opens with its cell as the place`() {
        val state = form(event().copy(spotId = null, spotAddress = null))

        assertEquals("gcpvj0du", state.coarseGeohash)
        assertEquals("gcpvj0du", state.toEdited().geohash)
    }

    @Test
    fun `an event opened for editing can be saved as it is`() {
        for (whenIs in listOf(dated(null), timed)) {
            assertTrue(form(event(whenIs)).copy(loading = false).canSave)
        }
        assertFalse(form(event()).copy(title = " ").canSave)
    }

    /** 2026-10-10 06:00 to 2026-10-13 18:00 in Auckland: a three-day camp. */
    private val camp = EventWhen.AtTimes(
        start = Instant.parse("2026-10-09T17:00:00Z"),
        end = Instant.parse("2026-10-13T05:00:00Z"),
        startZone = auckland,
        endZone = auckland,
    )

    @Test
    fun `a multi-day timed event keeps its length when its start time is edited`() {
        val state = form(event(camp))
        assertEquals("18:00", state.endTime)

        val edited = state.copy(startTime = "07:00").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-09T18:00:00Z"), edited.start)
        assertEquals(Instant.parse("2026-10-13T05:00:00Z"), edited.end, "still ends on the 13th at 18:00")
    }

    @Test
    fun `moving a multi-day event's start clock past its end clock does not add a day`() {
        val edited = form(event(camp)).copy(startTime = "19:00").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-13T05:00:00Z"), edited.end, "still the 13th at 18:00, not the 14th")
    }

    @Test
    fun `a multi-day timed event moved to a new date keeps its length`() {
        val edited = form(event(camp)).copy(date = "2026-10-17").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-16T17:00:00Z"), edited.start)
        assertEquals(Instant.parse("2026-10-20T05:00:00Z"), edited.end, "three days on, at the same end time")
    }

    @Test
    fun `an overnight event still ends the next day when its end is before its start`() {
        val overnight = EventWhen.AtTimes(
            start = Instant.parse("2026-10-10T09:00:00Z"), // 22:00 Auckland on the 10th
            end = Instant.parse("2026-10-10T14:00:00Z"), // 03:00 on the 11th
            startZone = auckland,
            endZone = auckland,
        )

        val edited = form(event(overnight)).copy(date = "2026-10-17").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-17T14:00:00Z"), edited.end)
    }

    @Test
    fun `a Saturday to Sunday event keeps its next-day end when its end clock is after its start clock`() {
        val weekend = EventWhen.AtTimes(
            start = Instant.parse("2026-10-09T21:00:00Z"), // Sat 10:00 Auckland
            end = Instant.parse("2026-10-11T05:00:00Z"), // Sun 18:00
            startZone = auckland,
            endZone = auckland,
        )

        val edited = form(event(weekend)).copy(startTime = "11:00").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-09T22:00:00Z"), edited.start)
        assertEquals(Instant.parse("2026-10-11T05:00:00Z"), edited.end, "still Sunday 18:00, not Saturday")
    }

    @Test
    fun `shortening an overnight session does not add a day`() {
        val overnight = EventWhen.AtTimes(
            start = Instant.parse("2026-10-10T09:00:00Z"), // 22:00 Auckland on the 10th
            end = Instant.parse("2026-10-10T14:00:00Z"), // 03:00 on the 11th
            startZone = auckland,
            endZone = auckland,
        )

        val edited = form(event(overnight)).copy(endTime = "23:30").toEdited().whenIs as EventWhen.AtTimes

        assertEquals(Instant.parse("2026-10-10T10:30:00Z"), edited.end, "23:30 the same night, not the next")
    }
}
