package dev.forgesworn.skative.core

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which clock "Open now" is read against (§12, review round 2).
 *
 * A park's `opening_hours` is in the park's own local time -- OSM syntax has
 * no zone in it, because a sign on a gate does not need one. It was being
 * evaluated against the *device's* zone, so a rider checking whether their
 * local park is open while on holiday in Spain, or an emigrant looking up the
 * park they grew up at, got an answer an hour or eight out. At the edges of
 * the day that is the difference between "Open now" and a wasted journey.
 *
 * §12's seed is GB, so Europe/London is the default; a spot may say otherwise
 * with its own `tz`, which is what a directory that outgrows GB will need.
 */
class SpotZoneTest {

    private fun spot(tz: String? = null) = Spot(
        id = "osm:way:1",
        name = "Rampworx",
        kind = "indoor",
        hours = "Mo-Su 10:00-22:00",
        tz = tz,
    )

    @Test
    fun `a spot with nothing to say is read in the seed's own zone`() {
        assertEquals(ZoneId.of("Europe/London"), SpotZone.of(spot()))
        assertEquals(ZoneId.of("Europe/London"), SpotZone.SEED_ZONE)
    }

    @Test
    fun `a spot that names its zone is read in that one`() {
        assertEquals(ZoneId.of("Europe/Madrid"), SpotZone.of(spot("Europe/Madrid")))
    }

    @Test
    fun `a zone this build has never heard of falls back rather than throwing`() {
        // A `tz` tag arrives on a stranger's kind 30581.
        for (bad in listOf("", "   ", "Mars/Olympus", "../../etc/passwd", "GMT+not-a-number")) {
            assertEquals(ZoneId.of("Europe/London"), SpotZone.of(spot(bad)), "'$bad'")
        }
    }

    @Test
    fun `open now does not follow the rider abroad`() {
        // 21:30 in London on a summer evening: the park is open. The rider is
        // in Sydney, where it is already half past six the next morning.
        val hours = OpeningHours.parse("Mo-Su 10:00-22:00")
        val at = Instant.parse("2026-07-18T20:30:00Z")

        assertTrue(hours.isOpenAt(at, SpotZone.of(spot())) == true)
        assertFalse(hours.isOpenAt(at, ZoneId.of("Australia/Sydney")) == true)
    }
}
