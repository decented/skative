package dev.forgesworn.skative.ui.import

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The floor on a clip's length, and which handle it is applied to.
 *
 * It matters now because §25l's pinch can put two seconds of video across the
 * whole width: at that zoom a flick closes the two handles onto each other,
 * and a near-zero cut is a failed export three steps later.
 */
class TrimSelectionTest {

    private val sourceMs = 180_000L

    @Test
    fun `an ordinary move is left alone`() {
        val cut = TrimSelection.moved(
            currentStartMs = 10_000L,
            currentEndMs = 20_000L,
            startMs = 10_000L,
            endMs = 18_000L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(10_000L..18_000L, cut)
    }

    @Test
    fun `the end handle stops half a second past the start`() {
        val cut = TrimSelection.moved(
            currentStartMs = 10_000L,
            currentEndMs = 20_000L,
            // dragged right back onto the start handle
            startMs = 10_000L,
            endMs = 10_020L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(10_000L..10_500L, cut)
        assertEquals(TrimSelection.MIN_CLIP_MS, cut.last - cut.first)
    }

    @Test
    fun `the start handle stops half a second short of the end`() {
        val cut = TrimSelection.moved(
            currentStartMs = 10_000L,
            currentEndMs = 20_000L,
            startMs = 19_900L,
            endMs = 20_000L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(19_500L..20_000L, cut)
        assertEquals(TrimSelection.MIN_CLIP_MS, cut.last - cut.first)
    }

    @Test
    fun `the handle that did not move keeps its value`() {
        // The parked-handle case: the end is far outside the shown window and
        // the rider nudges the start. The end must come back untouched.
        val cut = TrimSelection.moved(
            currentStartMs = 1_000L,
            currentEndMs = 170_000L,
            startMs = 2_000L,
            endMs = 170_000L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(2_000L..170_000L, cut)
    }

    @Test
    fun `the floor never pushes a handle outside the source`() {
        val atTheEnd = TrimSelection.moved(
            currentStartMs = 179_000L,
            currentEndMs = sourceMs,
            startMs = 179_000L,
            endMs = 179_010L,
            sourceDurationMs = sourceMs,
        )
        assertTrue(atTheEnd.last <= sourceMs)
        assertTrue(atTheEnd.first >= 0L)

        val atTheStart = TrimSelection.moved(
            currentStartMs = 0L,
            currentEndMs = 400L,
            startMs = 390L,
            endMs = 400L,
            sourceDurationMs = sourceMs,
        )
        assertTrue(atTheStart.first >= 0L)
    }

    @Test
    fun `a source shorter than the floor is its own floor`() {
        val shortMs = 300L

        assertEquals(shortMs, TrimSelection.minimumClipMs(shortMs))

        val cut = TrimSelection.moved(
            currentStartMs = 0L,
            currentEndMs = shortMs,
            startMs = 0L,
            endMs = 10L,
            sourceDurationMs = shortMs,
        )

        // The whole of it, rather than a refusal the rider cannot act on.
        assertEquals(0L..shortMs, cut)
    }

    @Test
    fun `nothing moved is nothing changed`() {
        val cut = TrimSelection.moved(
            currentStartMs = 10_000L,
            currentEndMs = 10_100L,
            startMs = 10_000L,
            endMs = 10_100L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(10_000L..10_100L, cut)
    }

    @Test
    fun `a pair set outright is floored from the start`() {
        val cut = TrimSelection.moved(
            currentStartMs = 0L,
            currentEndMs = 8_000L,
            startMs = 30_000L,
            endMs = 30_100L,
            sourceDurationMs = sourceMs,
        )

        assertEquals(30_000L..30_500L, cut)
    }

    @Test
    fun `no drag on a two second window can close the cut to nothing`() {
        // The case the floor exists for: the whole width is two seconds, so a
        // handle can be thrown right across the selection in one movement.
        var start = 90_000L
        var end = 91_000L
        for (target in 90_000L..91_000L step 50L) {
            val cut = TrimSelection.moved(start, end, start, target, sourceMs)
            start = cut.first
            end = cut.last
            assertTrue(
                end - start >= TrimSelection.MIN_CLIP_MS,
                "collapsed to ${end - start}ms dragging the end to $target",
            )
        }
    }
}
