package dev.forgesworn.skative.core

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The weekly timetable, read for one day and for one sport (decisions-v0.2 §12). */
class SessionsTest {

    private fun session(weekday: Int, start: String, sports: List<String>, title: String = "") =
        SpotSession(title = title, sports = sports, weekday = weekday, start = start, end = "20:00")

    private val park = Spot(
        id = "a",
        name = "Rampworx",
        sessions = listOf(
            session(2, "18:00", listOf("scooter"), "Scooter night"),
            session(2, "10:00", listOf("skate", "bmx"), "Open session"),
            session(4, "18:00", emptyList(), "Everyone"),
        ),
    )

    /** Tuesday. */
    private val tuesday = LocalDate.parse("2026-09-08")

    @Test
    fun `today is the sessions for that weekday, earliest first`() {
        assertEquals(listOf("Open session", "Scooter night"), Sessions.today(park, tuesday).map { it.title })
    }

    @Test
    fun `a day with no sessions has none`() {
        assertTrue(Sessions.today(park, LocalDate.parse("2026-09-09")).isEmpty())
    }

    @Test
    fun `for a sport is the sessions that name it`() {
        assertEquals(listOf("Scooter night"), Sessions.forSport(park, "scooter", weekday = 2).map { it.title })
    }

    @Test
    fun `a session that names no sport is for everyone`() {
        assertEquals(listOf("Everyone"), Sessions.forSport(park, "bmx", weekday = 4).map { it.title })
    }

    @Test
    fun `a sport nobody runs that day has no sessions`() {
        assertTrue(Sessions.forSport(park, "bmx", weekday = 2).none { it.title == "Scooter night" })
    }

    @Test
    fun `a spot with no timetable answers with nothing rather than throwing`() {
        val bare = Spot(id = "b", name = "The bank behind Tesco")
        assertTrue(Sessions.today(bare, tuesday).isEmpty())
        assertTrue(Sessions.forSport(bare, "skate", weekday = 1).isEmpty())
    }
}
