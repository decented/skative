package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The one piece of arithmetic in §19's live move: how long the take is. */
class LiveTakeTest {

    private val cap = 60

    @Test
    fun `a take is rounded up so the frame it stopped on is in the file`() {
        assertEquals(5, LiveTake.seconds(0, 4_200, cap))
        assertEquals(4, LiveTake.seconds(0, 4_000, cap))
    }

    @Test
    fun `a take is never zero seconds long`() {
        assertEquals(1, LiveTake.seconds(0, 0, cap))
        // A stop that somehow arrives before the start is still a take.
        assertEquals(1, LiveTake.seconds(1_000, 0, cap))
    }

    @Test
    fun `a take is never longer than the ring can hold`() {
        assertEquals(cap, LiveTake.seconds(0, 200_000, cap))
    }

    @Test
    fun `a take that outran the ring is one the screen should say so about`() {
        assertFalse(LiveTake.outranTheRing(0, 20_000, effectiveWindowSeconds = 34))
        assertTrue(LiveTake.outranTheRing(0, 40_000, effectiveWindowSeconds = 34))
    }
}
