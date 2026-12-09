package dev.forgesworn.skative.ui.events

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * After one play-through, `dayOffset == lastOffset` (play stops there
 * deliberately) and a second tap on Play used to re-enter the `while
 * (playing && dayOffset < lastOffset)` loop with that already false: it
 * flipped `playing` back off within a frame and the button looked dead (P3,
 * review round 6). The same happened after dragging the slider past the
 * last event day. [TimelinePlayback.restartOffset] is the fix, isolated from
 * the map and the `LaunchedEffect` it drives.
 */
class TimelinePlaybackTest {

    @Test
    fun `play at the end restarts from the top`() {
        assertEquals(0f, TimelinePlayback.restartOffset(dayOffset = 60f, lastOffset = 60f))
    }

    @Test
    fun `dragged past the last event day also restarts from the top`() {
        assertEquals(0f, TimelinePlayback.restartOffset(dayOffset = 45f, lastOffset = 30f))
    }

    @Test
    fun `play part-way through carries on from where it is`() {
        assertEquals(12f, TimelinePlayback.restartOffset(dayOffset = 12f, lastOffset = 30f))
    }

    @Test
    fun `play at exactly today with something later carries on from today`() {
        assertEquals(0f, TimelinePlayback.restartOffset(dayOffset = 0f, lastOffset = 30f))
    }
}
