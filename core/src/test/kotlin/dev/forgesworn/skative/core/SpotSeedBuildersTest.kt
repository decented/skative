package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The builders seed file, and the `builtBy` the parks file gained beside it
 * (decisions-v0.2 §13).
 *
 * Fixtures rather than the real files, for the reason `SpotSeedFilesTest`
 * gives: `catalogue/spots/builders-gb.json` is curated outside this build and
 * may land after the code that reads it, so what is pinned here is the
 * envelope and the keys, not the contents.
 */
class SpotSeedBuildersTest {

    private val builders = """
        {"schemaVersion":1,"spots":[
         {"id":"builder:maverick-skateparks","name":"Maverick Skateparks","kind":"builder",
          "sports":["skate","scooter","bmx"],"onlineOnly":true,
          "website":"https://example.invalid/","description":"A concrete skatepark builder.",
          "status":"open","source":"curated",
          "builtParks":["osm:way:1","osm:way:2"]},
         {"id":"builder:a1-skate-ramps","name":"A1 Skate Ramps","kind":"supplier",
          "geohash":"u10yf9p8","onlineOnly":false,"source":"curated"}]}
    """.trimIndent()

    private val parks = """
        {"schemaVersion":1,"spots":[
         {"id":"osm:way:1","name":"Beaminster","kind":"park","geohash":"gcn119v6","source":"osm",
          "builtBy":["builder:maverick-skateparks"],"builtYear":2019},
         {"id":"osm:way:2","name":"Bridport","kind":"park","geohash":"gcn11abc","source":"osm",
          "builtBy":["builder:maverick-skateparks"]},
         {"id":"osm:way:3","name":"Nobody's","kind":"park","geohash":"gcn11def","source":"osm"}]}
    """.trimIndent()

    private fun load() = SpotSeedLoader.merge(listOf(builders, parks).map { SpotSeedLoader.parse(it) })

    @Test
    fun `the builders file loads as spots of kind builder and supplier`() {
        val loaded = load()
        assertEquals(
            SpotVocabulary.KIND_BUILDER,
            loaded.single { it.id == "builder:maverick-skateparks" }.kind,
        )
        assertEquals(SpotVocabulary.KIND_SUPPLIER, loaded.single { it.id == "builder:a1-skate-ramps" }.kind)
    }

    @Test
    fun `a business with no fixed address keeps its record and loses only its location`() {
        val online = load().single { it.id == "builder:maverick-skateparks" }
        assertEquals(true, online.onlineOnly)
        assertNull(online.geohash)
        assertEquals("A concrete skatepark builder.", online.description)
        assertEquals(listOf("skate", "scooter", "bmx"), online.sports)
    }

    @Test
    fun `a park carries who built it and when`() {
        val beaminster = load().single { it.id == "osm:way:1" }
        assertEquals(listOf("builder:maverick-skateparks"), beaminster.builtBy)
        assertEquals(2019, beaminster.builtYear)
        assertEquals(emptyList(), load().single { it.id == "osm:way:3" }.builtBy)
        assertNull(load().single { it.id == "osm:way:2" }.builtYear)
    }

    @Test
    fun `builtParks on a builder is read from the parks, so the key on the builder is ignored`() {
        val loaded = load()
        val maverick = loaded.single { it.id == "builder:maverick-skateparks" }
        // Nothing on the builder record itself holds the list...
        assertEquals(emptyList(), maverick.builtBy)
        // ...and the answer still comes out right, from the parks' side.
        assertEquals(
            listOf("Beaminster", "Bridport"),
            SpotBuilders.builtParks(loaded, maverick.id).map { it.name },
        )
    }

    @Test
    fun `a curated source is a source the seed keeps rather than rewriting to user`() {
        assertTrue(load().filter { it.id.startsWith("builder:") }.all { it.source == SpotVocabulary.SOURCE_CURATED })
    }

    @Test
    fun `an implausible built year is dropped rather than shown`() {
        val silly = """
            {"spots":[{"id":"osm:way:4","name":"Bad year","geohash":"gcn11ghi","builtYear":19}]}
        """.trimIndent()
        assertNull(SpotSeedLoader.parse(silly).spots.single().builtYear)
    }

    @Test
    fun `businesses group under one filter, apart from the shops`() {
        assertEquals(SpotKindGroup.BUSINESSES, SpotKindGroup.of(SpotVocabulary.KIND_BUILDER))
        assertEquals(SpotKindGroup.BUSINESSES, SpotKindGroup.of(SpotVocabulary.KIND_SUPPLIER))
        assertEquals(SpotKindGroup.SHOPS, SpotKindGroup.of(SpotVocabulary.KIND_SHOP))
        assertEquals(SpotKindGroup.PARKS, SpotKindGroup.of(SpotVocabulary.KIND_PARK))
    }

    @Test
    fun `filtering to businesses leaves the parks out`() {
        val filtered = SpotFilters.apply(
            spots = load(),
            filter = SpotFilter(kinds = setOf(SpotKindGroup.BUSINESSES)),
            now = java.time.Instant.EPOCH,
            zone = java.time.ZoneId.of("UTC"),
            today = java.time.LocalDate.of(2026, 9, 7),
        )
        assertEquals(setOf("builder:maverick-skateparks", "builder:a1-skate-ramps"), filtered.map { it.id }.toSet())
    }
}
