package dev.forgesworn.skative.core

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The common subset of OSM `opening_hours` (decisions-v0.2 §12).
 *
 * The syntax is a whole grammar and this is not a parser for it. It handles
 * what a skatepark actually writes -- weekday ranges, a couple of time spans,
 * `24/7`, `off` -- and says "I do not know" about the rest rather than
 * guessing, because a wrong "Open now" sends somebody to a padlocked gate.
 */
class OpeningHoursTest {

    private val london = ZoneId.of("Europe/London")

    /** Monday 2026-09-07 at the given local time in London. */
    private fun monday(time: String): Instant = at("2026-09-07", time)

    private fun at(date: String, time: String): Instant =
        java.time.LocalDateTime.parse("${date}T$time").atZone(london).toInstant()

    @Test
    fun `a weekday range and a weekend list`() {
        val hours = OpeningHours.parse("Mo-Fr 10:00-22:00; Sa,Su 09:00-18:00")
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(monday("12:00"), london))
        assertEquals(false, hours.isOpenAt(monday("09:00"), london))
        // Saturday
        assertEquals(true, hours.isOpenAt(at("2026-09-12", "09:30"), london))
        assertEquals(false, hours.isOpenAt(at("2026-09-12", "19:00"), london))
    }

    @Test
    fun `weekends is Saturday and Sunday, not Wednesday`() {
        val hours = OpeningHours.parse("weekends 10:00-18:00")
        assertTrue(hours.understood)
        // Wednesday 2026-09-09.
        assertEquals(false, hours.isOpenAt(at("2026-09-09", "12:00"), london))
        assertEquals(true, hours.isOpenAt(at("2026-09-12", "12:00"), london))
        assertEquals(true, hours.isOpenAt(at("2026-09-13", "12:00"), london))
        // A word that only starts like a day is not one.
        assertFalse(OpeningHours.parse("wet days 10:00-18:00").understood)
    }

    @Test
    fun `24 by 7 is always open`() {
        val hours = OpeningHours.parse("24/7")
        assertEquals(true, hours.isOpenAt(monday("03:00"), london))
        assertEquals(listOf("Every day, all day"), hours.describe())
    }

    @Test
    fun `off is never open`() {
        val hours = OpeningHours.parse("off")
        assertTrue(hours.understood)
        assertEquals(false, hours.isOpenAt(monday("12:00"), london))
    }

    @Test
    fun `a public holiday rule is ignored rather than misread`() {
        val hours = OpeningHours.parse("Mo-Su 10:00-20:00; PH off")
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(monday("12:00"), london))
    }

    @Test
    fun `a month range narrows a rule to those months`() {
        val hours = OpeningHours.parse("Apr-Sep Mo-Su 09:00-20:00")
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(monday("10:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-01-05", "10:00"), london))
    }

    @Test
    fun `Thetford's seasonal timetable is open on a July evening and shut on a January one`() {
        // osm:way:351275497, verbatim from catalogue/spots/gb-osm.json. Dropping
        // the month selectors left `Oct-May Mo-Fr 08:00-19:30` overriding the
        // summer, so eight o'clock on a July Friday came back shut.
        val hours = OpeningHours.parse(
            "Apr-Sep Mo-Fr 08:00-21:30; Apr-Sep Sa-Su 08:00-17:30; " +
                "Oct-May Mo-Fr 08:00-19:30; Oct-May Sa-Su 08:00-17:30",
        )
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(at("2026-07-03", "20:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-01-02", "20:00"), london))
        // April and May are claimed by both seasons; OSM's later-rule-wins is
        // what settles it, and the later rule is the winter one.
        assertEquals(false, hours.isOpenAt(at("2026-04-03", "20:00"), london))
    }

    @Test
    fun `a winter written Oct-Mar wraps round the new year`() {
        // osm:way:559565725, Haydonleigh.
        val hours = OpeningHours.parse(
            "Apr-May Mo-Su 09:00-19:30; May-Sep Mo-Su 09:00-21:00; Oct-Mar Mo-Su 09:00-18:00",
        )
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(at("2026-07-03", "20:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-12-03", "20:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-02-03", "20:00"), london))
        assertEquals(true, hours.isOpenAt(at("2026-02-03", "17:00"), london))
    }

    @Test
    fun `a seasonal timetable says which months each line is for`() {
        val hours = OpeningHours.parse("Apr-Sep Mo-Su 09:00-20:00; Oct-Mar Mo-Su 10:00-16:00")
        assertEquals(
            listOf("Apr–Sep Mon–Sun 09:00–20:00", "Oct–Mar Mon–Sun 10:00–16:00"),
            hours.describe(),
        )
    }

    @Test
    fun `a timetable with no seasons in it keeps its plain week`() {
        val hours = OpeningHours.parse("Mo-Fr 10:00-22:00")
        assertTrue(hours.monthSpans.isEmpty())
        assertEquals(listOf("Mon–Fri 10:00–22:00", "Sat–Sun closed"), hours.describe())
    }

    @Test
    fun `two spans in one day, with a lunch break between them`() {
        val hours = OpeningHours.parse("Mo-Fr 10:00-12:00,14:00-18:00")
        assertEquals(true, hours.isOpenAt(monday("11:00"), london))
        assertEquals(false, hours.isOpenAt(monday("13:00"), london))
        assertEquals(true, hours.isOpenAt(monday("15:00"), london))
    }

    @Test
    fun `a span that crosses midnight stays open after it`() {
        val hours = OpeningHours.parse("Fr 20:00-02:00")
        // Friday night
        assertEquals(true, hours.isOpenAt(at("2026-09-11", "23:00"), london))
        // Saturday, small hours: still Friday's session
        assertEquals(true, hours.isOpenAt(at("2026-09-12", "01:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-09-12", "03:00"), london))
    }

    @Test
    fun `a later rule closes a day an earlier one opened`() {
        val hours = OpeningHours.parse("Mo-Su 10:00-20:00; Tu off")
        assertEquals(true, hours.isOpenAt(monday("12:00"), london))
        assertEquals(false, hours.isOpenAt(at("2026-09-08", "12:00"), london))
    }

    @Test
    fun `times with no days at all apply to every day`() {
        val hours = OpeningHours.parse("09:00-17:00")
        assertEquals(true, hours.isOpenAt(monday("10:00"), london))
        assertEquals(true, hours.isOpenAt(at("2026-09-13", "10:00"), london))
    }

    @Test
    fun `syntax this build does not know says so rather than guessing`() {
        val hours = OpeningHours.parse("Mo-Fr 10:00+; Su[1] 09:00-12:00 open \"ring the bell\"")
        assertFalse(hours.understood)
        assertNull(hours.isOpenAt(monday("11:00"), london))
        assertEquals(listOf("Mo-Fr 10:00+; Su[1] 09:00-12:00 open \"ring the bell\""), hours.describe())
    }

    @Test
    fun `an empty string is not opening hours at all`() {
        val hours = OpeningHours.parse("  ")
        assertFalse(hours.understood)
        assertNull(hours.isOpenAt(monday("11:00"), london))
        assertEquals(emptyList(), hours.describe())
    }

    @Test
    fun `the weekly list groups the days that share a time`() {
        val hours = OpeningHours.parse("Mo-Fr 10:00-22:00; Sa,Su 09:00-18:00")
        assertEquals(
            listOf("Mon–Fri 10:00–22:00", "Sat–Sun 09:00–18:00"),
            hours.describe(),
        )
    }

    @Test
    fun `a day nothing opens is listed as closed`() {
        val hours = OpeningHours.parse("Mo-Sa 10:00-18:00")
        assertEquals(listOf("Mon–Sat 10:00–18:00", "Sun closed"), hours.describe())
    }

    @Test
    fun `case and spacing do not decide whether a park is open`() {
        val hours = OpeningHours.parse("mo-fr  10:00 - 22:00")
        assertTrue(hours.understood)
        assertEquals(true, hours.isOpenAt(monday("12:00"), london))
    }
}
