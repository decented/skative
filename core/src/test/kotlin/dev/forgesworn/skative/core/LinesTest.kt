package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A line's marks, and the arithmetic around its whole take (§25o, §35 session 12). */
class LinesTest {

    private fun seg(index: Int, start: Long, end: Long, claimId: String? = null) = LineSegment(
        id = "seg-$index",
        index = index,
        startMs = start,
        endMs = end,
        trickId = "ollie",
        contextId = "flat",
        claimId = claimId,
    )

    private val duration = 20_000L

    @Test
    fun `two ordered tricks inside the source are a line`() {
        val segments = listOf(seg(0, 1_000, 4_000), seg(1, 5_000, 9_000))

        assertEquals(emptyList(), Lines.validate(segments, duration))
        assertTrue(Lines.canSave(segments, duration))
    }

    @Test
    fun `one trick is a clip rather than a line`() {
        val segments = listOf(seg(0, 1_000, 4_000))

        assertEquals(emptyList(), Lines.validate(segments, duration))
        assertFalse(Lines.canSave(segments, duration), "a line is more than one trick")
        assertFalse(Lines.canSave(emptyList(), duration))
    }

    @Test
    fun `back to back is not an overlap`() {
        val segments = listOf(seg(0, 1_000, 4_000), seg(1, 4_000, 6_000))

        assertEquals(emptyList(), Lines.validate(segments, duration))
    }

    @Test
    fun `a trick that shares a frame with the one before is an overlap`() {
        val faults = Lines.validate(listOf(seg(0, 1_000, 4_000), seg(1, 3_999, 6_000)), duration)

        assertEquals(listOf(Lines.Fault(1, Lines.Problem.OVERLAP, otherIndex = 0)), faults)
    }

    @Test
    fun `a trick starting before the previous one is out of order`() {
        val faults = Lines.validate(listOf(seg(0, 5_000, 8_000), seg(1, 1_000, 4_000)), duration)

        assertEquals(listOf(Lines.Fault(1, Lines.Problem.OUT_OF_ORDER, otherIndex = 0)), faults)
    }

    @Test
    fun `half a second is the floor`() {
        assertEquals(
            emptyList(),
            Lines.validate(listOf(seg(0, 0, 500), seg(1, 600, 1_100)), duration),
        )
        val faults = Lines.validate(listOf(seg(0, 0, 499), seg(1, 600, 1_100)), duration)
        assertEquals(listOf(Lines.Fault(0, Lines.Problem.TOO_SHORT)), faults)
    }

    @Test
    fun `a trick that ends before it starts is too short, not out of range`() {
        val faults = Lines.validate(listOf(seg(0, 4_000, 1_000), seg(1, 5_000, 8_000)), duration)

        assertEquals(listOf(Lines.Fault(0, Lines.Problem.TOO_SHORT)), faults)
    }

    @Test
    fun `a trick has to be inside the source`() {
        val past = Lines.validate(listOf(seg(0, 1_000, 4_000), seg(1, 19_000, 20_001)), duration)
        val before = Lines.validate(listOf(seg(0, -1, 3_000), seg(1, 4_000, 6_000)), duration)

        assertEquals(listOf(Lines.Fault(1, Lines.Problem.OUT_OF_RANGE)), past)
        assertEquals(listOf(Lines.Fault(0, Lines.Problem.OUT_OF_RANGE)), before)
    }

    @Test
    fun `every bad trick is reported once`() {
        val faults = Lines.validate(
            listOf(seg(0, 0, 100), seg(1, 1_000, 30_000), seg(2, 500, 3_000)),
            duration,
        )

        assertEquals(listOf(0, 1, 2), faults.map { it.index })
        assertEquals(
            listOf(Lines.Problem.TOO_SHORT, Lines.Problem.OUT_OF_RANGE, Lines.Problem.OUT_OF_ORDER),
            faults.map { it.problem },
        )
    }

    // ---- the whole take ---------------------------------------------------

    @Test
    fun `the take runs from the first trick's start to the last one's end`() {
        val segments = listOf(seg(0, 2_000, 4_000), seg(1, 5_000, 7_000), seg(2, 8_000, 12_500))

        assertEquals(Lines.Span(2_000, 12_500), Lines.takeSpan(segments))
        assertEquals(10_500, Lines.takeSpan(segments)?.durationMs)
    }

    @Test
    fun `the take does not depend on the order the tricks are held in`() {
        val segments = listOf(seg(0, 2_000, 4_000), seg(1, 5_000, 7_000), seg(2, 8_000, 12_500))

        assertEquals(Lines.takeSpan(segments), Lines.takeSpan(segments.reversed()))
    }

    @Test
    fun `a line with no tricks has no take`() {
        assertNull(Lines.takeSpan(emptyList()))
    }

    @Test
    fun `a line knows its own take`() {
        val line = Line(
            id = "line-1", sport = Sport.SKATE, sourceVideoId = "s", sessionId = "x", createdAt = 1,
            segments = listOf(seg(0, 2_000, 4_000), seg(1, 5_000, 7_000)),
        )

        assertEquals(Lines.Span(2_000, 7_000), line.takeSpan)
    }

    @Test
    fun `a trick's place within the take is measured from the take's own start`() {
        val take = Lines.Span(2_000, 12_500)

        assertEquals(Lines.Span(0, 2_000), Lines.withinTake(seg(0, 2_000, 4_000), take))
        assertEquals(Lines.Span(6_000, 10_500), Lines.withinTake(seg(2, 8_000, 12_500), take))
    }

    // ---- what a save still owes -------------------------------------------

    @Test
    fun `a retry owes only the tricks with no claim, in time order`() {
        val segments = listOf(
            seg(0, 1_000, 3_000, claimId = "claim-0"),
            seg(2, 8_000, 9_000),
            seg(1, 4_000, 6_000),
        )

        assertEquals(listOf("seg-1", "seg-2"), Lines.outstanding(segments).map { it.id })
    }

    @Test
    fun `the next trick starts where the last one ended`() {
        val segments = listOf(seg(0, 1_000, 4_000), seg(1, 5_000, 7_000))

        assertEquals(Lines.Span(7_000, 10_000), Lines.nextSpan(segments, duration))
        assertEquals(Lines.Span(0, 3_000), Lines.nextSpan(emptyList(), duration))
    }

    @Test
    fun `the next trick stops at the end of the source, and is not offered with no room`() {
        assertEquals(Lines.Span(18_500, 20_000), Lines.nextSpan(listOf(seg(0, 0, 18_500)), duration))
        assertNull(Lines.nextSpan(listOf(seg(0, 0, 19_800)), duration), "200 ms is not a trick")
    }
}
