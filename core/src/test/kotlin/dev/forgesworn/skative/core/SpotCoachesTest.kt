package dev.forgesworn.skative.core

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Coaches in the directory (decisions-v0.2 §21a).
 *
 * Three things are being pinned here, and each of them is a rule somebody
 * could get wrong later:
 *
 * - the link between a coach and a spot lives on the **coach**, so both
 *   directions are derived from one list and cannot disagree;
 * - "Coaches" is its own filter chip, so a rider ticking "Builders &
 *   suppliers" does not get lessons and a rider ticking "Parks" does not lose
 *   parks to it;
 * - the shipped seed actually parses, because a hand-curated file is a file
 *   somebody typed.
 */
class SpotCoachesTest {

    private val park = Spot(id = "osm:way:1", name = "The XC", kind = SpotVocabulary.KIND_PARK, geohash = "gcpwms75")
    private val otherPark = Spot(id = "osm:way:2", name = "Baldwins Lane", kind = SpotVocabulary.KIND_PARK)
    private val coach = Spot(
        id = "coach:abc",
        name = "ABC Skateboarding",
        kind = SpotVocabulary.KIND_COACH,
        formats = listOf("1to1", "group"),
        minRiders = 3,
        ages = listOf("5-8", "adults"),
        covers = listOf("osm:way:1"),
    )
    private val roamer = Spot(
        id = "coach:trick-tech",
        name = "Trick Tech",
        kind = SpotVocabulary.KIND_COACH,
        formats = listOf("1to1"),
        geohash = "gcpt",
    )
    private val directory = listOf(park, otherPark, coach, roamer)

    @Test
    fun `a coach listing is recognised, and nothing else is`() {
        assertTrue(SpotCoaches.isCoach(coach.kind))
        assertTrue(SpotCoaches.isCoach("COACH"), "kind is free text off the wire and case is not part of it")
        assertFalse(SpotCoaches.isCoach(park.kind))
        assertFalse(SpotCoaches.isCoach(SpotVocabulary.KIND_BUILDER))
    }

    @Test
    fun `the coaches of the directory come back in name order`() {
        assertEquals(listOf("ABC Skateboarding", "Trick Tech"), SpotCoaches.coaches(directory).map { it.name })
    }

    @Test
    fun `both directions of the link come off the coach's own list`() {
        assertEquals(listOf("ABC Skateboarding"), SpotCoaches.coveringSpot(directory, "osm:way:1").map { it.name })
        assertEquals(emptyList(), SpotCoaches.coveringSpot(directory, "osm:way:2").map { it.name })
        assertEquals(listOf("The XC"), SpotCoaches.coveredSpots(directory, coach).map { it.name })
    }

    @Test
    fun `an area is not a covered spot`() {
        // A precision-4 cell is a county. "This coach might be within fifty
        // miles" is not the sentence a spot page's "Coaching here" should make,
        // so a roaming coach with no list covers nothing in particular.
        assertFalse(SpotCoaches.coversSpot(roamer, "osm:way:1"))
        assertTrue(SpotCoaches.coveringSpot(directory, "osm:way:1").none { it.id == roamer.id })
    }

    @Test
    fun `a covered id nothing on the device matches is dropped rather than drawn blank`() {
        val stranger = coach.copy(covers = listOf("osm:way:1", "osm:way:99999"))
        assertEquals(listOf("The XC"), SpotCoaches.coveredSpots(directory, stranger).map { it.name })
    }

    @Test
    fun `get coached lists every coach covering somewhere the rider has been`() {
        assertEquals(
            listOf("ABC Skateboarding"),
            SpotCoaches.coveringAnyOf(directory, listOf("osm:way:1", "osm:way:2")).map { it.name },
        )
        assertEquals(emptyList(), SpotCoaches.coveringAnyOf(directory, emptyList()).map { it.name })
        assertEquals(emptyList(), SpotCoaches.coveringAnyOf(directory, listOf("  ")).map { it.name })
    }

    @Test
    fun `the format line says the minimum only for a group`() {
        assertEquals("One to one · Group, needs 3", SpotCoaches.formatLine(coach))
        assertEquals("One to one", SpotCoaches.formatLine(roamer), "a minimum on a one-to-one means nothing")
        assertEquals(null, SpotCoaches.formatLine(park), "an empty chip row is worse than none")
    }

    @Test
    fun `Coaches is its own filter group, and it takes nothing from the others`() {
        assertEquals(SpotKindGroup.COACHES, SpotKindGroup.of(SpotVocabulary.KIND_COACH))
        assertEquals(SpotKindGroup.BUSINESSES, SpotKindGroup.of(SpotVocabulary.KIND_BUILDER))
        assertEquals(SpotKindGroup.PARKS, SpotKindGroup.of(SpotVocabulary.KIND_PARK))

        val filtered = SpotFilters.apply(
            spots = directory,
            filter = SpotFilter(kinds = setOf(SpotKindGroup.COACHES)),
            now = Instant.parse("2026-09-09T12:00:00Z"),
            zone = ZoneId.of("Europe/London"),
            today = LocalDate.of(2026, 9, 9),
        )
        assertEquals(listOf("ABC Skateboarding", "Trick Tech"), filtered.map { it.name })
    }

    @Test
    fun `the shipped coaches seed parses into claimable coach listings`() {
        val text = File("../catalogue/spots/coaches-gb.json").readText()
        val seed = SpotSeedLoader.parse(text)
        assertTrue(seed.spots.size >= 2, "expected the shipped coaches directory, got ${seed.spots.size}")
        assertTrue(
            seed.spots.all { SpotCoaches.isCoach(it.kind) },
            "every entry is a coach: " + seed.spots.filterNot { SpotCoaches.isCoach(it.kind) }.map { it.id },
        )
        assertTrue(
            seed.spots.all { it.id.startsWith("coach:") },
            "coach ids are `coach:<slug>`: " + seed.spots.filterNot { it.id.startsWith("coach:") }.map { it.id },
        )
        // A coach with no domain can only be claimed through §12's verifier
        // fallback, and that is now wired up -- but a website is still what
        // lets them do it themselves, so the seed carries one for each.
        assertTrue(seed.spots.all { !it.website.isNullOrBlank() })
        assertTrue(seed.spots.all { it.formats.isNotEmpty() }, "a coach who teaches no way is not a listing")
        val abc = seed.spots.single { it.id == "coach:abc-skateboarding" }
        assertTrue(abc.covers.isNotEmpty(), "ABC names the spots it covers, which is what 'Coaching here' reads")
        assertTrue(abc.ages.isNotEmpty())
    }

    @Test
    fun `a coach's covered spots survive the seed loader, blanks and duplicates removed`() {
        val seed = SpotSeedLoader.parse(
            """
            {"schemaVersion":1,"spots":[
             {"id":"coach:x","name":"X","kind":"coach","formats":["group"," ","group"],
              "minRiders":3,"ages":["5-8"," "],"covers":["osm:way:1"," ","osm:way:1"]}]}
            """.trimIndent(),
        )
        val loaded = seed.spots.single()
        assertEquals(listOf("group"), loaded.formats)
        assertEquals(listOf("5-8"), loaded.ages)
        assertEquals(listOf("osm:way:1"), loaded.covers)
        assertEquals(3, loaded.minRiders)
    }
}
