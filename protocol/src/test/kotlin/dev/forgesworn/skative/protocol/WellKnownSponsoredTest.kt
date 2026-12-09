package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WellKnownSponsoredTest {

    private val rider = "a".repeat(64)
    private val other = "b".repeat(64)

    private val document = """
        {
          "pubkeys": ["${"c".repeat(64)}"],
          "spots": ["osm:way:123456"],
          "brands": ["brand:zero-skateboards", "brand:blind"],
          "sponsored": [
            { "pubkey": "${rider.uppercase()}", "level": "am", "brand": "brand:zero-skateboards" },
            { "pubkey": "$other", "level": "pro" }
          ]
        }
    """.trimIndent()

    @Test
    fun `the brands and the riders come off the same document the ownership flow reads`() {
        val parsed = WellKnownSponsored.parse(document)
        assertEquals(listOf("brand:zero-skateboards", "brand:blind"), parsed.brands)
        assertEquals(2, parsed.sponsored.size)
    }

    @Test
    fun `a pubkey is normalised to lower case, so a document in capitals still matches`() {
        val entry = assertNotNull(
            WellKnownSponsored.parse(document).entryFor(rider, "brand:zero-skateboards"),
        )
        assertEquals(rider, entry.pubkey)
        assertEquals("am", entry.level)
        assertEquals("brand:zero-skateboards", entry.brandId)
    }

    @Test
    fun `an entry naming no brand covers every brand the document hosts`() {
        val parsed = WellKnownSponsored.parse(document)
        assertNotNull(parsed.entryFor(other, "brand:zero-skateboards"))
        assertNotNull(parsed.entryFor(other, "brand:blind"))
    }

    @Test
    fun `an entry naming a brand does not vouch for the other brands on the same domain`() {
        // One company, two labels: being on the Zero team is not being on the
        // Blind team, and a document that troubled to say so is taken at its word.
        assertNull(WellKnownSponsored.parse(document).entryFor(rider, "brand:blind"))
    }

    @Test
    fun `a document does not speak for a brand it does not list`() {
        val parsed = WellKnownSponsored.parse(document)
        assertFalse(parsed.covers("brand:someone-else"))
        assertNull(parsed.entryFor(other, "brand:someone-else"))
    }

    @Test
    fun `a document listing no brands speaks for whatever brand asked it`() {
        // The same rule WellKnownSkative uses for spots: one brand at one
        // domain should not have to enumerate itself.
        val parsed = WellKnownSponsored.parse("""{ "sponsored": [{ "pubkey": "$rider" }] }""")
        assertTrue(parsed.covers("brand:zero-skateboards"))
        assertNotNull(parsed.entryFor(rider, "brand:zero-skateboards"))
    }

    @Test
    fun `a missing sponsored array is an empty one, not a failure`() {
        val parsed = WellKnownSponsored.parse("""{ "pubkeys": ["$rider"], "spots": [] }""")
        assertEquals(emptyList(), parsed.brands)
        assertEquals(emptyList(), parsed.sponsored)
    }

    @Test
    fun `an HTML error page parses to an empty document`() {
        assertEquals(WellKnownSponsored(), WellKnownSponsored.parse("<html><body>404</body></html>"))
        assertEquals(WellKnownSponsored(), WellKnownSponsored.parse(null))
        assertEquals(WellKnownSponsored(), WellKnownSponsored.parse(""))
    }

    @Test
    fun `an entry whose pubkey is not 64 hex characters is dropped`() {
        val parsed = WellKnownSponsored.parse(
            """
            { "sponsored": [
                { "pubkey": "npub1notahexkey", "level": "pro" },
                { "pubkey": "${"a".repeat(63)}" },
                { "pubkey": "zz${"a".repeat(62)}" },
                { "pubkey": "$rider" }
            ] }
            """.trimIndent(),
        )
        assertEquals(listOf(rider), parsed.sponsored.map { it.pubkey })
    }

    @Test
    fun `an entry that is not an object at all is dropped rather than throwing`() {
        val parsed = WellKnownSponsored.parse("""{ "sponsored": ["$rider", 7, null, { "pubkey": "$other" }] }""")
        assertEquals(listOf(other), parsed.sponsored.map { it.pubkey })
    }

    @Test
    fun `a level outside the four the decisions name is dropped, the rider is not`() {
        val parsed = WellKnownSponsored.parse("""{ "sponsored": [{ "pubkey": "$rider", "level": "hero" }] }""")
        val entry = assertNotNull(parsed.entryFor(rider, "brand:zero-skateboards"))
        assertNull(entry.level)
    }

    @Test
    fun `a level is read case-insensitively`() {
        val parsed = WellKnownSponsored.parse("""{ "sponsored": [{ "pubkey": "$rider", "level": "AM" }] }""")
        assertEquals("am", assertNotNull(parsed.entryFor(rider, "brand:zero")).level)
    }

    @Test
    fun `a rider the document never mentions has no entry`() {
        assertNull(WellKnownSponsored.parse(document).entryFor("d".repeat(64), "brand:zero-skateboards"))
    }
}
