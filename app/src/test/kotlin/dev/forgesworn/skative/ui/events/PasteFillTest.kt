package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.PastedEvent
import dev.forgesworn.skative.core.PriceGuess
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.protocol.SkativeEvent
import dev.forgesworn.skative.social.EventWire
import dev.forgesworn.skative.core.EventWhen
import java.time.LocalDate
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What "Fill in from the link" does to the form (§18f door 1): fill what is
 * empty or still a pre-fill, and never overwrite what the rider typed.
 */
class PasteFillTest {

    private val blank = AddEventUiState(loading = false)

    private val wick = Spot(id = "wick", name = "Wick Bowl", latitude = 51.5448, longitude = -0.0203, description = "Hackney Wick, London")

    private fun page(
        title: String? = "Scooter Jam",
        date: LocalDate? = LocalDate.of(2026, 11, 14),
        start: LocalTime? = LocalTime.of(10, 0),
        endDate: LocalDate? = LocalDate.of(2026, 11, 14),
        end: LocalTime? = LocalTime.of(16, 30),
        place: String? = "Wick Bowl",
        lat: Double? = 51.5448,
        lon: Double? = -0.0203,
        price: PriceGuess? = PriceGuess(false, "12.50", "GBP"),
        description: String? = "Bring a helmet.",
        url: String = "https://example.org/e/1",
        source: PastedEvent.Source = PastedEvent.Source.EVENT_DATA,
    ) = PastedEvent(
        title = title, startDate = date, startTime = start, endDate = endDate, endTime = end,
        placeName = place, lat = lat, lon = lon, price = price, description = description, url = url, source = source,
    )

    @Test
    fun `an empty form is filled from the page`() {
        val s = blank.copy(date = nextSaturday().toString()).filledFrom(page(), listOf(wick))
        assertEquals("Scooter Jam", s.title)
        assertEquals("2026-11-14", s.date)
        assertTrue(s.timed)
        assertEquals("10:00", s.startTime)
        assertEquals("16:30", s.endTime)
        assertEquals("", s.priceLabel)
        assertEquals("12.50", s.priceAmount)
        assertEquals("https://example.org/e/1", s.url)
        assertEquals("Bring a helmet.", s.description)
        assertEquals(PasteResult.FILLED, s.pasteResult)
        assertTrue(s.canSave)
    }

    @Test
    fun `what the rider typed is never overwritten`() {
        val typed = blank.copy(
            title = "My own title",
            date = "2026-12-01",
            url = "https://mine.example/",
            description = "my words",
            priceLabel = "Entry",
            priceAmount = "3",
            timed = true,
            startTime = "09:00",
            endTime = "11:00",
            spotQuery = "typed place",
        )
        val s = typed.filledFrom(page(), listOf(wick))
        assertEquals("My own title", s.title)
        assertEquals("2026-12-01", s.date)
        assertEquals("https://mine.example/", s.url)
        assertEquals("my words", s.description)
        assertEquals("Entry", s.priceLabel)
        assertEquals("3", s.priceAmount)
        // The page's clock is for the page's day, which the rider did not choose.
        assertEquals("09:00", s.startTime)
        assertEquals("11:00", s.endTime)
        assertEquals("typed place", s.spotQuery)
        assertTrue(s.filled.none { it != Filled.COARSE })
    }

    @Test
    fun `a rider's own date keeps their own day and gets none of the page's clock`() {
        val s = blank.copy(date = "2026-12-01").filledFrom(page(), listOf(wick))
        assertEquals("2026-12-01", s.date)
        assertFalse(s.timed)
        assertEquals("", s.startTime)
        assertEquals("", s.lastDate)
    }

    @Test
    fun `a second paste replaces an earlier pre-fill but not an edit made since`() {
        val first = blank.copy(date = nextSaturday().toString()).filledFrom(page(), listOf(wick))
        val second = first.copy(
            // The rider retitled it and retyped the end time after the first paste.
            title = "Renamed",
            filled = first.filled - Filled.TITLE - Filled.END_TIME,
            endTime = "17:00",
        ).filledFrom(page(title = "Other page", start = LocalTime.of(11, 0), end = LocalTime.of(15, 0), description = "New text"), listOf(wick))
        assertEquals("Renamed", second.title)
        // The pair goes in together or not at all: the rider's own end stays, and so does the start beside it.
        assertEquals("17:00", second.endTime)
        assertEquals("10:00", second.startTime)
        assertEquals("New text", second.description)
    }

    @Test
    fun `a stale pre-fill goes when the next page has nothing for it`() {
        val first = blank.copy(date = nextSaturday().toString()).filledFrom(page(), listOf(wick))
        val second = first.filledFrom(page(end = null, price = null), listOf(wick))
        assertEquals("", second.endTime)
        assertEquals("10:00", second.startTime)
    }

    @Test
    fun `a date-only page keeps the form all-day and fills the last day`() {
        val s = blank.copy(date = nextSaturday().toString())
            .filledFrom(page(start = null, end = null, endDate = LocalDate.of(2026, 11, 16)), listOf(wick))
        assertFalse(s.timed)
        assertEquals("2026-11-14", s.date)
        assertEquals("2026-11-16", s.lastDate)
    }

    @Test
    fun `a multi-day run with clocks is shown as days`() {
        val s = blank.copy(date = nextSaturday().toString())
            .filledFrom(page(endDate = LocalDate.of(2026, 11, 16), end = LocalTime.of(18, 0)), listOf(wick))
        assertFalse(s.timed)
        assertEquals("2026-11-16", s.lastDate)
    }

    @Test
    fun `a session that runs past midnight keeps its early end clock`() {
        val s = blank.copy(date = nextSaturday().toString())
            .filledFrom(page(start = LocalTime.of(21, 0), endDate = LocalDate.of(2026, 11, 15), end = LocalTime.of(1, 0)), listOf(wick))
        assertTrue(s.timed)
        assertEquals("21:00", s.startTime)
        assertEquals("01:00", s.endTime)
    }

    @Test
    fun `an end that the form would refuse is left out`() {
        val s = blank.copy(date = nextSaturday().toString()).filledFrom(page(end = LocalTime.of(10, 0)), listOf(wick))
        assertEquals("10:00", s.startTime)
        assertEquals("", s.endTime)
        assertTrue(s.canSave)
    }

    @Test
    fun `the default Saturday counts as empty for a new event and not for an edit`() {
        val saturday = nextSaturday().toString()
        assertEquals("2026-11-14", blank.copy(date = saturday).filledFrom(page(), emptyList()).date)
        val existing = SpotEvent(
            address = "31922:${"a".repeat(64)}:jam", id = "jam", authorPubkey = "a".repeat(64), title = "Old",
            whenIs = EventWhen.OnDates(LocalDate.parse(saturday), null),
        )
        val editing = blank.copy(date = saturday, editing = existing)
        assertEquals(saturday, editing.filledFrom(page(), emptyList()).date)
    }

    @Test
    fun `an edit of an all-day event takes no times, and a timed one only fills what is blank`() {
        val existing = SpotEvent(
            address = "31922:${"a".repeat(64)}:jam", id = "jam", authorPubkey = "a".repeat(64), title = "Old",
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 11, 14), null),
        )
        val allDay = blank.copy(title = "Old", date = "2026-11-14", editing = existing)
            .filledFrom(page(), emptyList())
        assertFalse(allDay.timed)
        assertEquals("", allDay.startTime)
        assertEquals("Old", allDay.title)

        val timedEdit = blank.copy(title = "Old", date = "2026-11-14", timed = true, startTime = "09:00", editing = existing)
            .filledFrom(page(), emptyList())
        // A start the rider has is a start; the page's end is not put beside it.
        assertEquals("09:00", timedEdit.startTime)
        assertEquals("", timedEdit.endTime)
        val emptyPair = blank.copy(title = "Old", date = "2026-11-14", timed = true, editing = existing)
            .filledFrom(page(), emptyList())
        assertEquals("10:00", emptyPair.startTime)
        assertEquals("16:30", emptyPair.endTime)
    }

    @Test
    fun `price goes into the amount for pounds, the label for other money, and free is Free`() {
        val gbp = blank.filledFrom(page(price = PriceGuess(false, "7.50", "GBP")), emptyList())
        assertEquals("7.50", gbp.priceAmount)
        assertEquals("GBP", gbp.priceCurrency)
        val eur = blank.filledFrom(page(price = PriceGuess(false, "10", "EUR")), emptyList())
        assertEquals("", eur.priceLabel)
        assertEquals("10", eur.priceAmount)
        assertEquals("EUR", eur.priceCurrency)
        val free = blank.filledFrom(page(price = PriceGuess(free = true)), emptyList())
        assertEquals("Free", free.priceLabel)
        assertEquals("0", free.priceAmount)
        // A page that says nothing about price leaves the price fields be.
        val none = blank.copy(priceAmount = "4").filledFrom(page(price = null), emptyList())
        assertEquals("4", none.priceAmount)
    }

    @Test
    fun `a euro price publishes as euros and round-trips the wire`() {
        val s = blank.copy(date = nextSaturday().toString()).filledFrom(page(price = PriceGuess(false, "10", "EUR")), emptyList())
        val draft = s.toDraft()
        assertEquals(listOf(SpotPrice("Entry", "10", "EUR")), draft.prices)
        val record = EventWire.toRecord(draft)
        val parsed = checkNotNull(SkativeEvent.parseTags(record.kind, record.toTags(), record.description))
        assertEquals(listOf(SpotPrice("Entry", "10", "EUR")), EventWire.toEvent(parsed, "a".repeat(64), createdAt = 1).prices)
    }

    @Test
    fun `clearing the amount puts the currency back to pounds`() {
        val euro = blank.copy(priceAmount = "10", priceCurrency = "EUR")
        assertEquals("EUR", euro.typingAmount("12").priceCurrency)
        assertEquals("GBP", euro.typingAmount("").priceCurrency)
    }

    @Test
    fun `a page with no price takes the last page's price away and a rider's price stays`() {
        val first = blank.copy(date = nextSaturday().toString()).filledFrom(page(price = PriceGuess(false, "10", "EUR")), emptyList())
        val second = first.filledFrom(page(price = null), emptyList())
        assertEquals("", second.priceAmount)
        assertEquals("GBP", second.priceCurrency)
        val typed = blank.copy(priceAmount = "4", priceCurrency = "GBP").filledFrom(page(price = null), emptyList())
        assertEquals("4", typed.priceAmount)
    }

    @Test
    fun `the page's end time is never put beside a start the rider typed`() {
        val s = blank.copy(date = "2026-11-14", timed = true, startTime = "20:00")
            .filledFrom(page(start = LocalTime.of(18, 0), end = LocalTime.of(19, 0)), emptyList())
        assertEquals("20:00", s.startTime)
        assertEquals("", s.endTime)
        val endTyped = blank.copy(date = "2026-11-14", timed = true, endTime = "22:00")
            .filledFrom(page(), emptyList())
        assertEquals("", endTyped.startTime)
        assertEquals("22:00", endTyped.endTime)
    }

    @Test
    fun `a date the rider chose is theirs even when it is next Saturday`() {
        val chosen = blank.copy(date = nextSaturday().toString(), dateTouched = true).filledFrom(page(), emptyList())
        assertEquals(nextSaturday().toString(), chosen.date)
    }

    @Test
    fun `an edit whose event names a spot is not given the page's place`() {
        val existing = SpotEvent(
            address = "31922:${"a".repeat(64)}:jam", id = "jam", authorPubkey = "a".repeat(64), title = "Old",
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 11, 14), null), spotId = "osm:way:9", geohash = "gcpvj0du",
        )
        // The directory on this phone does not have the spot, so the form holds no spot for it.
        val s = blank.copy(title = "Old", date = "2026-11-14", editing = existing).filledFrom(page(), listOf(wick))
        assertNull(s.coarseGeohash)
        assertNull(s.suggestedSpot)
        assertFalse(s.spotChanged)
    }

    @Test
    fun `a typed price label stops the price being filled at all`() {
        val s = blank.copy(priceLabel = "Under 16s").filledFrom(page(), emptyList())
        assertEquals("Under 16s", s.priceLabel)
        assertEquals("", s.priceAmount)
    }

    @Test
    fun `coordinates suggest the nearby spot and set the venue's own cell as the fallback`() {
        val s = blank.filledFrom(page(), listOf(wick))
        assertEquals("wick", s.suggestedSpot?.id)
        assertNull(s.spot, "the spot is never picked for the rider")
        assertEquals(Geohash.encode(51.5448, -0.0203, Geohash.SPOT_PRECISION), s.coarseGeohash)
        assertTrue(s.spotChanged)
        assertEquals("Wick Bowl", s.spotQuery)
        assertTrue(s.hasPlace)
    }

    @Test
    fun `a name with no coordinates suggests a spot and sets no cell`() {
        val s = blank.filledFrom(page(lat = null, lon = null), listOf(wick))
        assertEquals("wick", s.suggestedSpot?.id)
        assertNull(s.coarseGeohash)
        assertFalse(s.hasPlace)
    }

    @Test
    fun `no match with coordinates still gives the cell`() {
        val s = blank.filledFrom(page(place = "Nowhere Known", lat = 53.0, lon = -1.0), listOf(wick))
        assertNull(s.suggestedSpot)
        assertNotNull(s.coarseGeohash)
    }

    @Test
    fun `a place the rider already settled is left alone`() {
        val picked = blank.copy(spot = wick, spotQuery = "Wick Bowl").filledFrom(page(lat = 53.0, lon = -1.0, place = "Other"), listOf(wick))
        assertNull(picked.coarseGeohash)
        assertNull(picked.suggestedSpot)
        val preselected = blank.copy(spotPreselected = true).filledFrom(page(), listOf(wick))
        assertNull(preselected.coarseGeohash)
        assertNull(preselected.suggestedSpot)
        val celled = blank.copy(coarseGeohash = "gcpvj0du").filledFrom(page(), listOf(wick))
        assertEquals("gcpvj0du", celled.coarseGeohash)
    }

    @Test
    fun `a pre-filled cell is replaced by the next page's and not by one the rider chose`() {
        val first = blank.filledFrom(page(), listOf(wick))
        val second = first.filledFrom(page(lat = 53.0, lon = -1.0, place = "Elsewhere"), listOf(wick))
        assertEquals(Geohash.encode(53.0, -1.0, Geohash.SPOT_PRECISION), second.coarseGeohash)
        val chosen = first.copy(filled = first.filled - Filled.COARSE)
        assertEquals(first.coarseGeohash, chosen.filledFrom(page(lat = 53.0, lon = -1.0), listOf(wick)).coarseGeohash)
    }

    @Test
    fun `an online page has no place to fill`() {
        val s = blank.filledFrom(page(place = null, lat = null, lon = null), listOf(wick))
        assertNull(s.suggestedSpot)
        assertNull(s.coarseGeohash)
        assertEquals("", s.spotQuery)
    }

    @Test
    fun `open graph alone fills the title, the description and the link`() {
        val og = PastedEvent(title = "Friday Sessions", description = "Weekly.", url = "https://example.org/f", source = PastedEvent.Source.OPEN_GRAPH)
        val s = blank.copy(date = nextSaturday().toString()).filledFrom(og, listOf(wick))
        assertEquals("Friday Sessions", s.title)
        assertEquals("Weekly.", s.description)
        assertEquals("https://example.org/f", s.url)
        assertEquals(nextSaturday().toString(), s.date)
        assertEquals(PasteResult.TITLE_AND_DESCRIPTION_ONLY, s.pasteResult)

        val titleOnly = blank.filledFrom(og.copy(description = null), listOf(wick))
        assertEquals(PasteResult.TITLE_ONLY, titleOnly.pasteResult)
        val describedAlready = blank.copy(description = "typed").filledFrom(og, listOf(wick))
        assertEquals("typed", describedAlready.description)
        assertEquals(PasteResult.TITLE_ONLY, describedAlready.pasteResult)
    }
}
