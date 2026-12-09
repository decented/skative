package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.protocol.SkativeSpot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotWireTest {

    private val spot = Spot(
        id = "osm:way:123456",
        name = "Southbank Undercroft",
        geohash = "gcpvj27h",
        kind = "classic",
        latitude = 51.5063,
        longitude = -0.1156,
        sports = listOf("skate", "bmx"),
        features = listOf("street", "ledges"),
        surface = "concrete",
        areaM2 = 1200,
        indoor = false,
        lit = true,
        access = "free",
        hours = "24/7",
        website = "https://example.org",
        description = "The undercroft, Waterloo, London",
        photos = listOf("https://nostr.download/${"a".repeat(64)}.jpg"),
        status = "open",
        source = "classic",
        sourceRef = "osm:way:123456",
    )

    @Test
    fun `a spot survives the trip to the wire and back`() {
        val record = SpotWire.toRecord(spot)
        val back = SpotWire.toSpot(record, author = "b".repeat(64), createdAt = 1_700_000_000)
        // Coordinates are not tags: they come back from the geohash, so they
        // land inside the same twenty-metre cell rather than on the same
        // decimal. Everything else is carried verbatim.
        assertEquals(
            spot.copy(updatedAt = 1_700_000_000, updatedBy = "b".repeat(64)),
            back.copy(latitude = spot.latitude, longitude = spot.longitude),
        )
        assertTrue(kotlin.math.abs(back.latitude!! - 51.5063) < 0.001, "lat was ${back.latitude}")
        assertTrue(kotlin.math.abs(back.longitude!! + 0.1156) < 0.001, "lon was ${back.longitude}")
    }

    @Test
    fun `the description is the record's content, not a tag`() {
        assertEquals("The undercroft, Waterloo, London", SpotWire.toRecord(spot).description)
        assertTrue(SpotWire.toRecord(spot).toTags().none { it[0] == "description" })
    }

    @Test
    fun `photos become image tags`() {
        assertEquals(spot.photos, SpotWire.toRecord(spot).images)
    }

    @Test
    fun `coordinates come back from the geohash when the record carries none`() {
        val back = SpotWire.toSpot(SkativeSpot(id = "a", name = "A", geohash = "u4pruydq"), "c".repeat(64), 1)
        assertTrue(back.latitude!! in 57.648..57.650)
        assertTrue(back.longitude!! in 10.406..10.409)
    }

    @Test
    fun `a record with no geohash gives a spot with no location`() {
        val back = SpotWire.toSpot(SkativeSpot(id = "a", name = "A"), "c".repeat(64), 1)
        assertNull(back.latitude)
        assertNull(back.geohash)
        assertEquals(0, back.precision)
    }

    @Test
    fun `an empty description on the wire is no description at all`() {
        assertNull(SpotWire.toSpot(SkativeSpot(id = "a", name = "A", description = ""), "c".repeat(64), 1).description)
    }

    @Test
    fun `a spot published without a description sends empty content rather than the word null`() {
        assertEquals("", SpotWire.toRecord(spot.copy(description = null)).description)
    }
}

/**
 * The indoor-park and shop fields of §12 ("Indoor parks, prices, sessions,
 * ownership"): prices, a weekly timetable, a calendar feed, a phone number
 * and a brand list have to survive the wire the same way the rest does.
 */
class SpotWireExtrasTest {

    private val shop = Spot(
        id = "osm:node:1",
        name = "Slam City Skates",
        kind = "shop",
        geohash = "gcpvj0du",
        sports = listOf("skate", "bmx"),
        phone = "+44 20 7478 0710",
        brands = "Vans, Independent",
        onlineOnly = false,
        website = "https://example.org",
    )

    private val indoorPark = Spot(
        id = "osm:way:9",
        name = "Rampworx",
        kind = "indoor",
        geohash = "gcw2h0nn",
        indoor = true,
        hours = "Mo-Fr 10:00-22:00; Sa,Su 09:00-18:00",
        prices = listOf(
            dev.forgesworn.skative.core.SpotPrice("Adult", "12.00", "GBP", note = "cash only"),
        ),
        sessions = listOf(
            dev.forgesworn.skative.core.SpotSession(
                title = "Scooter night",
                sports = listOf("scooter"),
                weekday = 2,
                start = "18:00",
                end = "20:00",
            ),
        ),
        calendarUrl = "https://example.org/sessions.ics",
    )

    @Test
    fun `a shop keeps its phone, brands and kind`() {
        val back = SpotWire.toSpot(SpotWire.toRecord(shop), author = "b".repeat(64), createdAt = 1)
        assertEquals("shop", back.kind)
        assertEquals("+44 20 7478 0710", back.phone)
        assertEquals("Vans, Independent", back.brands)
    }

    @Test
    fun `prices, sessions and a calendar url survive the wire`() {
        val back = SpotWire.toSpot(SpotWire.toRecord(indoorPark), author = "b".repeat(64), createdAt = 1)
        assertEquals(listOf("Adult" to "12.00"), back.prices.map { it.label to it.amount })
        assertEquals(1, back.sessions.size)
        assertEquals(2, back.sessions.single().weekday)
        assertEquals(listOf("scooter"), back.sessions.single().sports)
        assertEquals("Scooter night", back.sessions.single().title)
        assertEquals("https://example.org/sessions.ics", back.calendarUrl)
    }

    /**
     * A price note is local colour, not a wire field: §12's tag is three
     * values wide. Losing it on the round trip is the documented shape, and
     * this says so out loud rather than leaving the next reader to find it.
     */
    @Test
    fun `a price note does not travel, because the tag has three fields`() {
        val back = SpotWire.toSpot(SpotWire.toRecord(indoorPark), author = "b".repeat(64), createdAt = 1)
        assertNull(back.prices.single().note)
    }

    @Test
    fun `a shop with no geohash is not marked online-only by the round trip`() {
        val back = SpotWire.toSpot(SpotWire.toRecord(shop.copy(geohash = null)), author = "b".repeat(64), createdAt = 1)
        assertNull(back.onlineOnly)
    }
}

/**
 * The `carries` half of a shop's record (decisions-v0.2 §17).
 *
 * Its own class rather than another case in [SpotWireTest] because it is a
 * statement about two fields that must not be confused for one: `brands` is
 * what the shop wrote on its window, `carries` is what a page can link to,
 * and a mapping that quietly folded one into the other would lose whichever
 * it dropped.
 */
class SpotWireCarriesTest {

    private val shop = Spot(
        id = "osm:node:2",
        name = "Slam City Skates",
        geohash = "gcpvj0du",
        kind = "shop",
        brands = "Vans, Nike SB",
        carries = listOf("brand:lovenskate", "brand:death-skateboards"),
    )

    @Test
    fun `both halves of what a shop stocks reach the wire`() {
        val record = SpotWire.toRecord(shop)
        assertEquals("Vans, Nike SB", record.brands)
        assertEquals(listOf("brand:lovenskate", "brand:death-skateboards"), record.carries)
    }

    @Test
    fun `and both come back in the order the record named them`() {
        val record = SpotWire.toRecord(shop)
        val parsed = SkativeSpot.parseTags(record.toTags(), record.description)!!
        val back = SpotWire.toSpot(parsed, author = "b".repeat(64), createdAt = 1_700_000_000)
        assertEquals(listOf("brand:lovenskate", "brand:death-skateboards"), back.carries)
        assertEquals("Vans, Nike SB", back.brands)
    }

    @Test
    fun `a shop that stocks nothing structured comes back with an empty list, not a null`() {
        val back = SpotWire.toSpot(
            SpotWire.toRecord(shop.copy(carries = emptyList())),
            author = "b".repeat(64),
            createdAt = 1,
        )
        assertTrue(back.carries.isEmpty())
    }
}
