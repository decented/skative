package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkativeSpotTest {

    private val spot = SkativeSpot(
        id = "osm:way:123456",
        name = "Southbank Undercroft",
        kind = "classic",
        geohash = "gcpvj27h",
        sports = listOf("skate", "bmx"),
        features = listOf("street", "ledges", "stairs"),
        surface = "concrete",
        areaM2 = 1200,
        indoor = false,
        lit = true,
        access = "free",
        hours = "24/7",
        website = "https://www.longlivesouthbank.com/",
        images = listOf("https://nostr.download/${"a".repeat(64)}.jpg"),
        status = "open",
        source = "classic",
        sourceRef = "osm:way:123456",
        description = "The undercroft. Where it started.",
    )

    @Test
    fun `the kind is 30581`() {
        assertEquals(30581, SkativeSpot.KIND)
        assertEquals(SkativeKinds.SPOT, SkativeSpot.KIND)
    }

    @Test
    fun `tags match the decisions table`() {
        assertEquals(
            listOf(
                listOf("d", "osm:way:123456"),
                listOf("name", "Southbank Undercroft"),
                listOf("kind", "classic"),
                listOf("g", "gcpvj27h"),
                listOf("g", "gcpvj2"),
                listOf("g", "gcpv"),
                listOf("sport", "skate"),
                listOf("sport", "bmx"),
                listOf("feature", "street"),
                listOf("feature", "ledges"),
                listOf("feature", "stairs"),
                listOf("surface", "concrete"),
                listOf("area", "1200"),
                listOf("indoor", "false"),
                listOf("lit", "true"),
                listOf("access", "free"),
                listOf("hours", "24/7"),
                listOf("url", "https://www.longlivesouthbank.com/"),
                listOf("image", "https://nostr.download/${"a".repeat(64)}.jpg"),
                listOf("status", "open"),
                listOf("source", "classic"),
                listOf("ref", "osm:way:123456"),
                listOf("client", "skative"),
            ),
            spot.toTags(),
        )
    }

    @Test
    fun `the description is the content`() {
        assertEquals("The undercroft. Where it started.", spot.toUnsigned(1_700_000_000).content)
    }

    @Test
    fun `a spot with no geohash carries no g tag`() {
        val tags = spot.copy(geohash = null).toTags()
        assertTrue(tags.none { it[0] == "g" })
    }

    @Test
    fun `a geohash longer than a spot needs is truncated to precision 8`() {
        val tags = spot.copy(geohash = "gcpvj27hxyzq").toTags()
        assertEquals(listOf(listOf("gcpvj27h"), listOf("gcpvj2"), listOf("gcpv")), tags.filter { it[0] == "g" }.map { listOf(it[1]) })
    }

    @Test
    fun `a geohash shorter than the region precision carries only itself`() {
        val tags = spot.copy(geohash = "gcp").toTags()
        assertEquals(listOf("gcp"), tags.filter { it[0] == "g" }.map { it[1] })
    }

    @Test
    fun `a round trip through an event keeps every field`() {
        val event = NostrEvent(
            id = "0".repeat(64),
            pubkey = "1".repeat(64),
            createdAt = 1_700_000_000,
            kind = SkativeSpot.KIND,
            tags = spot.toTags(),
            content = spot.description,
            sig = "2".repeat(128),
        )
        assertEquals(spot, SkativeSpot.parse(event))
    }

    @Test
    fun `parse refuses another kind`() {
        val event = NostrEvent(
            id = "0".repeat(64),
            pubkey = "1".repeat(64),
            createdAt = 1,
            kind = SkativeKinds.CLAIM,
            tags = spot.toTags(),
            content = "",
            sig = "2".repeat(128),
        )
        assertNull(SkativeSpot.parse(event))
    }

    @Test
    fun `parse needs an id and a name`() {
        assertNull(SkativeSpot.parseTags(listOf(listOf("name", "Nameless")), ""))
        assertNull(SkativeSpot.parseTags(listOf(listOf("d", "x")), ""))
    }

    @Test
    fun `parse is lenient about everything else`() {
        val parsed = SkativeSpot.parseTags(
            listOf(
                listOf("d", "abc"),
                listOf("name", "A park"),
                listOf("area", "not a number"),
                listOf("indoor", "yes please"),
                listOf("g", "not!a!geohash"),
                listOf("sport"),
                listOf("kind", "wormhole"),
            ),
            "",
        )
        assertEquals("abc", parsed?.id)
        assertEquals("A park", parsed?.name)
        assertEquals("wormhole", parsed?.kind)
        assertNull(parsed?.areaM2)
        assertNull(parsed?.indoor)
        assertNull(parsed?.geohash)
        assertEquals(emptyList(), parsed?.sports)
    }

    @Test
    fun `parse takes the longest g tag as the spot's own geohash`() {
        val parsed = SkativeSpot.parseTags(
            listOf(
                listOf("d", "abc"),
                listOf("name", "A park"),
                listOf("g", "gcpv"),
                listOf("g", "gcpvj27h"),
                listOf("g", "gcpvj2"),
            ),
            "",
        )
        assertEquals("gcpvj27h", parsed?.geohash)
    }

    @Test
    fun `the address is the addressable coordinate`() {
        assertEquals("30581:${"1".repeat(64)}:osm:way:123456", spot.address("1".repeat(64)))
    }

    @Test
    fun `an address with colons in the spot id parses back whole`() {
        val parsed = SkativeSpot.parseAddress("30581:${"1".repeat(64)}:osm:way:123456")
        assertEquals(30581, parsed?.first)
        assertEquals("1".repeat(64), parsed?.second)
        assertEquals("osm:way:123456", parsed?.third)
    }

    @Test
    fun `a status the app does not know reads as unknown`() {
        assertEquals("unknown", SkativeSpot.parseTags(listOf(listOf("d", "a"), listOf("name", "b")), "")?.status)
    }
}
