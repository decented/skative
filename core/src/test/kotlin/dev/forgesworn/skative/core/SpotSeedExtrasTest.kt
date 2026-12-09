package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shops seed file and the indoor-park fields of decisions v0.2 §12.
 *
 * `gb-shops-osm.json` is generated separately from this build and may not
 * exist yet, so the reader is tested against a fixture of the same envelope
 * rather than against the file: what has to be true is that a shop entry, its
 * phone, its brands and an indoor park's prices and sessions all survive the
 * trip, and that a file this build has never seen a key of still loads.
 */
class SpotSeedExtrasTest {

    private val shopsFile = """
        {
         "schemaVersion": 1,
         "attribution": "© OpenStreetMap contributors",
         "spots": [
          {
           "id": "osm:node:1",
           "name": "Slam City Skates",
           "kind": "shop",
           "geohash": "gcpvj0du",
           "sports": ["skate", "bmx"],
           "phone": "+44 20 7478 0710",
           "brands": "Vans, Independent",
           "onlineOnly": false,
           "website": "https://slamcity.com",
           "source": "osm",
           "sourceRef": "osm:node:1"
          }
         ]
        }
    """.trimIndent()

    @Test
    fun `a shop entry keeps its kind, phone and brands`() {
        val spot = SpotSeedLoader.parse(shopsFile).spots.single()
        assertEquals(SpotVocabulary.KIND_SHOP, spot.kind)
        assertEquals("+44 20 7478 0710", spot.phone)
        assertEquals("Vans, Independent", spot.brands)
        assertEquals(false, spot.onlineOnly)
        assertEquals(listOf("skate", "bmx"), spot.sports)
    }

    @Test
    fun `shop is one of the kinds the app itself offers`() {
        assertTrue(SpotVocabulary.KIND_SHOP in SpotVocabulary.kinds)
    }

    @Test
    fun `prices and sessions load from a seed entry`() {
        val text = """
            {"spots":[{"id":"osm:way:9","name":"Rampworx","kind":"indoor","indoor":true,
             "geohash":"gcw2h0nn","calendarUrl":"https://example.com/f.ics",
             "prices":[{"label":"Adult","amount":"12.00","currency":"GBP","note":"cash only"}],
             "sessions":[{"title":"Scooter night","sports":["scooter"],"weekday":2,"start":"18:00","end":"20:00"}]}]}
        """.trimIndent()
        val spot = SpotSeedLoader.parse(text).spots.single()
        assertEquals(SpotPrice("Adult", "12.00", "GBP", "cash only"), spot.prices.single())
        assertEquals(SpotSession("Scooter night", listOf("scooter"), 2, "18:00", "20:00"), spot.sessions.single())
        assertEquals("https://example.com/f.ics", spot.calendarUrl)
    }

    @Test
    fun `a seed file with none of the new keys still loads`() {
        val spot = SpotSeedLoader.parse("""{"spots":[{"id":"a","name":"Bay Park","geohash":"gcw2h0nn"}]}""").spots.single()
        assertTrue(spot.prices.isEmpty())
        assertTrue(spot.sessions.isEmpty())
        assertNull(spot.phone)
        assertNull(spot.onlineOnly)
    }

    @Test
    fun `a malformed session in one entry does not cost the file its other spots`() {
        val text = """
            {"spots":[
             {"id":"a","name":"Bad","sessions":[{"weekday":"tuesday","start":"18:00","end":"20:00"}]},
             {"id":"b","name":"Good","geohash":"gcw2h0nn"}]}
        """.trimIndent()
        assertEquals(listOf("Good"), SpotSeedLoader.parse(text).spots.map { it.name })
    }
}
