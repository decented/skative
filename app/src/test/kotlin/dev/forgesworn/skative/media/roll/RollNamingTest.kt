package dev.forgesworn.skative.media.roll

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

/** The name a kept roll lands in the gallery under, and when it says it was filmed. */
class RollNamingTest {

    private val london = ZoneId.of("Europe/London")

    @Test
    fun `a kept roll is named for the moment it was kept`() {
        // 2026-09-07 14:30:05 UTC, which is 15:30:05 in London.
        assertEquals(
            "roll-20260907-153005.mp4",
            RollNaming.fileName(atMillis = 1_788_791_405_000L, zone = london),
        )
    }

    @Test
    fun `the roll was filmed before the tap, not at it`() {
        val keptAt = 1_788_791_405_000L

        assertEquals(keptAt - 15_000L, RollNaming.capturedAt(keptAt, keptDurationMs = 15_000L))
    }
}
