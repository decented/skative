package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.SpotSeedLoader
import dev.forgesworn.skative.core.SpotVocabulary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The seed files the APK ships, and what happens when one of them is not
 * there yet.
 *
 * `gb-shops-osm.json` is generated outside this build and may land after this
 * code does, so the loader is exercised against a fixture of the same envelope
 * rather than against the file itself: a missing file must cost the directory
 * nothing, and a present one must add shops without disturbing the parks.
 */
class SpotSeedFilesTest {

    private val parks = """
        {"schemaVersion":1,"spots":[
         {"id":"osm:way:1","name":"Wirksworth","kind":"park","geohash":"gcr6p6yd","source":"osm"}]}
    """.trimIndent()

    private val shops = """
        {"schemaVersion":1,"spots":[
         {"id":"osm:node:2","name":"Slam City Skates","kind":"shop","geohash":"gcpvj0du",
          "sports":["skate"],"phone":"+44 20 7478 0710","brands":"Vans","onlineOnly":false,"source":"osm"}]}
    """.trimIndent()

    @Test
    fun `the shops file is one of the files the app loads, after the parks and before the classics`() {
        val files = SpotsRepository.SEED_FILES
        assertTrue("gb-shops-osm.json" in files, "the shops seed is not in $files")
        assertTrue(
            files.indexOf("gb-osm.json") < files.indexOf("gb-shops-osm.json"),
            "the shops file must come after the parks file so a shared id resolves the same way every launch",
        )
        assertEquals("classic-gb.json", files.last(), "the hand-curated file wins a duplicate id")
    }

    @Test
    fun `the builders file is loaded too, and after the parks that credit them`() {
        val files = SpotsRepository.SEED_FILES
        assertTrue("builders-gb.json" in files, "the builders seed is not in $files")
        assertTrue(
            files.indexOf("gb-osm.json") < files.indexOf("builders-gb.json"),
            "the parks carry `builtBy`, so they have to be in the table before the builders they credit",
        )
    }

    @Test
    fun `the brands file is loaded, after the shops whose stock points at it`() {
        val files = SpotsRepository.SEED_FILES
        assertTrue("brands-gb.json" in files, "the brands seed is not in $files")
        assertTrue(
            files.indexOf("gb-shops-osm.json") < files.indexOf("brands-gb.json"),
            "a shop's `carries` names brand ids, so the shops may load first, but the brands must be in the same pass",
        )
        assertEquals("classic-gb.json", files.last(), "the hand-curated classics keep the last word")
    }

    @Test
    fun `the shipped brands file parses to brand listings with websites`() {
        val text = java.io.File("../catalogue/spots/brands-gb.json").readText()
        val seed = SpotSeedLoader.parse(text)
        assertTrue(seed.spots.size >= 29, "expected the shipped brands directory, got ${seed.spots.size}")
        assertTrue(
            seed.spots.all { it.kind == SpotVocabulary.KIND_BRAND },
            "every entry in the brands file is a brand: " +
                seed.spots.filterNot { it.kind == SpotVocabulary.KIND_BRAND }.map { it.id },
        )
        assertTrue(
            seed.spots.all { it.id.startsWith("brand:") },
            "brand ids are `brand:<slug>`: " + seed.spots.filterNot { it.id.startsWith("brand:") }.map { it.id },
        )
        assertTrue(seed.spots.all { it.onlineOnly == true }, "a brand listing is online-only by default (§17)")
        assertTrue(seed.spots.all { !it.website.isNullOrBlank() }, "a brand with no website cannot be claimed (§12)")
        assertTrue(
            seed.spots.all { SpotsRepository.isSafeSpotId(it.id) },
            "a brand id has to survive being a database key and a nav route",
        )
    }

    @Test
    fun `the coaches file is loaded, after the parks its listings cover`() {
        val files = SpotsRepository.SEED_FILES
        assertTrue("coaches-gb.json" in files, "the coaches seed is not in $files")
        assertTrue(
            files.indexOf("gb-osm.json") < files.indexOf("coaches-gb.json"),
            "a coach's `covers` names spot ids, so the parks have to be in the table for 'Coaching here' to draw",
        )
        assertEquals("classic-gb.json", files.last(), "the hand-curated classics keep the last word")
    }

    @Test
    fun `every spot a shipped coach says it covers is a spot the app also ships`() {
        // A covered id that resolves to nothing is a coach whose listing says
        // it works somewhere the directory has never heard of -- which shows
        // as an empty section rather than an error, and is exactly the kind of
        // typo a hand-curated file gets.
        val coaches = SpotSeedLoader.parse(java.io.File("../catalogue/spots/coaches-gb.json").readText()).spots
        val known = SpotsRepository.SEED_FILES
            .mapNotNull { name -> runCatching { java.io.File("../catalogue/spots/$name").readText() }.getOrNull() }
            .flatMap { SpotSeedLoader.parse(it).spots }
            .map { it.id }
            .toSet()
        val dangling = coaches.flatMap { coach -> coach.covers.map { coach.id to it } }.filterNot { it.second in known }
        assertTrue(dangling.isEmpty(), "these covered spot ids are in no seed file: $dangling")
    }

    @Test
    fun `a shop's structured stock survives the loader`() {
        val withStock = """
            {"schemaVersion":1,"spots":[
             {"id":"osm:node:2","name":"Slam City Skates","kind":"shop","geohash":"gcpvj0du",
              "brands":"Vans","carries":["brand:lovenskate"," ","brand:lovenskate"],"source":"osm"}]}
        """.trimIndent()
        val shop = SpotSeedLoader.parse(withStock).spots.single()
        assertEquals(listOf("brand:lovenskate"), shop.carries)
        assertEquals("Vans", shop.brands)
    }

    @Test
    fun `parks and shops merge into one directory`() {
        val merged = SpotSeedLoader.merge(listOf(parks, shops).map { SpotSeedLoader.parse(it) })
        assertEquals(2, merged.size)
        assertEquals(1, merged.count { it.kind == SpotVocabulary.KIND_SHOP })
        assertEquals("Vans", merged.single { it.kind == SpotVocabulary.KIND_SHOP }.brands)
    }

    @Test
    fun `a missing shops file leaves the parks alone`() {
        val merged = SpotSeedLoader.merge(listOf(SpotSeedLoader.parse(parks), SpotSeedLoader.parse("")))
        assertEquals(listOf("Wirksworth"), merged.map { it.name })
    }
}
