package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Get coached" (decisions-v0.2 §21f).
 *
 * The rule is one sentence -- "coaches who cover a spot the rider has used" --
 * and everything worth testing about it is what it does *not* do: it does not
 * rank, it does not widen to an area, and it does not offer a coach who covers
 * somewhere the rider has never been.
 */
class GetCoachedTest {

    private val oxhey = Spot(id = "osm:way:1", name = "Oxhey", kind = SpotVocabulary.KIND_PARK)
    private val hemel = Spot(id = "osm:way:2", name = "The XC", kind = SpotVocabulary.KIND_PARK)
    private val elsewhere = Spot(id = "osm:way:3", name = "Livingston", kind = SpotVocabulary.KIND_PARK)

    private fun coach(id: String, name: String, covers: List<String>, sports: List<String> = emptyList()) = Spot(
        id = id,
        name = name,
        kind = SpotVocabulary.KIND_COACH,
        sports = sports,
        formats = listOf("1to1"),
        covers = covers,
    )

    private val abc = coach("coach:abc", "ABC Skateboarding", listOf("osm:way:1", "osm:way:2"), listOf("skate"))
    private val tricktech = coach("coach:tt", "Trick Tech", listOf("osm:way:1"), listOf("skate", "bmx"))
    private val faraway = coach("coach:far", "Faraway", listOf("osm:way:3"))
    private val roamer = coach("coach:roam", "Roamer", emptyList()).copy(geohash = "gcpt")

    private val directory = listOf(oxhey, hemel, elsewhere, abc, tricktech, faraway, roamer)

    @Test
    fun `a coach is offered only for a spot the rider has actually used`() {
        assertEquals(
            listOf("ABC Skateboarding", "Trick Tech"),
            SpotCoaches.coveringAnyOf(directory, listOf("osm:way:1")).map { it.name },
        )
        assertEquals(
            listOf("ABC Skateboarding"),
            SpotCoaches.coveringAnyOf(directory, listOf("osm:way:2")).map { it.name },
        )
    }

    @Test
    fun `a rider who has been nowhere is offered nobody`() {
        assertEquals(emptyList(), SpotCoaches.coveringAnyOf(directory, emptyList()).map { it.name })
    }

    @Test
    fun `an area is not a spot the rider has used`() {
        // A precision-4 cell is a county. "This coach might be within fifty
        // miles of somewhere you have skated" is not what §21f asked for.
        assertTrue(SpotCoaches.coveringAnyOf(directory, listOf("osm:way:1")).none { it.id == roamer.id })
    }

    @Test
    fun `the list is in name order, because it is not a ranking`() {
        // Ordering by how many of the rider's spots a coach covers would read
        // as a recommendation, and Skative does not recommend coaches.
        val all = SpotCoaches.coveringAnyOf(directory, listOf("osm:way:1", "osm:way:2", "osm:way:3"))
        assertEquals(listOf("ABC Skateboarding", "Faraway", "Trick Tech"), all.map { it.name })
    }
}
