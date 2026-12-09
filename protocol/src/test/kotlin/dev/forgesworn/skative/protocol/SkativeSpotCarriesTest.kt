package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The repeatable `carries` tag: which brands a shop stocks (decisions v0.2
 * §17, "Brands carried by shops").
 *
 * Repeatable and structured, beside the free-text `brands` rather than
 * instead of it. The two answer different questions -- `carries` names a
 * listing a page can link to, `brands` names whatever the shop wrote on its
 * own window -- and a shop that stocks forty brands with listings for six
 * needs both on the same record.
 */
class SkativeSpotCarriesTest {

    private fun shop(carries: List<String>, brands: String? = null) = SkativeSpot(
        id = "osm:node:1",
        name = "Slam City Skates",
        kind = SkativeSpot.KIND_SHOP,
        geohash = "gcpvj0du",
        brands = brands,
        carries = carries,
    )

    @Test
    fun `each brand gets its own tag, in the order the shop named them`() {
        val tags = shop(listOf("brand:lovenskate", "brand:death-skateboards")).toTags()
        assertEquals(
            listOf(listOf("carries", "brand:lovenskate"), listOf("carries", "brand:death-skateboards")),
            tags.filter { it.firstOrNull() == "carries" },
        )
    }

    @Test
    fun `a record round-trips its stock`() {
        val record = shop(listOf("brand:lovenskate", "brand:isle"), brands = "Vans, Nike SB")
        val parsed = SkativeSpot.parseTags(record.toTags(), record.description)
        assertEquals(listOf("brand:lovenskate", "brand:isle"), parsed?.carries)
        assertEquals("Vans, Nike SB", parsed?.brands)
    }

    @Test
    fun `blanks and duplicates never reach the wire`() {
        val tags = shop(listOf("brand:isle", " ", "brand:isle", "")).toTags()
        assertEquals(listOf(listOf("carries", "brand:isle")), tags.filter { it.firstOrNull() == "carries" })
    }

    @Test
    fun `a shop that stocks nothing structured emits no carries tag at all`() {
        assertTrue(shop(emptyList(), brands = "Vans").toTags().none { it.firstOrNull() == "carries" })
    }

    @Test
    fun `a record with no carries tag reads back as an empty list rather than as null`() {
        val parsed = SkativeSpot.parseTags(
            listOf(listOf("d", "osm:node:1"), listOf("name", "Slam City Skates")),
            "",
        )
        assertEquals(emptyList(), parsed?.carries)
    }

    @Test
    fun `brand is one of the kinds the builder names`() {
        assertEquals("brand", SkativeSpot.KIND_BRAND)
        val brand = SkativeSpot(id = "brand:isle", name = "Isle", kind = SkativeSpot.KIND_BRAND)
        assertEquals("brand", SkativeSpot.parseTags(brand.toTags(), "")?.kind)
    }
}
