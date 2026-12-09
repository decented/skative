package dev.forgesworn.skative.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Spots tab's filters (decisions-v0.2 §12). */
class SpotFiltersTest {

    private val london = ZoneId.of("Europe/London")

    /** Monday 2026-09-07, midday. */
    private val noonMonday: Instant = java.time.LocalDateTime.parse("2026-09-07T12:00").atZone(london).toInstant()
    private val monday: LocalDate = LocalDate.parse("2026-09-07")

    private val park = Spot(id = "park", name = "Wirksworth", kind = "park", sports = listOf("skate"))
    private val street = Spot(id = "street", name = "Southbank", kind = "street", sports = listOf("skate", "bmx"))
    private val shop = Spot(id = "shop", name = "Slam City", kind = "shop", sports = listOf("skate"), phone = "0207")
    private val indoor = Spot(
        id = "indoor",
        name = "Rampworx",
        kind = "indoor",
        indoor = true,
        sports = listOf("skate", "scooter"),
        hours = "Mo-Fr 10:00-22:00",
        prices = listOf(SpotPrice("Adult", "12.00", "GBP")),
        sessions = listOf(
            SpotSession(title = "Scooter night", sports = listOf("scooter"), weekday = 1, start = "18:00", end = "20:00"),
        ),
    )
    private val closedToday =
        Spot(id = "closed", name = "Bay Park", kind = "park", sports = listOf("skate"), hours = "Sa,Su 09:00-18:00")
    private val all = listOf(park, street, shop, indoor, closedToday)

    private fun apply(filter: SpotFilter) = SpotFilters.apply(all, filter, noonMonday, london, monday).map { it.id }

    @Test
    fun `no filter at all keeps everything`() {
        assertEquals(all.map { it.id }, apply(SpotFilter()))
    }

    @Test
    fun `parks are the parks and everything park-shaped, not the street or the shops`() {
        assertEquals(listOf("park", "indoor", "closed"), apply(SpotFilter(kinds = setOf(SpotKindGroup.PARKS))))
    }

    @Test
    fun `street is its own group`() {
        assertEquals(listOf("street"), apply(SpotFilter(kinds = setOf(SpotKindGroup.STREET))))
    }

    @Test
    fun `shops are their own group`() {
        assertEquals(listOf("shop"), apply(SpotFilter(kinds = setOf(SpotKindGroup.SHOPS))))
    }

    @Test
    fun `two kind groups are an or, not an and`() {
        assertEquals(
            listOf("street", "shop"),
            apply(SpotFilter(kinds = setOf(SpotKindGroup.STREET, SpotKindGroup.SHOPS))),
        )
    }

    @Test
    fun `a sport chip keeps the spots that serve it`() {
        assertEquals(listOf("indoor"), apply(SpotFilter(sports = setOf("scooter"))))
    }

    @Test
    fun `a spot that lists no sports is not excluded by a sport chip`() {
        val unknown = Spot(id = "unknown", name = "The bank behind Tesco", kind = "street")
        val kept = SpotFilters.apply(listOf(unknown), SpotFilter(sports = setOf("bmx")), noonMonday, london, monday)
        assertEquals(listOf("unknown"), kept.map { it.id })
    }

    @Test
    fun `indoor keeps the ones that say so`() {
        assertEquals(listOf("indoor"), apply(SpotFilter(indoor = true)))
    }

    @Test
    fun `open now keeps only what the hours say is open`() {
        assertEquals(listOf("indoor"), apply(SpotFilter(openNow = true)))
    }

    @Test
    fun `a spot with no hours is not claimed to be open`() {
        assertTrue("park" !in apply(SpotFilter(openNow = true)))
    }

    @Test
    fun `has prices keeps the ones that published one`() {
        assertEquals(listOf("indoor"), apply(SpotFilter(hasPrices = true)))
    }

    @Test
    fun `sessions today is today's weekday, not any day`() {
        assertEquals(listOf("indoor"), apply(SpotFilter(sessionsToday = true)))
        val tuesday = LocalDate.parse("2026-09-08")
        assertTrue(SpotFilters.apply(all, SpotFilter(sessionsToday = true), noonMonday, london, tuesday).isEmpty())
    }

    @Test
    fun `sessions today for a chosen sport is that sport's sessions`() {
        val forScooter = SpotFilter(sports = setOf("scooter"), sessionsToday = true)
        assertEquals(listOf("indoor"), apply(forScooter))
        val forBmx = SpotFilter(sports = setOf("bmx"), sessionsToday = true)
        assertTrue(apply(forBmx).isEmpty())
    }

    @Test
    fun `the toggles are an and, so an impossible combination is empty`() {
        assertTrue(apply(SpotFilter(kinds = setOf(SpotKindGroup.SHOPS), indoor = true)).isEmpty())
    }

    @Test
    fun `a filter with nothing set is not active, and one with anything set is`() {
        assertTrue(!SpotFilter().isActive)
        assertTrue(SpotFilter(indoor = true).isActive)
        assertTrue(SpotFilter(sports = setOf("skate")).isActive)
    }
}
