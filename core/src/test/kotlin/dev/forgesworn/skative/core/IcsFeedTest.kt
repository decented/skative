package dev.forgesworn.skative.core

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The ICS feed a park publishes its sessions on (decisions-v0.2 §12).
 *
 * A calendar file is a stranger's file, so this reads the four properties the
 * app shows and drops everything it cannot make sense of rather than throwing
 * on a feed with one odd entry in it.
 */
class IcsFeedTest {

    private val feed = """
        BEGIN:VCALENDAR
        VERSION:2.0
        BEGIN:VEVENT
        UID:1@example.org
        SUMMARY:Scooter night
        DTSTART:20260908T180000Z
        DTEND:20260908T200000Z
        RRULE:FREQ=WEEKLY;BYDAY=TU
        END:VEVENT
        BEGIN:VEVENT
        UID:2@example.org
        SUMMARY:Jam
        DTSTART:20260912T100000Z
        DTEND:20260912T160000Z
        END:VEVENT
        END:VCALENDAR
    """.trimIndent().replace("\n", "\r\n")

    @Test
    fun `impossible dates are ignored without moving sessions to another day`() {
        for (badStart in listOf("20260229", "20260431T120000Z", "20260908T240000")) {
            val events = IcsFeed.parse(feed.replace("20260908T180000Z", badStart))
            assertEquals(listOf("Jam"), events.map { it.summary })
        }
    }

    @Test
    fun `every VEVENT with a start and a summary is read`() {
        val events = IcsFeed.parse(feed)
        assertEquals(listOf("Scooter night", "Jam"), events.map { it.summary })
    }

    @Test
    fun `a UTC timestamp is read as the instant it names`() {
        val event = IcsFeed.parse(feed).first()
        assertEquals(Instant.parse("2026-09-08T18:00:00Z"), event.start)
        assertEquals(Instant.parse("2026-09-08T20:00:00Z"), event.end)
    }

    @Test
    fun `a weekly rule repeats and anything else does not`() {
        val events = IcsFeed.parse(feed)
        assertTrue(events[0].repeatsWeekly)
        assertFalse(events[1].repeatsWeekly)
    }

    @Test
    fun `a folded line is unfolded before it is read`() {
        val folded = "BEGIN:VEVENT\r\nSUMMARY:Beginners' sessi\r\n on\r\nDTSTART:20260908T180000Z\r\nEND:VEVENT"
        assertEquals("Beginners' session", IcsFeed.parse(folded).single().summary)
    }

    @Test
    fun `a TZID start is read in that zone`() {
        val text = "BEGIN:VEVENT\r\nSUMMARY:Club\r\nDTSTART;TZID=Europe/London:20260908T180000\r\nEND:VEVENT"
        // 18:00 British Summer Time is 17:00 UTC.
        assertEquals(Instant.parse("2026-09-08T17:00:00Z"), IcsFeed.parse(text).single().start)
    }

    @Test
    fun `an all-day event is read as that day's start`() {
        val text = "BEGIN:VEVENT\r\nSUMMARY:Closed for resurfacing\r\nDTSTART;VALUE=DATE:20260908\r\nEND:VEVENT"
        assertEquals(Instant.parse("2026-09-08T00:00:00Z"), IcsFeed.parse(text).single().start)
    }

    @Test
    fun `an event with no start is not an event this can show`() {
        val text = "BEGIN:VEVENT\r\nSUMMARY:Someday\r\nEND:VEVENT"
        assertTrue(IcsFeed.parse(text).isEmpty())
    }

    @Test
    fun `an escaped comma and newline come back as themselves`() {
        val text = "BEGIN:VEVENT\r\nSUMMARY:Skate\\, scoot\\nand BMX\r\nDTSTART:20260908T180000Z\r\nEND:VEVENT"
        assertEquals("Skate, scoot\nand BMX", IcsFeed.parse(text).single().summary)
    }

    @Test
    fun `rubbish is an empty calendar, not an exception`() {
        assertTrue(IcsFeed.parse("<html>404</html>").isEmpty())
        assertTrue(IcsFeed.parse("").isEmpty())
    }

    @Test
    fun `upcoming expands a weekly event into its next occurrences`() {
        val events = IcsFeed.parse(feed)
        val upcoming = IcsFeed.upcoming(events, from = Instant.parse("2026-09-20T00:00:00Z"), limit = 3)
        assertEquals(
            listOf(
                Instant.parse("2026-09-22T18:00:00Z"),
                Instant.parse("2026-09-29T18:00:00Z"),
                Instant.parse("2026-10-06T18:00:00Z"),
            ),
            upcoming.map { it.start },
        )
    }

    @Test
    fun `upcoming leaves a one-off that has already happened behind`() {
        val events = IcsFeed.parse(feed)
        val upcoming = IcsFeed.upcoming(events, from = Instant.parse("2026-09-20T00:00:00Z"), limit = 5)
        assertTrue(upcoming.none { it.summary == "Jam" })
    }

    @Test
    fun `a long-running weekly session never reports a date in the past`() {
        // A leisure centre's timetable is published once and left. Walking
        // forward a week at a time from a DTSTART years ago ran out of guard
        // before it reached today, and then emitted occurrences that had
        // already happened -- so "next session" showed a date in 2019.
        // Fifteen years back, which is past the walk's own guard.
        val start = Instant.parse("2011-01-03T18:00:00Z")
        val from = Instant.parse("2026-09-07T09:00:00Z")
        val event = IcsEvent(
            summary = "Skate school",
            start = start,
            end = start.plusSeconds(3600),
            repeatsWeekly = true,
        )

        val next = IcsFeed.upcoming(listOf(event), from, limit = 3)

        assertEquals(3, next.size)
        next.forEach { assertTrue(!it.start.isBefore(from), "${it.start} is before $from") }
        // Still a Monday at 18:00, which is what walking in whole weeks means.
        assertEquals(Instant.parse("2026-09-07T18:00:00Z"), next.first().start)
    }

    @Test
    fun `an occurrence exactly at the cutoff still counts`() {
        val start = Instant.parse("2026-09-07T18:00:00Z")
        val event = IcsEvent(summary = "Jam", start = start, repeatsWeekly = true)
        assertEquals(start, IcsFeed.upcoming(listOf(event), start, limit = 1).single().start)
    }

    @Test
    fun `a weekly session that ended before the cutoff reports nothing`() {
        val start = Instant.parse("2019-01-07T18:00:00Z")
        val event = IcsEvent(
            summary = "Gone",
            start = start,
            repeatsWeekly = true,
            repeatsUntil = Instant.parse("2019-06-01T00:00:00Z"),
        )
        assertTrue(IcsFeed.upcoming(listOf(event), Instant.parse("2026-09-07T09:00:00Z")).isEmpty())
    }

    private fun weekly(rule: String, extra: String = ""): IcsEvent = IcsFeed.parse(
        "BEGIN:VEVENT\r\nSUMMARY:Club\r\nDTSTART;TZID=Europe/London:20261020T180000\r\n" +
            "RRULE:$rule\r\n$extra" + "END:VEVENT",
    ).single()

    @Test
    fun `a weekly session keeps its local clock across the clocks going back`() {
        // 18:00 BST on Tue 20 Oct is 17:00Z; after 25 Oct it is 18:00 GMT, 18:00Z.
        val next = IcsFeed.upcoming(listOf(weekly("FREQ=WEEKLY")), Instant.parse("2026-10-26T00:00:00Z"), limit = 1)
        assertEquals(Instant.parse("2026-10-27T18:00:00Z"), next.single().start)
    }

    @Test
    fun `interval, count, byday and exdate are honoured`() {
        val from = Instant.parse("2026-10-01T00:00:00Z")
        // Every other week.
        assertEquals(
            listOf("2026-10-20T17:00:00Z", "2026-11-03T18:00:00Z").map(Instant::parse),
            IcsFeed.upcoming(listOf(weekly("FREQ=WEEKLY;INTERVAL=2")), from, limit = 2).map { it.start },
        )
        // Tuesdays and Thursdays, three in all.
        assertEquals(
            listOf("2026-10-20T17:00:00Z", "2026-10-22T17:00:00Z", "2026-10-27T18:00:00Z").map(Instant::parse),
            IcsFeed.upcoming(listOf(weekly("FREQ=WEEKLY;BYDAY=TU,TH;COUNT=3")), from, limit = 10).map { it.start },
        )
        // The 27th is off.
        assertEquals(
            listOf("2026-10-20T17:00:00Z", "2026-11-03T18:00:00Z").map(Instant::parse),
            IcsFeed.upcoming(
                listOf(weekly("FREQ=WEEKLY", "EXDATE;TZID=Europe/London:20261027T180000\r\n")),
                from,
                limit = 2,
            ).map { it.start },
        )
        // A count already used up before the cutoff leaves nothing.
        assertTrue(
            IcsFeed.upcoming(listOf(weekly("FREQ=WEEKLY;COUNT=2")), Instant.parse("2026-11-01T00:00:00Z")).isEmpty(),
        )
    }
}
