package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrainSegmentsTest {

    private val ada = KeyGen.randomSigner().pubkeyHex
    private val bo = KeyGen.randomSigner().pubkeyHex

    private fun segment(startMs: Long, endMs: Long, rider: String) =
        TrainSegments.Segment(TrainSegments.Span(startMs, endMs), rider)

    @Test
    fun `a span round trips through the segment tag`() {
        val span = TrainSegments.Span(1_500, 9_250)
        assertEquals("1500|9250", span.tagValue())
        assertEquals(span, TrainSegments.parseSpan(span.tagValue()))
        assertEquals(7_750, span.durationMs)
    }

    @Test
    fun `a malformed segment tag parses to null`() {
        listOf(
            "",
            "1500",
            "|",
            "1500|",
            "|9250",
            "a|b",
            "1500|9250|extra",
            "-1|9250",
            "9250|1500",
            "1500|1500",
            "1500 | 9250",
        ).forEach { assertNull(TrainSegments.parseSpan(it), "expected null for '$it'") }
        assertNull(TrainSegments.parseSpan(null))
    }

    @Test
    fun `ordered segments inside the clip are valid`() {
        val segments = listOf(
            segment(0, 4_000, ada),
            segment(4_000, 9_000, bo),
            segment(9_000, 12_000, ada),
        )
        assertEquals(emptyList<TrainSegments.Fault>(), TrainSegments.validate(segments, durationMs = 12_000))
        assertTrue(TrainSegments.isValid(segments, durationMs = 12_000))
    }

    @Test
    fun `one rider cannot be in two places at once`() {
        val segments = listOf(
            segment(0, 5_000, ada),
            segment(4_000, 8_000, ada),
        )
        assertEquals(
            listOf(TrainSegments.Fault(1, TrainSegments.Problem.RIDER_OVERLAP, otherIndex = 0)),
            TrainSegments.validate(segments, durationMs = 10_000),
        )
        assertFalse(TrainSegments.isValid(segments, durationMs = 10_000))
    }

    @Test
    fun `the same rider may be filmed back to back`() {
        // Spans are half-open, so one ending where the next begins is not an
        // overlap -- that is what a trimmed timeline looks like.
        val segments = listOf(
            segment(0, 5_000, ada),
            segment(5_000, 8_000, ada),
        )
        assertEquals(emptyList<TrainSegments.Fault>(), TrainSegments.validate(segments, durationMs = 10_000))
    }

    @Test
    fun `two riders may overlap because that is what a train is`() {
        val segments = listOf(
            segment(0, 5_000, ada),
            segment(1_000, 6_000, bo),
        )
        assertEquals(emptyList<TrainSegments.Fault>(), TrainSegments.validate(segments, durationMs = 10_000))
    }

    @Test
    fun `case is not a different rider`() {
        val segments = listOf(
            segment(0, 5_000, ada),
            segment(4_000, 8_000, ada.uppercase()),
        )
        assertEquals(
            listOf(TrainSegments.Fault(1, TrainSegments.Problem.RIDER_OVERLAP, otherIndex = 0)),
            TrainSegments.validate(segments, durationMs = 10_000),
        )
    }

    @Test
    fun `a segment outside the clip is out of range`() {
        assertEquals(
            listOf(TrainSegments.Fault(0, TrainSegments.Problem.OUT_OF_RANGE)),
            TrainSegments.validate(listOf(segment(-1, 5_000, ada)), durationMs = 10_000),
        )
        assertEquals(
            listOf(TrainSegments.Fault(0, TrainSegments.Problem.OUT_OF_RANGE)),
            TrainSegments.validate(listOf(segment(5_000, 10_001, ada)), durationMs = 10_000),
        )
        // Ending exactly at the last frame is in range.
        assertEquals(emptyList<TrainSegments.Fault>(), TrainSegments.validate(listOf(segment(5_000, 10_000, ada)), durationMs = 10_000))
    }

    @Test
    fun `an empty or backwards span is flagged before anything else`() {
        assertEquals(
            listOf(TrainSegments.Fault(0, TrainSegments.Problem.EMPTY_SPAN)),
            TrainSegments.validate(listOf(segment(5_000, 5_000, ada)), durationMs = 10_000),
        )
        assertEquals(
            listOf(TrainSegments.Fault(0, TrainSegments.Problem.EMPTY_SPAN)),
            TrainSegments.validate(listOf(segment(6_000, 5_000, ada)), durationMs = 10_000),
        )
    }

    @Test
    fun `segments that go backwards down the timeline are out of order`() {
        val segments = listOf(
            segment(4_000, 8_000, ada),
            segment(0, 3_000, bo),
        )
        assertEquals(
            listOf(TrainSegments.Fault(1, TrainSegments.Problem.OUT_OF_ORDER, otherIndex = 0)),
            TrainSegments.validate(segments, durationMs = 10_000),
        )
    }

    @Test
    fun `a train with no segments is valid`() {
        assertEquals(emptyList<TrainSegments.Fault>(), TrainSegments.validate(emptyList(), durationMs = 10_000))
    }
}
