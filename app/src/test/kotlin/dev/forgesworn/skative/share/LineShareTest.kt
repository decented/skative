package dev.forgesworn.skative.share

import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Lines
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Sharing the whole take cuts from the first trick's start to the last one's end (§35 session 12). */
class LineShareTest {

    private fun seg(index: Int, start: Long, end: Long) =
        LineSegment(id = "s$index", index = index, startMs = start, endMs = end, trickId = "ollie", contextId = "flat")

    private val segments = listOf(seg(0, 2_000, 4_000), seg(1, 6_000, 8_000), seg(2, 10_000, 13_500))

    @Test
    fun `the span is the first trick's start to the last one's end`() {
        assertEquals(Lines.Span(2_000, 13_500), LineShare.span(segments, 60_000))
    }

    @Test
    fun `the order the tricks are held in does not matter`() {
        assertEquals(LineShare.span(segments, 60_000), LineShare.span(segments.reversed(), 60_000))
    }

    @Test
    fun `the span is held inside the video`() {
        assertEquals(Lines.Span(2_000, 12_000), LineShare.span(segments, 12_000))
    }

    @Test
    fun `no tricks, or nothing worth cutting, offers no share`() {
        assertNull(LineShare.span(emptyList(), 60_000))
        assertNull(LineShare.span(segments, 2_100), "a video that ends 100 ms into the first trick")
    }

    @Test
    fun `the file is named for the minute it was made`() {
        assertEquals("line-20261004-1530.mp4", ShareNames.lineFile(LocalDateTime.of(2026, 10, 4, 15, 30, 59)))
    }
}
