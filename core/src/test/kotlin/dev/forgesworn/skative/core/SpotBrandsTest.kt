package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Brand listings, and the two-way link between a brand and the shops that
 * stock it (decisions-v0.2 §17, "Brands carried by shops").
 *
 * The link is stored once, on the **shop**, exactly as §13's `builtBy` is
 * stored once on the park -- so these are the rules that derive the other
 * direction, and the tests that say the two sides cannot disagree.
 */
class SpotBrandsTest {

    private fun brand(id: String, name: String) =
        Spot(id = id, name = name, kind = SpotVocabulary.KIND_BRAND, onlineOnly = true)

    private fun shop(id: String, name: String, geohash: String? = null, carries: List<String> = emptyList()) =
        Spot(id = id, name = name, kind = SpotVocabulary.KIND_SHOP, geohash = geohash, carries = carries)

    @Test
    fun `a brand is a kind of its own, and is not a park a shop or a builder`() {
        assertTrue(SpotBrands.isBrand(SpotVocabulary.KIND_BRAND))
        assertTrue(SpotBrands.isBrand("BRAND"))
        assertFalse(SpotBrands.isBrand(SpotVocabulary.KIND_SHOP))
        assertFalse(SpotBrands.isBrand(SpotVocabulary.KIND_BUILDER))
        assertFalse(SpotBrands.isBrand(SpotVocabulary.KIND_PARK))
    }

    @Test
    fun `a brand is not a business in the builder sense, so it keeps its own sections`() {
        assertFalse(SpotBuilders.isBusiness(SpotVocabulary.KIND_BRAND))
    }

    @Test
    fun `the brands filter group is its own, and every other kind stays where it was`() {
        assertEquals(SpotKindGroup.BRANDS, SpotKindGroup.of(SpotVocabulary.KIND_BRAND))
        assertEquals(SpotKindGroup.SHOPS, SpotKindGroup.of(SpotVocabulary.KIND_SHOP))
        assertEquals(SpotKindGroup.BUSINESSES, SpotKindGroup.of(SpotVocabulary.KIND_BUILDER))
        assertEquals(SpotKindGroup.PARKS, SpotKindGroup.of("bowl"))
    }

    @Test
    fun `a typed brand name becomes a stable id nobody has to agree on twice`() {
        assertEquals("brand:death-skateboards", SpotBrands.slugId("Death Skateboards"))
        assertEquals("brand:death-skateboards", SpotBrands.slugId("  DEATH   skateboards "))
        assertEquals("brand:lovenskate", SpotBrands.slugId("Lovenskate"))
        // Punctuation a rider will type, and which must not end up in a `d` tag.
        assertEquals("brand:palace-skateboards", SpotBrands.slugId("Palace / Skateboards"))
        assertEquals("brand:isle", SpotBrands.slugId("Isle."))
    }

    @Test
    fun `a name with nothing usable in it mints no id at all`() {
        assertEquals(null, SpotBrands.slugId("   "))
        assertEquals(null, SpotBrands.slugId("///"))
    }

    @Test
    fun `the brands in the directory come back in name order`() {
        val spots = listOf(
            brand("brand:lovenskate", "Lovenskate"),
            shop("osm:node:1", "Slam City Skates"),
            brand("brand:death-skateboards", "Death Skateboards"),
        )
        assertEquals(
            listOf("Death Skateboards", "Lovenskate"),
            SpotBrands.brands(spots).map { it.name },
        )
    }

    @Test
    fun `a shop's stock resolves in the order the record published it`() {
        val spots = listOf(
            brand("brand:lovenskate", "Lovenskate"),
            brand("brand:death-skateboards", "Death Skateboards"),
        )
        val stockist = shop("osm:node:1", "Slam City", carries = listOf("brand:lovenskate", "brand:death-skateboards"))
        assertEquals(
            listOf("Lovenskate", "Death Skateboards"),
            SpotBrands.carriedBy(spots, stockist).map { it.name },
        )
    }

    @Test
    fun `a carried id this device has never heard of is dropped rather than shown blank`() {
        val spots = listOf(brand("brand:lovenskate", "Lovenskate"))
        val stockist = shop("osm:node:1", "Slam City", carries = listOf("brand:nobody", "brand:lovenskate"))
        assertEquals(listOf("Lovenskate"), SpotBrands.carriedBy(spots, stockist).map { it.name })
    }

    @Test
    fun `stocked by names the shops that carry the brand, nearest first when the rider has a location`() {
        val here = "gcpvj0du"
        val near = shop("osm:node:1", "Near shop", geohash = here, carries = listOf("brand:lovenskate"))
        val far = shop("osm:node:2", "Far shop", geohash = "gcr6p6yd", carries = listOf("brand:lovenskate"))
        val other = shop("osm:node:3", "Sells nothing", geohash = here)
        val spots = listOf(far, other, near)
        assertEquals(
            listOf("Near shop", "Far shop"),
            SpotBrands.stockedBy(spots, "brand:lovenskate", near = here).map { it.name },
        )
    }

    @Test
    fun `with no location the stockists fall back to name order rather than to nothing`() {
        val spots = listOf(
            shop("osm:node:2", "Zed's", carries = listOf("brand:lovenskate")),
            shop("osm:node:1", "Alpha", carries = listOf("brand:lovenskate")),
        )
        assertEquals(listOf("Alpha", "Zed's"), SpotBrands.stockedBy(spots, "brand:lovenskate", near = null).map { it.name })
    }

    @Test
    fun `a shop with no location sorts after the ones that have one rather than vanishing`() {
        val here = "gcpvj0du"
        val located = shop("osm:node:1", "Has a door", geohash = here, carries = listOf("brand:lovenskate"))
        val online = shop("osm:node:2", "Online only", carries = listOf("brand:lovenskate"))
        assertEquals(
            listOf("Has a door", "Online only"),
            SpotBrands.stockedBy(listOf(online, located), "brand:lovenskate", near = here).map { it.name },
        )
    }

    @Test
    fun `the brand id matches case-insensitively, because a d tag is whatever a stranger typed`() {
        val stockist = shop("osm:node:1", "Slam City", carries = listOf("Brand:Lovenskate"))
        assertEquals(listOf("Slam City"), SpotBrands.stockedBy(listOf(stockist), "brand:lovenskate", null).map { it.name })
    }

    @Test
    fun `a brand never lists itself as one of its own stockists`() {
        val self = brand("brand:lovenskate", "Lovenskate").copy(carries = listOf("brand:lovenskate"))
        assertEquals(emptyList(), SpotBrands.stockedBy(listOf(self), "brand:lovenskate", null))
    }
}
