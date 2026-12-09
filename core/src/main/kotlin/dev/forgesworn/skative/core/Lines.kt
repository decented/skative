package dev.forgesworn.skative.core

import kotlinx.serialization.Serializable

/**
 * A line: the same rider doing several tricks, one after another, in a single
 * take (decisions-v0.2 §25o, §35 session 12).
 *
 * Structurally a [Train] with one rider. It keeps what a train keeps -- one
 * source video and a list of segments cut out of it, each tagged on its own --
 * and drops what only matters when several people are in the frame: there is no
 * rider on a segment and no offer to make or accept, because every segment is
 * the rider's own from the first tap.
 *
 * **Each trick is its own claim.** That was the open call in §25o, decided in
 * the session 12 plan: a line's ollie counts towards the ollie's bag like any
 * other clip, so the Bag, the trick pages, vouches, SKATE and suggestions need
 * to know nothing new. A line publishes nothing as a whole; the whole take can
 * go out through the share sheet, which is not a publication.
 *
 * Unlike a train the obstacle is **per segment** ([LineSegment.contextId]):
 * down the stairs, then the rail at the bottom, and the rider has not changed.
 * The sport, the spot and the session are the line's, because a take is one
 * session at one place.
 */
@Serializable
data class Line(
    val id: String,
    val sport: Sport,
    val sourceVideoId: String,
    val spotId: String? = null,
    val sessionId: String,
    val createdAt: Long,
    val segments: List<LineSegment> = emptyList(),
    /**
     * The filmer's own quarter turn, clockwise, from the add flow's rotate
     * control. Kept on the row so a retry after a save that died before its
     * first cut -- when there is no cut sibling to read the turn off -- cuts
     * the rest the way the filmer chose. Null on rows from before this was
     * kept: those fall back to reading a cut clip.
     */
    val rotation: Int? = null,
) {
    /** The part of the source the whole take covers, or null for a line with no segments. */
    val takeSpan: Lines.Span? get() = Lines.takeSpan(segments)
}

/**
 * One trick of a line: a half-open span `[startMs, endMs)` of the source and
 * what the rider did in it.
 *
 * [claimId] is the claim the trick became. It is null until the save has got as
 * far as that segment, which is how a save that died half way knows what is
 * still owed ([Lines.outstanding]). [clipId] is the clip cut for it, kept beside
 * the claim so a retry after a failed claim write does not cut it twice.
 */
@Serializable
data class LineSegment(
    val id: String,
    /** Position in the line, from 0, in time order. */
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String> = emptyList(),
    val outcome: Outcome = Outcome.LANDED,
    val claimId: String? = null,
    val clipId: String? = null,
    /** Why the last attempt to save this trick failed, in words the rider can act on, or null. */
    val lastError: String? = null,
) {
    val durationMs: Long get() = endMs - startMs
}

/**
 * The rules a line has to meet, and the arithmetic around its whole take.
 * Pure: no clock, no I/O, so it can be tested without a phone.
 */
object Lines {

    /**
     * The shortest a trick may be: the same floor the trim bar applies to a
     * single clip. Core cannot see the app's `TrimSelection`, so it is stated
     * here and a test in the app holds the two equal.
     */
    const val MIN_SEGMENT_MS = 500L

    /** A line is the same rider doing more than one thing; one trick is a clip. */
    const val MIN_SEGMENTS = 2

    /** A half-open span `[startMs, endMs)` of the source video. */
    data class Span(val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = endMs - startMs
    }

    enum class Problem {
        /** The span is shorter than [MIN_SEGMENT_MS] (which includes ending before it starts). */
        TOO_SHORT,

        /** The span starts before the video or ends after it. */
        OUT_OF_RANGE,

        /** The span starts before the previous one does. */
        OUT_OF_ORDER,

        /** The span shares a frame with an earlier one: one rider cannot do two tricks at once. */
        OVERLAP,
    }

    /**
     * What is wrong with the segment at [index], and the earlier one it clashes
     * with when a pair is at fault.
     */
    data class Fault(val index: Int, val problem: Problem, val otherIndex: Int? = null)

    /**
     * Every fault in [segments], against a source video [sourceDurationMs] long.
     * Empty means the marks are fine; [canSave] also asks for [MIN_SEGMENTS].
     *
     * At most one fault per segment, the first that applies in the order of
     * [Problem]: a segment that is too short is not also worth calling out of
     * range. Back to back is not an overlap, because spans are half-open.
     */
    fun validate(segments: List<LineSegment>, sourceDurationMs: Long): List<Fault> = buildList {
        segments.forEachIndexed { index, segment ->
            val previous = segments.getOrNull(index - 1)
            when {
                segment.endMs - segment.startMs < MIN_SEGMENT_MS -> add(Fault(index, Problem.TOO_SHORT))
                segment.startMs < 0 || segment.endMs > sourceDurationMs -> add(Fault(index, Problem.OUT_OF_RANGE))
                previous != null && segment.startMs < previous.startMs ->
                    add(Fault(index, Problem.OUT_OF_ORDER, otherIndex = index - 1))
                else -> {
                    val clash = segments.take(index).indexOfFirst { it.endMs > segment.startMs }
                    if (clash >= 0) add(Fault(index, Problem.OVERLAP, otherIndex = clash))
                }
            }
        }
    }

    /** Whether Save should be offered: enough tricks, and every mark makes sense. */
    fun canSave(segments: List<LineSegment>, sourceDurationMs: Long): Boolean =
        segments.size >= MIN_SEGMENTS && validate(segments, sourceDurationMs).isEmpty()

    /**
     * The stretch of the source the whole take covers: from the first trick's
     * start to the last one's end. This is what "Share the whole take" cuts.
     * Order-independent, so a caller holding the segments any way round gets
     * the same answer.
     */
    fun takeSpan(segments: List<LineSegment>): Span? {
        if (segments.isEmpty()) return null
        return Span(segments.minOf { it.startMs }, segments.maxOf { it.endMs })
    }

    /**
     * Where a trick starts and ends **within the take**, for a player showing
     * only the take (milliseconds from the take's own start).
     */
    fun withinTake(segment: LineSegment, take: Span): Span =
        Span(segment.startMs - take.startMs, segment.endMs - take.startMs)

    /**
     * The tricks a save still owes, in time order: those with no claim yet. A
     * retry does the rest and leaves the finished ones exactly as they are.
     */
    fun outstanding(segments: List<LineSegment>): List<LineSegment> =
        segments.filter { it.claimId == null }.sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.index }))

    /**
     * The next trick's default marks: starting where the last one ended, three
     * seconds long, clamped to the source. Null when there is no room left for
     * a trick of at least [MIN_SEGMENT_MS].
     */
    fun nextSpan(segments: List<LineSegment>, sourceDurationMs: Long, defaultMs: Long = 3_000L): Span? {
        val start = segments.maxOfOrNull { it.endMs } ?: 0L
        val end = minOf(start + defaultMs, sourceDurationMs)
        return if (end - start >= MIN_SEGMENT_MS) Span(start, end) else null
    }
}
