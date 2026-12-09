package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The indoor-park, price, session and shop tags of decisions v0.2 §12
 * ("Shops", "Indoor parks, prices, sessions, ownership").
 *
 * A price and a session are pipe-joined scalars rather than JSON in a tag,
 * because a relay filter and a human reading `nostr-tool` both do better with
 * a flat value -- and because a record from a stranger has to survive one
 * malformed entry without losing the other five.
 */
class SkativeSpotExtrasTest {

    private fun tagsOf(spot: SkativeSpot, name: String): List<String> =
        spot.toTags().filter { it[0] == name }.map { it[1] }

    @Test
    fun `a price is label, amount and currency, pipe-joined and repeatable`() {
        val spot = SkativeSpot(
            id = "osm:way:1",
            name = "Rampworx",
            prices = listOf(
                SkativeSpot.Price("Under 18", "8.00", "GBP"),
                SkativeSpot.Price("Adult", "12.00", "GBP"),
            ),
        )
        assertEquals(listOf("Under 18|8.00|GBP", "Adult|12.00|GBP"), tagsOf(spot, "price"))
    }

    @Test
    fun `a session is weekday, start, end, sports and title`() {
        val spot = SkativeSpot(
            id = "osm:way:1",
            name = "Rampworx",
            sessions = listOf(
                SkativeSpot.Session(weekday = 2, start = "18:00", end = "20:00", sports = listOf("scooter", "skate"), title = "Scooter night"),
            ),
        )
        assertEquals(listOf("2|18:00|20:00|scooter,skate|Scooter night"), tagsOf(spot, "session"))
    }

    @Test
    fun `calendar, phone and brands ride as their own tags`() {
        val spot = SkativeSpot(
            id = "shop:1",
            name = "Slam City Skates",
            kind = SkativeSpot.KIND_SHOP,
            calendarUrl = "https://example.com/sessions.ics",
            phone = "+44 20 7478 0710",
            brands = "Vans, Independent",
        )
        assertEquals(listOf("https://example.com/sessions.ics"), tagsOf(spot, "calendar"))
        assertEquals(listOf("+44 20 7478 0710"), tagsOf(spot, "phone"))
        assertEquals(listOf("Vans, Independent"), tagsOf(spot, "brands"))
        assertEquals(listOf("shop"), tagsOf(spot, "kind"))
    }

    @Test
    fun `a record round-trips through its own tags`() {
        val spot = SkativeSpot(
            id = "osm:way:1",
            name = "Rampworx",
            kind = "indoor",
            indoor = true,
            prices = listOf(SkativeSpot.Price("Adult", "12.00", "GBP")),
            sessions = listOf(SkativeSpot.Session(3, "10:00", "12:00", listOf("bmx"), "BMX only")),
            calendarUrl = "https://example.com/f.ics",
            phone = "0151 000 0000",
            brands = "Vans",
        )
        val parsed = SkativeSpot.parseTags(spot.toTags(), spot.description)
        assertEquals(spot, parsed)
    }

    @Test
    fun `a malformed price or session is dropped and the rest of the record survives`() {
        val tags = listOf(
            listOf("d", "osm:way:1"),
            listOf("name", "Rampworx"),
            listOf("price", "Adult"),
            listOf("price", "Adult|12.00|GBP"),
            listOf("session", "9|18:00|20:00|skate|Nope"),
            listOf("session", "2|18:00|20:00|skate|Yes"),
            listOf("session", "2|6pm|20:00|skate|Nope"),
        )
        val parsed = SkativeSpot.parseTags(tags, "")!!
        assertEquals(listOf(SkativeSpot.Price("Adult", "12.00", "GBP")), parsed.prices)
        assertEquals(listOf(SkativeSpot.Session(2, "18:00", "20:00", listOf("skate"), "Yes")), parsed.sessions)
        assertEquals("Rampworx", parsed.name)
    }

    @Test
    fun `a pipe in a label cannot forge a second field`() {
        val encoded = SkativeSpot.Price("Adult|Under 18", "12.00", "GBP").encode()
        assertTrue(encoded.count { it == '|' } == 2, "a price encodes to exactly three fields, was $encoded")
        assertEquals("12.00", SkativeSpot.Price.parse(encoded)?.amount)
    }

    @Test
    fun `a session with no sports still parses`() {
        assertEquals(
            SkativeSpot.Session(1, "09:00", "17:00", emptyList(), "Open"),
            SkativeSpot.Session.parse("1|09:00|17:00||Open"),
        )
    }

    @Test
    fun `a session with no title parses to an empty title`() {
        assertEquals("", SkativeSpot.Session.parse("1|09:00|17:00|skate")?.title)
    }

    @Test
    fun `weekday zero is not a weekday`() {
        assertNull(SkativeSpot.Session.parse("0|09:00|17:00|skate|X"))
    }
}
