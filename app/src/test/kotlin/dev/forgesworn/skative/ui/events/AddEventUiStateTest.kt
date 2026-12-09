package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.protocol.SkativeEvent
import dev.forgesworn.skative.social.EventWire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the "Announce it" button will take (decisions-v0.2 §13).
 *
 * The form used to guard the date with a regex alone, which let "2026-13-45"
 * through to Save and then threw out of `LocalDate.parse` deep inside the
 * publish -- so the rider was shown the text of a Java exception. The fields
 * are pickers now, and this is the belt to that pair of braces: a value that
 * cannot be published must not be able to enable the button that publishes it.
 */
class AddEventUiStateTest {

    private val filled = AddEventUiState(loading = false, title = "Saturday jam", date = "2026-06-13")

    @Test
    fun `a title and a real date is enough`() {
        assertTrue(filled.canSave)
    }

    @Test
    fun `a date that no calendar has is refused`() {
        assertFalse(filled.copy(date = "2026-13-45").canSave, "month 13, day 45")
        assertFalse(filled.copy(date = "2026-02-30").canSave, "February the 30th")
        assertFalse(filled.copy(date = "13/06/2026").canSave, "the other way round is not this format")
        assertFalse(filled.copy(date = "").canSave, "the one field with no sensible blank")
    }

    @Test
    fun `a nameless event is refused`() {
        assertFalse(filled.copy(title = "   ").canSave)
    }

    @Test
    fun `a last day is optional, but gibberish in it is not`() {
        assertTrue(filled.copy(lastDate = "").canSave)
        assertTrue(filled.copy(lastDate = "2026-06-14").canSave)
        assertFalse(filled.copy(lastDate = "2026-02-31").canSave)
    }

    @Test
    fun `times are only checked once the event has them`() {
        val timed = filled.copy(timed = true)
        assertFalse(timed.canSave, "a timed event with no start time has nothing to publish")
        assertTrue(timed.copy(startTime = "10:00").canSave)
        assertTrue(timed.copy(startTime = "10:00", endTime = "16:30").canSave)
        assertFalse(timed.copy(startTime = "25:00").canSave, "there is no 25 o'clock")
        assertFalse(timed.copy(startTime = "10:00", endTime = "10:99").canSave)
        assertTrue(
            filled.copy(startTime = "25:00").canSave,
            "a whole-day event does not care what is in the time fields it is not showing",
        )
    }

    @Test
    fun `an end equal to the start is refused, not rolled to the next day`() {
        // P3, review round 6: `toDraft` only rolls an end to the next day
        // when it is not after the start, so 18:00 to 18:00 used to publish
        // a 24-hour event rather than the mistyped or blank end it almost
        // certainly is.
        val sameTime = filled.copy(timed = true, startTime = "18:00", endTime = "18:00")

        assertFalse(sameTime.canSave, "18:00 to 18:00 must not silently become a 24-hour event")
        assertTrue(filled.copy(timed = true, startTime = "18:00", endTime = "18:01").canSave)
        assertTrue(
            filled.copy(timed = true, startTime = "18:00", endTime = "17:59").canSave,
            "an end genuinely before the start (rolling past midnight) is still fine",
        )
    }

    @Test
    fun `a link has to be one`() {
        assertTrue(filled.copy(url = "").canSave, "no link is fine; the event is the point")
        assertTrue(filled.copy(url = "https://example.com/jam").canSave)
        assertTrue(filled.copy(url = "http://example.com").canSave)
        assertFalse(filled.copy(url = "example.com").canSave, "a bare domain is not a link a tap can follow")
        assertFalse(filled.copy(url = "javascript:alert(1)").canSave)
        assertFalse(filled.copy(url = "https://").canSave, "a scheme with no host behind it")
    }

    @Test
    fun `a save already in flight cannot be started again`() {
        assertFalse(filled.copy(saving = true).canSave)
    }

    // ---- §18d: where it is, and whether it reaches the map ----------------

    private val park = Spot(
        id = "spot-1",
        name = "Hyde Park",
        geohash = "gcw2j0mv",
        kind = SpotVocabulary.KIND_PARK,
        sports = listOf("skate"),
    )

    @Test
    fun `an event from the Events tab with nothing said about where carries no cell`() {
        assertNull(filled.geohash, "and that is precisely the gap: it is in the diary and nowhere else")
        assertFalse(filled.hasPlace)
        assertNull(filled.toDraft().geohash)
    }

    @Test
    fun `a spot from the directory puts the event on the map`() {
        val placed = filled.copy(spot = park)

        assertTrue(placed.hasPlace)
        assertEquals("gcw2j0mv", placed.geohash)
        val draft = placed.toDraft()
        assertEquals("gcw2j0mv", draft.geohash)
        assertEquals("spot-1", draft.spotId, "the spot is named as well as located")
    }

    /**
     * The fallback, for somewhere the directory has never heard of: the
     * rider's own coarse cell, which is enough to draw a pin and nothing more.
     */
    @Test
    fun `the coarse cell puts the event on the map when no spot fits`() {
        val here = filled.copy(coarseGeohash = "gcw2j0mv")

        assertTrue(here.hasPlace)
        val draft = here.toDraft()
        assertEquals("gcw2j0mv", draft.geohash)
        assertNull(draft.spotId, "a cell is not a park, and the event must not claim to be at one")
    }

    @Test
    fun `a spot wins over a cell, because it names the park as well as placing it`() {
        val both = filled.copy(spot = park, coarseGeohash = "u10hb")

        assertEquals("gcw2j0mv", both.geohash)
        assertEquals("gcw2j0mv", both.toDraft().geohash)
    }

    /**
     * A spot with no coordinate -- the bank behind the shops, entered by hand
     * before the directory knew it -- is still the right `spot` tag and still
     * no cell. The form says so rather than pretending it will show.
     */
    @Test
    fun `a spot with no coordinate still carries no cell`() {
        val vague = filled.copy(spot = park.copy(geohash = null, precision = 0))

        assertTrue(vague.hasPlace, "the rider has answered where; the directory just has no coordinate")
        assertNull(vague.geohash)
    }

    @Test
    fun `where is only asked when the screen that opened the form did not answer it`() {
        assertFalse(AddEventUiState().spotPreselected, "from the Events tab, nobody has said where")
        assertTrue(
            AddEventUiState(spot = park, spotPreselected = true).spotPreselected,
            "from a park's own page the question is already answered",
        )
    }

    @Test
    fun `a place is never a condition of announcing an event`() {
        assertTrue(filled.canSave, "anyone may put an event on (§13); the map is not a gate")
        assertTrue(filled.copy(spot = park).canSave)
    }

    // ---- §18a: who it is for ----------------------------------------------

    @Test
    fun `a new event says nothing about who it is for`() {
        assertTrue(
            AddEventUiState().audiences.isEmpty(),
            "unstated is the honest default: an event nobody has said is for beginners is not one",
        )
        assertTrue(filled.toDraft().audiences.isEmpty())
        assertTrue(filled.canSave, "the audience is optional, so it cannot hold up Announce it")
    }

    @Test
    fun `the audiences go out in the vocabulary's order, not the order they were tapped`() {
        val ticked = filled.copy(audiences = setOf("kids", "beginners"))
        assertEquals(
            listOf("beginners", "kids"),
            ticked.toDraft().audiences,
            "two hosts announcing the same night should publish the same tags",
        )
    }

    @Test
    fun `a word outside the vocabulary never reaches the wire from this form`() {
        val odd = filled.copy(audiences = setOf("beginners", "whoever"))
        assertEquals(listOf("beginners"), odd.toDraft().audiences)
    }

    @Test
    fun `the audiences a host ticked survive the round trip to a NIP-52 event and back`() {
        val event = filled.copy(audiences = setOf("women", "beginners")).toDraft()
        val record = EventWire.toRecord(event)
        assertEquals(listOf("beginners", "women"), record.audiences)

        val parsed = checkNotNull(SkativeEvent.parseTags(record.kind, record.toTags(), record.description))
        val back = EventWire.toEvent(parsed, "a".repeat(64), createdAt = 1)
        assertEquals(listOf("beginners", "women"), back.audiences)
    }

    @Test
    fun `an event with no audience carries no audience tag`() {
        val tags = EventWire.toRecord(filled.toDraft()).toTags()
        assertTrue(tags.none { it[0] == "audience" }, "absent means unstated, and unstated is not a tag")
    }
    // ---- weather (decisions-v0.2 §21b) ------------------------------------

    private fun park(kind: String) = Spot(id = "osm:way:1", name = "Oxhey", kind = kind, geohash = "gcptz1cy")

    @Test
    fun `a lesson at an outdoor spot defaults to weather dependent`() {
        val lesson = filled.copy(type = "lesson", spot = park(SpotVocabulary.KIND_PARK))
        assertTrue(lesson.suggestedWeatherDependent)
        assertTrue(lesson.weather)
        assertTrue(EventWire.toRecord(lesson.toDraft()).weatherDependent)
    }

    @Test
    fun `a lesson indoors, and a jam outdoors, default to off`() {
        // §21b defaults it on for what a coach publishes outdoors. A jam's
        // host has already thought about the forecast, and an indoor lesson
        // is not at the mercy of anything.
        assertFalse(filled.copy(type = "lesson", spot = park("indoor")).weather)
        assertFalse(filled.copy(type = "jam", spot = park(SpotVocabulary.KIND_PARK)).weather)
        assertFalse(filled.copy(type = "lesson", spot = null).weather, "an unknown spot is not a warning")
    }

    @Test
    fun `a lesson at a classic park that has a roof defaults to off`() {
        // Radlands, Northampton: `kind` = "classic", which §21b counts as
        // outdoors, and `indoor` = true, which is the field that actually
        // knows. A coach announcing a lesson there opened the form with the
        // switch already on and the card read "may be cancelled at short
        // notice" for a session under a roof.
        val radlands = park("classic").copy(name = "Radlands", indoor = true)
        assertFalse(filled.copy(type = "lesson", spot = radlands).suggestedWeatherDependent)
        assertFalse(filled.copy(type = "lesson", spot = radlands).weather)
        assertTrue(
            filled.copy(type = "lesson", spot = park("classic")).weather,
            "and a classic park with no roof still defaults on",
        )
    }

    @Test
    fun `once the rider has answered, the default stops guessing`() {
        val outdoors = filled.copy(type = "lesson", spot = park(SpotVocabulary.KIND_PARK))
        val turnedOff = outdoors.copy(weatherDependent = false, weatherTouched = true)
        assertFalse(turnedOff.weather, "a switch that keeps re-deciding for itself is one nobody trusts")
        assertFalse(EventWire.toRecord(turnedOff.toDraft()).weatherDependent)

        val turnedOn = filled.copy(type = "jam", weatherDependent = true, weatherTouched = true)
        assertTrue(turnedOn.weather)
    }

    @Test
    fun `the warning survives the round trip to a NIP-52 event and back`() {
        val event = filled.copy(type = "lesson", spot = park(SpotVocabulary.KIND_PARK)).toDraft()
        val record = EventWire.toRecord(event)
        val parsed = checkNotNull(SkativeEvent.parseTags(record.kind, record.toTags(), record.description))
        assertTrue(EventWire.toEvent(parsed, "a".repeat(64), createdAt = 1).weatherDependent)
    }

    @Test
    fun `an event that is not weather dependent carries no weather tag`() {
        val tags = EventWire.toRecord(filled.toDraft()).toTags()
        assertTrue(tags.none { it[0] == "weather" }, "an unsaid warning is not a warning")
    }

    // ---- workshops (decisions-v0.2 §22) -----------------------------------

    @Test
    fun `a topic is offered for a workshop and nothing else`() {
        assertTrue(filled.copy(type = "workshop").isWorkshop)
        assertFalse(filled.copy(type = "lesson").isWorkshop)
    }

    @Test
    fun `a workshop publishes its topic and its funder`() {
        val record = EventWire.toRecord(
            filled.copy(type = "workshop", topic = "engineering", fundedBy = " Sport England ").toDraft(),
        )
        assertEquals("engineering", record.topic)
        assertEquals("Sport England", record.fundedBy)
        assertEquals("workshop", record.type?.tagValue)
    }

    @Test
    fun `a topic picked and then abandoned is not published`() {
        // The type was changed after the chip was tapped. A jam filed under
        // "engineering" is a record nobody meant and a chip that lies.
        val record = EventWire.toRecord(filled.copy(type = "jam", topic = "engineering").toDraft())
        assertNull(record.topic)
        // A topic this build does not know cannot get in through the form
        // either: the chips are the vocabulary the form writes.
        assertNull(EventWire.toRecord(filled.copy(type = "workshop", topic = "printing").toDraft()).topic)
    }

    @Test
    fun `typing over the spot's name takes the Official mark with it`() {
        // The mark says this rider is a verified owner of *that* park. A rider
        // who owns one park, picks it, changes their mind and types the name
        // of another was announcing at the other one as Official.
        val unit23 = Spot(id = "spot-23", name = "Unit 23", kind = SpotVocabulary.KIND_PARK, geohash = "gcw2j0mv")
        val picked = filled.copy(spot = unit23, spotQuery = "Unit 23", official = true)

        val typing = picked.typingSpot("Rampworx")

        assertNull(typing.spot)
        assertEquals("Rampworx", typing.spotQuery)
        assertFalse(typing.official, "the Official mark belongs to the spot, not to the rider")
    }

    @Test
    fun `a workshop with no topic carries no topic tag`() {
        val tags = EventWire.toRecord(filled.copy(type = "workshop").toDraft()).toTags()
        assertTrue(tags.none { it[0] == "topic" }, "§22 leaves an uncertain topic absent rather than guessing")
    }

}
