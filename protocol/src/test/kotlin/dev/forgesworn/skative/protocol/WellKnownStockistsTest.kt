package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The last two things a brand's own domain may say (decisions-v0.2 §17): the
 * brand listings the domain speaks for, and the shops it says stock it.
 *
 * `stockists` is the brand's word rather than the directory's, which is why it
 * is shown apart from the shops' own `carries`: control of the domain is the
 * proof, so a stockist named here is a *verified* stockist, and a shop that
 * says it carries the brand is only saying so.
 */
class WellKnownStockistsTest {

    private val document = """
        {
          "pubkeys": ["${"a".repeat(64)}"],
          "spots": ["osm:node:9"],
          "brands": ["brand:zero-skateboards"],
          "sponsored": [{"pubkey": "${"b".repeat(64)}", "level": "am"}],
          "stockists": ["osm:node:1", " osm:node:2 ", ""]
        }
    """.trimIndent()

    @Test
    fun `the stockists array is read, trimmed, and empty entries dropped`() {
        val parsed = WellKnownSponsored.parse(document)
        assertEquals(listOf("osm:node:1", "osm:node:2"), parsed.stockists)
    }

    @Test
    fun `a file with no stockists array is a brand that has not said, not a brand with none`() {
        val parsed = WellKnownSponsored.parse("""{"sponsored": []}""")
        assertEquals(emptyList(), parsed.stockists)
    }

    @Test
    fun `nothing about stockists disturbs the sponsorship half of the same file`() {
        val parsed = WellKnownSponsored.parse(document)
        assertTrue(parsed.sponsors("b".repeat(64), "brand:zero-skateboards"))
        assertEquals(listOf("brand:zero-skateboards"), parsed.brands)
    }

    @Test
    fun `the ownership reader accepts a brand named in the brands array`() {
        val parsed = WellKnownSkative.parse(document)
        assertTrue(parsed.claims("a".repeat(64)))
        // §17: a brand is claimed through §12's flow, and the natural place
        // for a brand's domain to name the listing is `brands`.
        assertTrue(parsed.covers("brand:zero-skateboards"))
        // ...and `spots` still covers what it always did.
        assertTrue(parsed.covers("osm:node:9"))
        // ...and neither array covers a listing neither one names.
        assertFalse(parsed.covers("osm:way:404"))
    }

    @Test
    fun `a file that lists neither spots nor brands still covers whatever it was fetched for`() {
        val parsed = WellKnownSkative.parse("""{"pubkeys": ["${"a".repeat(64)}"]}""")
        assertTrue(parsed.covers("brand:anything"))
        assertTrue(parsed.covers("osm:way:1"))
    }
}
