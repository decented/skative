package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which spot kinds default a lesson's "weather dependent" switch on (§21b). */
class SpotVocabularyTest {

    @Test
    fun `a classic concrete park is open to the sky, so it defaults weather dependent on`() {
        // A classic spot is hand-curated rather than OSM-sourced (§13), but
        // that says nothing about whether it has a roof -- most of them are
        // exactly the kind of outdoor concrete this switch exists for, and a
        // coach's session there was reading as indifferent to rain.
        assertTrue(SpotVocabulary.isOutdoorKind("classic"))
    }

    @Test
    fun `an indoor park and a shop are not outdoors`() {
        assertFalse(SpotVocabulary.isOutdoorKind("indoor"))
        assertFalse(SpotVocabulary.isOutdoorKind("shop"))
    }

    @Test
    fun `a classic park under a roof is not outdoors`() {
        // Radlands, Northampton: kind "classic", and indoors. The kind alone
        // said "open to the sky" and a coach's lesson there went out warning
        // parents it might be cancelled for rain.
        val radlands = Spot(
            id = "classic:radlands-northampton",
            name = "Radlands",
            kind = "classic",
            geohash = "gcqwn",
            indoor = true,
        )
        assertFalse(SpotVocabulary.isOutdoors(radlands))
        assertTrue(SpotVocabulary.isOutdoorKind(radlands.kind), "the kind on its own still says outdoors")
    }

    @Test
    fun `a classic park with nothing said about a roof is taken as outdoors`() {
        val open = Spot(id = "classic:whatever", name = "Somewhere", kind = "classic", geohash = "gcqwn")
        assertTrue(SpotVocabulary.isOutdoors(open))
        assertFalse(
            SpotVocabulary.isOutdoors(open.copy(kind = "shop")),
            "a shop is not outdoors however clear the sky",
        )
    }
}
