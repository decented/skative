package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which known spot a pasted event's venue is (suggested, never chosen for the rider). */
class PlaceMatcherTest {

    private fun spot(id: String, name: String, lat: Double? = null, lon: Double? = null, description: String? = null) =
        Spot(id = id, name = name, latitude = lat, longitude = lon, description = description)

    private val wick = spot("wick", "Wick Bowl", 51.5448, -0.0203, "Hackney Wick, London")
    private val northside = spot("north", "Northside Skatepark", 53.40, -1.47, "Sheffield")
    private val northsideLeeds = spot("north-leeds", "Northside Skatepark", 53.80, -1.55, "Leeds")
    private val spots = listOf(wick, northside, northsideLeeds, spot("hull", "Eastside BMX Track", 53.77, -0.38, "Hull"))

    @Test
    fun `coordinates within 300 metres match the nearest spot`() {
        // About 150 m from Wick Bowl.
        assertEquals("wick", PlaceMatcher.match(spots, "Some other name", null, 51.5460, -0.0210, )?.id)
    }

    @Test
    fun `coordinates further than 300 metres do not match on their own`() {
        // About 600 m away, and a name that matches nothing.
        assertNull(PlaceMatcher.match(spots, "Somewhere Else Entirely", null, 51.5500, -0.0203))
    }

    @Test
    fun `coordinates beat the name`() {
        assertEquals("north", PlaceMatcher.match(spots, "Wick Bowl", null, 53.4001, -1.4701)?.id)
    }

    @Test
    fun `a name matches when the venue contains the spot's name`() {
        assertEquals("wick", PlaceMatcher.match(spots, "Wick Bowl, Rothbury Road", null, null, null)?.id)
        assertEquals("wick", PlaceMatcher.match(spots, "wick bowl", null, null, null)?.id)
    }

    @Test
    fun `the address picks between two spots with the same name`() {
        assertEquals("north-leeds", PlaceMatcher.match(spots, "Northside Skatepark", "1 Park Lane, Leeds, LS1 1AA", null, null)?.id)
        assertEquals("north", PlaceMatcher.match(spots, "Northside Skatepark", "Park Lane, Sheffield, S2 4AB", null, null)?.id)
    }

    @Test
    fun `a spot name that contains a longer-than-a-word venue name is a match`() {
        assertEquals("hull", PlaceMatcher.match(spots, "Eastside BMX", null, null, null)?.id)
    }

    @Test
    fun `no name and no coordinates matches nothing`() {
        assertNull(PlaceMatcher.match(spots, null, "1 High Street", null, null))
        assertNull(PlaceMatcher.match(spots, "  ", null, null, null))
        assertNull(PlaceMatcher.match(emptyList(), "Wick Bowl", null, 51.5, 0.0))
    }

    @Test
    fun `a word in a description is not a venue`() {
        assertNull(PlaceMatcher.match(spots, "Hackney", null, null, null))
    }

    @Test
    fun `a spot with no location is never near`() {
        assertNull(PlaceMatcher.match(listOf(spot("x", "Mystery")), "Elsewhere", null, 51.5, 0.0))
    }
}
