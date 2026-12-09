package dev.forgesworn.skative.ui.line

import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.ui.import.TrimSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A line's trim handles, against their neighbours (§35 session 12). */
class LineMarksTest {

    private val duration = 60_000L
    private val spans = listOf(
        Lines.Span(2_000, 5_000),
        Lines.Span(8_000, 12_000),
        Lines.Span(15_000, 18_000),
    )

    @Test
    fun `the floor on a trick is the single clip's floor`() {
        assertEquals(TrimSelection.MIN_CLIP_MS, Lines.MIN_SEGMENT_MS)
    }

    @Test
    fun `a trick's room runs from the one before to the one after`() {
        assertEquals(Lines.Span(5_000, 15_000), LineMarks.room(spans, 1, duration))
        assertEquals(Lines.Span(0, 8_000), LineMarks.room(spans, 0, duration))
        assertEquals(Lines.Span(12_000, duration), LineMarks.room(spans, 2, duration))
    }

    @Test
    fun `the end handle stops at the next trick`() {
        assertEquals(Lines.Span(8_000, 15_000), LineMarks.moved(spans, 1, 8_000, 40_000, duration))
    }

    @Test
    fun `the start handle stops at the previous trick`() {
        assertEquals(Lines.Span(5_000, 12_000), LineMarks.moved(spans, 1, 0, 12_000, duration))
    }

    @Test
    fun `a handle inside the room moves freely and the other one stays put`() {
        assertEquals(Lines.Span(8_000, 14_000), LineMarks.moved(spans, 1, 8_000, 14_000, duration))
        assertEquals(Lines.Span(6_500, 12_000), LineMarks.moved(spans, 1, 6_500, 12_000, duration))
    }

    @Test
    fun `a handle cannot close the trick below the floor`() {
        val end = LineMarks.moved(spans, 1, 8_000, 8_100, duration)
        val start = LineMarks.moved(spans, 1, 11_900, 12_000, duration)

        assertEquals(Lines.Span(8_000, 8_500), end)
        assertEquals(Lines.Span(11_500, 12_000), start)
    }

    @Test
    fun `the last trick may run to the end of the video, and no further`() {
        assertEquals(Lines.Span(15_000, duration), LineMarks.moved(spans, 2, 15_000, 90_000, duration))
    }

    @Test
    fun `whatever the handles do the marks still validate`() {
        val moved = LineMarks.moved(spans, 1, 8_000, 40_000, duration)
        val segments = spans.mapIndexed { i, s ->
            val span = if (i == 1) moved else s
            dev.forgesworn.skative.core.LineSegment("s$i", i, span.startMs, span.endMs, "ollie", "flat")
        }

        assertTrue(Lines.validate(segments, duration).isEmpty())
    }

    @Test
    fun `the window around a trick is the room, but never more than fifteen seconds either side`() {
        val tight = LineMarks.window(spans, 1, duration)
        assertEquals(5_000L, tight.startMs)
        assertEquals(15_000L, tight.endMs)

        val long = listOf(Lines.Span(0, 2_000), Lines.Span(40_000, 42_000))
        val window = LineMarks.window(long, 1, 200_000)
        assertEquals(41_000L - 15_000, window.startMs)
        assertEquals(41_000L + 15_000, window.endMs)
    }
}
