package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The map of the rider's own tricks (decisions-v0.2 §20c).
 *
 * The rules worth pinning down are all about *collapsing*: many clips at one
 * park are one pin, and everything the map cannot place is one number rather
 * than a silent omission.
 */
class TricksMapTest {

    private val base = 1_757_000_000_000L

    private fun claim(
        id: String,
        trickId: String = "kickflip",
        contextId: String = "flat",
        sport: Sport = Sport.SKATE,
        spotId: String? = "osm:way:1",
        outcome: Outcome = Outcome.LANDED,
    ) = Claim(
        id = id,
        sport = sport,
        trickId = trickId,
        contextId = contextId,
        label = "$trickId on $contextId",
        clipId = "clip-$id",
        sessionId = "session-1",
        performedAt = base,
        claimedAt = base,
        spotId = spotId,
        outcome = outcome,
    )

    private fun spot(
        id: String,
        name: String,
        latitude: Double? = 51.5,
        longitude: Double? = -0.1,
        sports: List<String> = listOf("skate"),
    ) = Spot(
        id = id,
        name = name,
        latitude = latitude,
        longitude = longitude,
        sports = sports,
    )

    @Test
    fun `several clips at one spot collapse to one pin with the counts`() {
        val claims = listOf(
            claim("a"),
            claim("b"),
            claim("c", trickId = "heelflip", outcome = Outcome.BAIL),
            claim("d", trickId = "heelflip", outcome = Outcome.FAIL),
        )
        val result = TricksMap.pins(claims, mapOf("osm:way:1" to spot("osm:way:1", "Park Lane")))

        assertEquals(1, result.pins.size, "one park is one pin, never a pin per clip")
        val pin = result.pins.single()
        assertEquals("Park Lane", pin.name)
        assertEquals(4, pin.clipCount)
        // Two variants: the kickflips are one trick however many clips there are.
        assertEquals(2, pin.trickCount)
        assertEquals(2, pin.landedCount)
        // §20a: both not-landed outcomes are counted together.
        assertEquals(2, pin.attemptCount)
        assertEquals(0, result.noSpotCount)
    }

    @Test
    fun `clips with no spot are counted apart rather than dropped`() {
        val claims = listOf(claim("a"), claim("nowhere", spotId = null), claim("also-nowhere", spotId = null))
        val result = TricksMap.pins(claims, mapOf("osm:way:1" to spot("osm:way:1", "Park Lane")))

        assertEquals(1, result.pins.single().clipCount)
        assertEquals(2, result.noSpotCount)
    }

    @Test
    fun `a spot id with no directory record is counted as no spot`() {
        // The rider did tag a park, but this phone has no coordinate for it,
        // so there is nowhere to draw the pin. Counting it keeps the chips
        // adding up to the Bag; dropping it would not.
        val claims = listOf(claim("a"), claim("orphan", spotId = "osm:way:404"))
        val result = TricksMap.pins(claims, mapOf("osm:way:1" to spot("osm:way:1", "Park Lane")))

        assertTrue(result.pins.none { it.spotId == "osm:way:404" })
        assertEquals(1, result.noSpotCount)
    }

    @Test
    fun `a spot with no coordinate at all falls back to its geohash cell`() {
        val cell = Geohash.encode(53.4808, -2.2426)
        val result = TricksMap.pins(
            listOf(claim("a", spotId = "user:1")),
            mapOf("user:1" to Spot(id = "user:1", name = "The bank", geohash = cell)),
        )
        val pin = result.pins.single()
        // Within the cell, which at precision 8 is about twenty metres.
        assertTrue(kotlin.math.abs(pin.latitude - 53.4808) < 0.001, "latitude ${pin.latitude}")
        assertTrue(kotlin.math.abs(pin.longitude - -2.2426) < 0.001, "longitude ${pin.longitude}")
    }

    @Test
    fun `a spot nobody has ever placed is counted as no spot`() {
        val result = TricksMap.pins(
            listOf(claim("a", spotId = "user:1")),
            mapOf("user:1" to Spot(id = "user:1", name = "Somewhere")),
        )
        assertTrue(result.pins.isEmpty())
        assertEquals(1, result.noSpotCount)
    }

    @Test
    fun `the sport filter keeps the other sports' clips out of the counts`() {
        val claims = listOf(
            claim("skate"),
            claim("scoot", sport = Sport.SCOOTER),
            claim("scoot-nowhere", sport = Sport.SCOOTER, spotId = null),
        )
        val spots = mapOf("osm:way:1" to spot("osm:way:1", "Park Lane"))

        val skate = TricksMap.pins(claims, spots, sport = Sport.SKATE)
        assertEquals(1, skate.pins.single().clipCount)
        assertEquals(0, skate.noSpotCount)

        val scooter = TricksMap.pins(claims, spots, sport = Sport.SCOOTER)
        assertEquals(1, scooter.pins.single().clipCount)
        assertEquals(1, scooter.noSpotCount)
    }

    @Test
    fun `the Fails and Bails chip counts the slams alone`() {
        val claims = listOf(
            claim("landed"),
            claim("bail", outcome = Outcome.BAIL),
            claim("fail", outcome = Outcome.FAIL),
            claim("landed-nowhere", spotId = null),
            claim("bailed-nowhere", spotId = null, outcome = Outcome.BAIL),
        )
        val result = TricksMap.pins(
            claims,
            mapOf("osm:way:1" to spot("osm:way:1", "Park Lane")),
            failsAndBailsOnly = true,
        )

        val pin = result.pins.single()
        assertEquals(2, pin.clipCount)
        assertEquals(0, pin.landedCount)
        assertEquals(2, pin.attemptCount)
        assertEquals(1, result.noSpotCount)
    }

    @Test
    fun `pins come back busiest first, then alphabetical`() {
        val claims = listOf(
            claim("a", spotId = "quiet"),
            claim("b", spotId = "busy"),
            claim("c", spotId = "busy"),
            claim("d", spotId = "also-quiet"),
        )
        val spots = mapOf(
            "busy" to spot("busy", "Southbank"),
            "quiet" to spot("quiet", "Zed's bank"),
            "also-quiet" to spot("also-quiet", "Astley"),
        )
        assertEquals(
            listOf("Southbank", "Astley", "Zed's bank"),
            TricksMap.pins(claims, spots).pins.map { it.name },
        )
    }

    // ---- §39: every spot, filmed ones marked ------------------------------

    @Test
    fun `filmedSpotIds is every spot with a clip, even when Fails and Bails hides the pin's count`() {
        val claims = listOf(claim("a", outcome = Outcome.LANDED))
        val spots = mapOf("osm:way:1" to spot("osm:way:1", "Park Lane"))

        // The chip filters to fails-and-bails, so the one landed clip draws
        // no pin at all -- but the spot was still filmed.
        val result = TricksMap.pins(claims, spots, failsAndBailsOnly = true)

        assertTrue(result.pins.isEmpty())
        assertEquals(setOf("osm:way:1"), result.filmedSpotIds)
    }

    @Test
    fun `filmedSpotIds respects the sport filter`() {
        val claims = listOf(claim("a", sport = Sport.SKATE, spotId = "s1"), claim("b", sport = Sport.SCOOTER, spotId = "s1"))
        val spots = mapOf("s1" to spot("s1", "Park", sports = listOf("skate", "scooter")))

        val skate = TricksMap.pins(claims, spots, sport = Sport.SKATE)

        assertEquals(setOf("s1"), skate.filmedSpotIds)
    }

    @Test
    fun `notYet lists every spot in the directory for the sport that was never filmed`() {
        val filmed = spot("filmed", "Filmed Park", sports = listOf("skate"))
        val unfilmed = spot("unfilmed", "New Park", sports = listOf("skate"))
        val otherSport = spot("other", "BMX Only", sports = listOf("bmx"))

        val notYet = TricksMap.notYet(
            allSpots = listOf(filmed, unfilmed, otherSport),
            sport = Sport.SKATE,
            filmedSpotIds = setOf("filmed"),
        )

        assertEquals(listOf("unfilmed"), notYet.map { it.spotId })
    }

    @Test
    fun `notYet drops a spot with no coordinate to draw`() {
        val noCoordinate = Spot(id = "nowhere", name = "Nowhere", sports = listOf("skate"))

        val notYet = TricksMap.notYet(listOf(noCoordinate), Sport.SKATE, emptySet())

        assertTrue(notYet.isEmpty())
    }

    @Test
    fun `notYet with a null sport is every spot in the directory not yet filmed`() {
        val skateSpot = spot("a", "A", sports = listOf("skate"))
        val bmxSpot = spot("b", "B", sports = listOf("bmx"))

        val notYet = TricksMap.notYet(listOf(skateSpot, bmxSpot), null, emptySet())

        assertEquals(setOf("a", "b"), notYet.map { it.spotId }.toSet())
    }
}
