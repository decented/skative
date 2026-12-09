package dev.forgesworn.skative.core

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When an event happens, which day it is listed under, and when it stops
 * being something to turn up to (decisions-v0.2 §13).
 *
 * NIP-52's split between date-based and time-based events is not a detail the
 * app may flatten. A jam "on Saturday" is on Saturday wherever the reader is;
 * a session "18:00-20:00" is an instant, and a rider reading it in Spain must
 * see 19:00. Everything here is about keeping those two apart while still
 * being able to sort and group them in one list.
 */
class SpotEventsTest {

    private val london = ZoneId.of("Europe/London")
    private val madrid = ZoneId.of("Europe/Madrid")

    private fun onDate(start: String, end: String? = null) =
        EventWhen.OnDates(LocalDate.parse(start), end?.let { LocalDate.parse(it) })

    /** 2026-09-12 18:00 London = 17:00 UTC. */
    private val saturdayEvening = Instant.parse("2026-09-12T17:00:00Z")

    @Test
    fun `a date-based event is on its date in every zone`() {
        val jam = onDate("2026-09-12")
        assertEquals(LocalDate.of(2026, 9, 12), EventTimes.listedOn(jam, london))
        assertEquals(LocalDate.of(2026, 9, 12), EventTimes.listedOn(jam, madrid))
    }

    @Test
    fun `a time-based event is listed on the reader's own day`() {
        // 23:30 UTC on the 12th is already the 13th in Madrid.
        val late = EventWhen.AtTimes(Instant.parse("2026-09-12T23:30:00Z"), null)
        assertEquals(LocalDate.of(2026, 9, 13), EventTimes.listedOn(late, madrid))
        assertEquals(LocalDate.of(2026, 9, 13), EventTimes.listedOn(late, london))
        assertEquals(LocalDate.of(2026, 9, 12), EventTimes.listedOn(late, ZoneId.of("UTC")))
    }

    @Test
    fun `a date-based event stays upcoming until the end of its last day`() {
        val jam = onDate("2026-09-12")
        val duringSaturday = Instant.parse("2026-09-12T19:00:00Z")
        assertFalse(EventTimes.isPast(jam, duringSaturday, london))
        assertTrue(EventTimes.isPast(jam, Instant.parse("2026-09-13T06:00:00Z"), london))
    }

    @Test
    fun `a multi-day event runs to the end of the day before its exclusive end`() {
        // NIP-52's `end` is exclusive: 12th to 14th is the 12th and the 13th.
        val weekend = onDate("2026-09-12", "2026-09-14")
        assertFalse(EventTimes.isPast(weekend, Instant.parse("2026-09-13T20:00:00Z"), london))
        assertTrue(EventTimes.isPast(weekend, Instant.parse("2026-09-14T08:00:00Z"), london))
    }

    @Test
    fun `a timed multi-day event is on every day it runs, an overnight session on one`() {
        val comp = EventWhen.AtTimes(Instant.parse("2026-09-11T09:00:00Z"), Instant.parse("2026-09-13T17:00:00Z"))
        assertEquals(LocalDate.of(2026, 9, 13), EventTimes.lastDay(comp, london))
        assertEquals(3, EventTimes.daysListedOn(comp, london).size)
        val overnight = EventWhen.AtTimes(Instant.parse("2026-09-11T20:00:00Z"), Instant.parse("2026-09-12T00:30:00Z"))
        assertEquals(LocalDate.of(2026, 9, 11), EventTimes.lastDay(overnight, london))
    }

    @Test
    fun `a time-based event with an end is upcoming until that end`() {
        val session = EventWhen.AtTimes(saturdayEvening, saturdayEvening.plusSeconds(7_200))
        assertFalse(EventTimes.isPast(session, saturdayEvening.plusSeconds(3_600), london))
        assertTrue(EventTimes.isPast(session, saturdayEvening.plusSeconds(7_201), london))
    }

    @Test
    fun `a time-based event with no end stops being upcoming a couple of hours after it starts`() {
        val session = EventWhen.AtTimes(saturdayEvening, null)
        assertFalse(EventTimes.isPast(session, saturdayEvening.plusSeconds(60), london))
        assertTrue(
            EventTimes.isPast(session, saturdayEvening.plusSeconds(EventTimes.OPEN_ENDED_SECONDS + 1), london),
            "an open-ended event that never expires would sit at the top of the list forever",
        )
    }

    @Test
    fun `the sort key orders the two kinds against each other`() {
        val saturdayJam = onDate("2026-09-12")
        val fridaySession = EventWhen.AtTimes(Instant.parse("2026-09-11T17:00:00Z"), null)
        val sundayJam = onDate("2026-09-13")
        val ordered = listOf(sundayJam, saturdayJam, fridaySession).sortedBy { EventTimes.sortKey(it) }
        assertEquals(listOf(fridaySession, saturdayJam, sundayJam), ordered)
    }

    @Test
    fun `a date reads as a date and a time reads in the reader's own zone`() {
        assertEquals("Sat 12 Sep 2026", EventTimes.render(onDate("2026-09-12"), london))
        assertEquals(
            "Sat 12 Sep 2026, 18:00",
            EventTimes.render(EventWhen.AtTimes(saturdayEvening, null), london),
        )
        assertEquals(
            "Sat 12 Sep 2026, 19:00",
            EventTimes.render(EventWhen.AtTimes(saturdayEvening, null), madrid),
            "a time-based event is an instant, so a reader in Madrid sees their own clock",
        )
        assertEquals(
            "Sat 12 Sep 2026, 18:00–20:00",
            EventTimes.render(EventWhen.AtTimes(saturdayEvening, saturdayEvening.plusSeconds(7_200)), london),
        )
        assertEquals(
            "Sat 12 – Sun 13 Sep 2026",
            EventTimes.render(onDate("2026-09-12", "2026-09-14"), london),
        )
    }

    @Test
    fun `an event that runs past midnight names both days`() {
        val start = Instant.parse("2026-09-12T21:00:00Z")
        assertEquals(
            "Sat 12 Sep 2026, 22:00 – Sun 13 Sep 2026, 01:00",
            EventTimes.render(EventWhen.AtTimes(start, start.plusSeconds(10_800)), london),
        )
    }

    // ---- §35 session 3: what "Add to calendar" hands the phone's own app --

    @Test
    fun `a one-day date-based event inserts as all day, midnight UTC to midnight the next day`() {
        val insert = EventTimes.calendarInsert(onDate("2026-09-12"))

        assertTrue(insert.allDay)
        assertEquals(Instant.parse("2026-09-12T00:00:00Z").toEpochMilli(), insert.startMillis)
        assertEquals(Instant.parse("2026-09-13T00:00:00Z").toEpochMilli(), insert.endMillis)
    }

    @Test
    fun `a multi-day date-based event keeps NIP-52's own exclusive end`() {
        val insert = EventTimes.calendarInsert(onDate("2026-09-12", "2026-09-14"))

        assertEquals(Instant.parse("2026-09-12T00:00:00Z").toEpochMilli(), insert.startMillis)
        assertEquals(Instant.parse("2026-09-14T00:00:00Z").toEpochMilli(), insert.endMillis)
    }

    @Test
    fun `a time-based event with an end keeps its own instants, not all day`() {
        val insert = EventTimes.calendarInsert(EventWhen.AtTimes(saturdayEvening, saturdayEvening.plusSeconds(7_200)))

        assertFalse(insert.allDay)
        assertEquals(saturdayEvening.toEpochMilli(), insert.startMillis)
        assertEquals(saturdayEvening.plusSeconds(7_200).toEpochMilli(), insert.endMillis)
    }

    @Test
    fun `an open-ended time-based event gets the same three hours "upcoming" already assumes`() {
        val insert = EventTimes.calendarInsert(EventWhen.AtTimes(saturdayEvening, null))

        assertEquals(saturdayEvening.plusSeconds(EventTimes.OPEN_ENDED_SECONDS).toEpochMilli(), insert.endMillis)
    }
}

/** Grouping the list the Events tab actually renders. */
class EventListingTest {

    private val london = ZoneId.of("Europe/London")
    private val now = Instant.parse("2026-09-10T12:00:00Z")

    private fun event(id: String, date: String, sport: String = "skate", type: String? = "jam") = SpotEvent(
        address = "31922:${"a".repeat(64)}:$id",
        id = id,
        authorPubkey = "a".repeat(64),
        title = id,
        whenIs = EventWhen.OnDates(LocalDate.parse(date)),
        type = type,
        sports = listOf(sport),
    )

    @Test
    fun `upcoming events group by the day they are on, in order`() {
        val listing = EventListing.of(
            listOf(event("c", "2026-09-14"), event("a", "2026-09-12"), event("b", "2026-09-12")),
            now,
            london,
        )
        assertEquals(
            listOf(LocalDate.of(2026, 9, 12), LocalDate.of(2026, 9, 14)),
            listing.upcoming.map { it.date },
        )
        assertEquals(listOf("a", "b"), listing.upcoming.first().events.map { it.title })
    }

    @Test
    fun `what has already happened is kept apart, newest first`() {
        val listing = EventListing.of(
            listOf(event("old", "2026-09-01"), event("older", "2026-08-01"), event("soon", "2026-09-12")),
            now,
            london,
        )
        assertEquals(listOf("soon"), listing.upcoming.flatMap { day -> day.events.map { it.title } })
        assertEquals(listOf("old", "older"), listing.past.map { it.title })
    }

    @Test
    fun `the chips filter on sport and type, and no chip means everything`() {
        val all = listOf(
            event("jam", "2026-09-12", sport = "scooter", type = "jam"),
            event("comp", "2026-09-13", sport = "skate", type = "comp"),
            event("untyped", "2026-09-14", sport = "bmx", type = null),
        )
        assertEquals(3, EventListing.filter(all, sports = emptySet(), types = emptySet()).size)
        assertEquals(listOf("jam"), EventListing.filter(all, setOf("scooter"), emptySet()).map { it.title })
        assertEquals(listOf("comp"), EventListing.filter(all, emptySet(), setOf("comp")).map { it.title })
        assertEquals(
            emptyList(),
            EventListing.filter(all, setOf("scooter"), setOf("comp")).map { it.title },
            "the chips are ANDed across kinds and ORed within one",
        )
    }

    @Test
    fun `an event that lists no sport survives a sport chip, the way a spot does`() {
        val vague = event("vague", "2026-09-12").copy(sports = emptyList())
        assertEquals(listOf("vague"), EventListing.filter(listOf(vague), setOf("bmx"), emptySet()).map { it.title })
    }

    @Test
    fun `an event with an unknown type is only hidden by a type chip, never by a sport one`() {
        val odd = event("odd", "2026-09-12", type = "workshop")
        assertEquals(emptyList(), EventListing.filter(listOf(odd), emptySet(), setOf("jam")).map { it.title })
        assertEquals(listOf("odd"), EventListing.filter(listOf(odd), emptySet(), emptySet()).map { it.title })
    }

    @Test
    fun `near me is a geohash prefix, the same one the subscription asks for`() {
        val here = event("here", "2026-09-12").copy(geohash = "gcpvj0du")
        val there = event("there", "2026-09-12").copy(geohash = "u10yf9p8")
        val nowhere = event("nowhere", "2026-09-12")
        val near = EventListing.near(listOf(here, there, nowhere), "gcpv")
        assertEquals(listOf("here"), near.map { it.title })
    }

    @Test
    fun `no location at all means near me cannot narrow anything, so it narrows nothing`() {
        val events = listOf(event("a", "2026-09-12"))
        assertEquals(events, EventListing.near(events, null))
    }
}

/**
 * The audience chips, the ranking inside a day, and "Elsewhere"
 * (decisions-v0.2 §18).
 */
class EventAudienceAndRankingTest {

    private val london = ZoneId.of("Europe/London")
    private val now = Instant.parse("2026-09-10T12:00:00Z")

    private fun event(
        id: String,
        author: String = "a".repeat(64),
        date: String = "2026-09-12",
        audiences: List<String> = emptyList(),
    ) = SpotEvent(
        address = "31922:$author:$id",
        id = id,
        authorPubkey = author,
        title = id,
        whenIs = EventWhen.OnDates(LocalDate.parse(date)),
        audiences = audiences,
        geohash = "gcpvj0du",
    )

    @Test
    fun `no audience chip means every event`() {
        val all = listOf(event("beginners", audiences = listOf("beginners")), event("untagged"))
        assertEquals(2, EventListing.filter(all, emptySet(), emptySet(), emptySet()).size)
    }

    @Test
    fun `an audience chip selects the events that said so`() {
        val all = listOf(
            event("night", audiences = listOf("women", "beginners")),
            event("comp", audiences = listOf("adults")),
        )
        assertEquals(
            listOf("night"),
            EventListing.filter(all, emptySet(), emptySet(), setOf("women")).map { it.title },
        )
    }

    @Test
    fun `an event that said nothing about who it is for is only a mixed one`() {
        val untagged = listOf(event("untagged"))
        assertEquals(
            listOf("untagged"),
            EventListing.filter(untagged, emptySet(), emptySet(), setOf("mixed")).map { it.title },
            "§18a: absent means unstated, and the app reads unstated as mixed",
        )
        assertEquals(
            emptyList(),
            EventListing.filter(untagged, emptySet(), emptySet(), setOf("beginners")).map { it.title },
            "a rider who ticked Beginners is asking for the sessions that said so",
        )
    }

    @Test
    fun `audience chips are ORed within the kind and ANDed against the others`() {
        val all = listOf(
            event("kids", audiences = listOf("kids")),
            event("women", audiences = listOf("women")),
            event("adults", audiences = listOf("adults")),
        )
        assertEquals(
            listOf("kids", "women"),
            EventListing.filter(all, emptySet(), emptySet(), setOf("kids", "women")).map { it.title },
        )
    }

    @Test
    fun `every audience in the vocabulary has its own label`() {
        assertEquals(
            listOf("Beginners", "Women & girls", "Adults", "Kids", "Mixed"),
            EventVocabulary.audiences.map { EventVocabulary.audienceLabel(it) },
        )
        assertEquals(5, EventVocabulary.audiences.toSet().size)
    }

    // ---- §18b: the order inside a day -------------------------------------

    private val owner = "0".repeat(63) + "1"
    private val friend = "0".repeat(63) + "2"
    private val calendar = "0".repeat(63) + "3"
    private val stranger = "0".repeat(63) + "4"

    @Test
    fun `inside a day it is the owner, then friends, then the calendar, then anyone`() {
        val events = listOf(
            event("stranger", author = stranger),
            event("calendar", author = calendar),
            event("friend", author = friend),
            event("official", author = owner).copy(official = true),
        )
        assertEquals(
            listOf("official", "friend", "calendar", "stranger"),
            EventRanking.order(
                events,
                friendPubkeys = setOf(friend),
                isCalendarKey = { it.equals(calendar, ignoreCase = true) },
            ).map { it.title },
        )
    }

    @Test
    fun `inside one group the earlier event still comes first`() {
        val events = listOf(
            event("later", author = stranger, date = "2026-09-13"),
            event("earlier", author = stranger, date = "2026-09-12"),
        )
        assertEquals(listOf("earlier", "later"), EventRanking.order(events).map { it.title })
    }

    @Test
    fun `told about no friends and no calendar key, everything ranks the same`() {
        val events = listOf(event("b", author = stranger), event("a", author = calendar))
        assertEquals(
            listOf("b", "a"),
            EventRanking.order(events).map { it.title },
            "the order is stable, so nothing moves when nothing outranks anything",
        )
    }

    @Test
    fun `the listing ranks each day rather than the whole list`() {
        val listing = EventListing.of(
            listOf(
                event("sat-stranger", author = stranger, date = "2026-09-12"),
                event("sun-official", author = owner, date = "2026-09-13").copy(official = true),
                event("sat-official", author = owner, date = "2026-09-12").copy(official = true),
            ),
            now,
            london,
        )
        assertEquals(
            listOf(listOf("sat-official", "sat-stranger"), listOf("sun-official")),
            listing.upcoming.map { day -> day.events.map { it.title } },
        )
    }

    // ---- §18d: the map's timeline window ------------------------------------

    @Test
    fun `a day window holds what is on that day`() {
        val events = listOf(
            event("friday", date = "2026-09-11"),
            event("saturday", date = "2026-09-12"),
        )
        assertEquals(
            listOf("saturday"),
            EventListing.window(events, LocalDate.of(2026, 9, 12), 1, london).map { it.title },
        )
    }

    @Test
    fun `a multi-day event is in the window on every day it covers`() {
        val weekend = event("weekend").copy(
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 11), LocalDate.of(2026, 9, 14)),
        )
        listOf("2026-09-11", "2026-09-12", "2026-09-13").forEach { day ->
            assertEquals(
                listOf("weekend"),
                EventListing.window(listOf(weekend), LocalDate.parse(day), 1, london).map { it.title },
                "a three-day comp is on on the Sunday as much as the Friday",
            )
        }
        assertEquals(
            emptyList(),
            EventListing.window(listOf(weekend), LocalDate.of(2026, 9, 14), 1, london).map { it.title },
            "NIP-52's end is exclusive",
        )
    }

    @Test
    fun `a timed event counts on the day it starts, in the reader's zone`() {
        // 22:30 UTC is 23:30 on the 11th in London and 00:30 on the 12th in
        // Madrid, which is the whole point of listing in the reader's zone.
        val late = event("late").copy(
            whenIs = EventWhen.AtTimes(Instant.parse("2026-09-11T22:30:00Z")),
        )
        assertEquals(1, EventListing.window(listOf(late), LocalDate.of(2026, 9, 11), 1, london).size)
        assertEquals(
            1,
            EventListing.window(listOf(late), LocalDate.of(2026, 9, 12), 1, ZoneId.of("Europe/Madrid")).size,
        )
    }

    @Test
    fun `a week window is seven days from the one selected`() {
        val events = (10..20).map { event("d$it", date = "2026-09-$it") }
        val week = EventListing.window(events, LocalDate.of(2026, 9, 12), 7, london).map { it.title }
        assertEquals((12..18).map { "d$it" }, week)
    }

    // ---- §18c: Elsewhere ---------------------------------------------------

    @Test
    fun `an event with no cell is Elsewhere, not nowhere`() {
        val placed = event("placed")
        val unplaced = event("unplaced").copy(geohash = null)
        val atASpot = event("at-a-spot").copy(geohash = null, spotId = "osm:way:1")
        val gone = event("gone", date = "2026-09-01").copy(geohash = null)

        assertEquals(
            listOf("at-a-spot", "unplaced"),
            EventListing.elsewhere(listOf(placed, unplaced, atASpot, gone), now, london)
                .map { it.title }
                .sorted(),
        )
        assertTrue(unplaced.unplaced)
        assertTrue(
            atASpot.unplaced,
            "near me is a geohash prefix, so an event with a spot but no cell is neither near nor elsewhere " +
                "unless this says so -- which is to say gone the moment the toggle goes on",
        )
        assertFalse(placed.unplaced)
    }

    @Test
    fun `an event that names a spot but no cell survives near me under Elsewhere`() {
        val atASpot = event("at-a-spot").copy(geohash = null, spotId = "osm:way:1")
        val here = event("here")
        val all = listOf(here, atASpot)

        assertEquals(listOf("here"), EventListing.near(all, "gcpv").map { it.title })
        assertEquals(listOf("at-a-spot"), EventListing.elsewhere(all, now, london).map { it.title })
    }
}

/** The month grid the Calendar view draws (decisions-v0.2 §18d). */
class EventMonthTest {

    private val london = ZoneId.of("Europe/London")
    private val september = YearMonth.of(2026, 9)

    private fun event(id: String, date: String, sports: List<String> = listOf("skate")) = SpotEvent(
        address = "31922:${"a".repeat(64)}:$id",
        id = id,
        authorPubkey = "a".repeat(64),
        title = id,
        whenIs = EventWhen.OnDates(LocalDate.parse(date)),
        sports = sports,
    )

    @Test
    fun `a month is whole weeks, Monday first, with the neighbours blanked out`() {
        // 1 September 2026 is a Tuesday, so the first row has one blank; the
        // 30th is a Wednesday, so the last has four.
        val weeks = EventMonth.weeks(september, emptyList(), london)
        assertTrue(weeks.all { it.size == 7 }, "every row is a week")
        assertEquals(5, weeks.size)
        assertEquals(listOf(true, false, false, false, false, false, false), weeks.first().map { it.blank })
        assertEquals(LocalDate.of(2026, 9, 1), weeks.first()[1].date)
        assertEquals(LocalDate.of(2026, 9, 30), weeks.last()[2].date)
        assertEquals(listOf(false, false, false, true, true, true, true), weeks.last().map { it.blank })
        assertEquals(30, weeks.flatten().count { !it.blank })
    }

    @Test
    fun `a month that starts on a Monday needs no leading blanks`() {
        val june = EventMonth.weeks(YearMonth.of(2026, 6), emptyList(), london)
        assertEquals(LocalDate.of(2026, 6, 1), june.first().first().date)
        assertTrue(june.first().none { it.blank })
    }

    @Test
    fun `February in a non-leap year is exactly four rows`() {
        // 1 February 2026 is a Sunday, so it is not the tidy case -- 2027's
        // February starts on a Monday and ends on a Sunday.
        val february = EventMonth.weeks(YearMonth.of(2027, 2), emptyList(), london)
        assertEquals(4, february.size, "a fixed six-row grid would draw two empty weeks")
        assertTrue(february.flatten().none { it.blank })
    }

    @Test
    fun `a day carries a dot per event, coloured by its first sport`() {
        val weeks = EventMonth.weeks(
            september,
            listOf(
                event("a", "2026-09-12", listOf("scooter")),
                event("b", "2026-09-12", listOf("bmx", "skate")),
                event("c", "2026-09-13", emptyList()),
            ),
            london,
        )
        val cells = weeks.flatten().associateBy { it.date }
        assertEquals(listOf("scooter", "bmx"), cells.getValue(LocalDate.of(2026, 9, 12)).dots)
        assertEquals(
            listOf<String?>(null),
            cells.getValue(LocalDate.of(2026, 9, 13)).dots,
            "an event that named no sport still gets a dot; it is still on that day",
        )
        assertEquals(emptyList(), cells.getValue(LocalDate.of(2026, 9, 14)).dots)
    }

    @Test
    fun `a busy day shows three dots and counts the rest`() {
        val busy = (1..7).map { event("e$it", "2026-09-12") }
        val cell = EventMonth.weeks(september, busy, london).flatten()
            .first { it.date == LocalDate.of(2026, 9, 12) }
        assertEquals(3, cell.dots.size)
        assertEquals(4, cell.more)
        assertEquals(7, cell.count)
    }

    @Test
    fun `a multi-day event puts a dot on every day it covers`() {
        val weekend = event("weekend", "2026-09-11").copy(
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 11), LocalDate.of(2026, 9, 14)),
        )
        val cells = EventMonth.weeks(september, listOf(weekend), london).flatten().associateBy { it.date }
        listOf(11, 12, 13).forEach { day ->
            assertEquals(
                1,
                cells.getValue(LocalDate.of(2026, 9, day)).count,
                "a Friday-to-Sunday comp with one dot on the Friday would read as a Friday comp",
            )
        }
        assertEquals(0, cells.getValue(LocalDate.of(2026, 9, 14)).count, "NIP-52's end is exclusive")
        assertEquals(0, cells.getValue(LocalDate.of(2026, 9, 10)).count)
    }

    @Test
    fun `an event running over a month boundary is drawn only on the days of the month shown`() {
        val long = event("long", "2026-08-28").copy(
            whenIs = EventWhen.OnDates(LocalDate.of(2026, 8, 28), LocalDate.of(2026, 10, 3)),
        )
        val cells = EventMonth.weeks(september, listOf(long), london).flatten().filter { !it.blank }
        assertEquals(30, cells.count { it.count == 1 }, "every day of September, and no more")
    }

    @Test
    fun `the grid names the month and its weekdays the way the rest of the app does`() {
        assertEquals("September 2026", EventMonth.title(september))
        assertEquals(7, EventMonth.WEEKDAY_INITIALS.size)
        assertEquals("M", EventMonth.WEEKDAY_INITIALS.first())
        assertEquals("S", EventMonth.WEEKDAY_INITIALS.last())
    }
}

/**
 * The one link a rider gets pointed at for an aggregated event (§18a): the
 * "Open <host>" button on the detail screen.
 */
class EventLinkTest {

    private fun event(source: String? = null, urls: List<String> = emptyList()) = SpotEvent(
        address = "31922:${"a".repeat(64)}:link",
        id = "link",
        authorPubkey = "a".repeat(64),
        title = "link",
        whenIs = EventWhen.OnDates(LocalDate.parse("2026-09-12")),
        urls = urls,
        source = source,
    )

    @Test
    fun `source wins when there is one`() {
        val listing = event(source = "https://rollersnakes.co.uk/events/1", urls = listOf("https://elsewhere.example"))
        assertEquals("https://rollersnakes.co.uk/events/1", EventLink.primary(listing))
    }

    @Test
    fun `no source falls back to the first url`() {
        val listing = event(source = null, urls = listOf("https://venue.example/a", "https://venue.example/b"))
        assertEquals("https://venue.example/a", EventLink.primary(listing))
    }

    @Test
    fun `neither a source nor a url means nothing to open`() {
        val listing = event(source = null, urls = emptyList())
        assertEquals(null, EventLink.primary(listing))
    }
}
