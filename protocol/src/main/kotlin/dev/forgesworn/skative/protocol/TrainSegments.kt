package dev.forgesworn.skative.protocol

/**
 * The segment arithmetic behind a train (decisions v0.2 §15).
 *
 * A train is one source video that several riders appear in: the filmer marks
 * in and out on a timeline and says who is riding. Each mark becomes a
 * **segment**, and the segments are what later become claims -- the filmer's
 * own directly, a friend's as a [ClipOffer].
 *
 * Two rules from §15 are the whole of the validation here: segments are
 * **ordered**, and they "may overlap in time but not share a rider". The
 * second is the one that matters. Two riders overlapping is not a mistake, it
 * is the point of a train -- a follow line has both of them on screen at once.
 * One rider overlapping themselves is always a mistake, because a person
 * cannot be doing two tricks at the same moment, and left unchecked it would
 * mint two claims for one trick.
 *
 * Spans are **half-open**, `[start, end)`, in milliseconds from the start of
 * the source video. That is what makes a trimmed timeline work: a segment
 * ending exactly where the next begins shares no frame with it, so back to
 * back is not an overlap.
 *
 * Everything here is pure: no signing, no clock, no I/O. The timeline UI lives
 * in the app, and this is the part of it that has to be right.
 */
object TrainSegments {

    /** The separator in the `segment` tag: `start|end`. */
    const val SEPARATOR: Char = '|'

    /** A half-open span `[startMs, endMs)` of the source video. */
    data class Span(val startMs: Long, val endMs: Long) {

        val durationMs: Long get() = endMs - startMs

        /** The `segment` tag's value, `start|end`. */
        fun tagValue(): String = "$startMs$SEPARATOR$endMs"

        /** Whether this span shares any frame with [other]. */
        fun overlaps(other: Span): Boolean = startMs < other.endMs && other.startMs < endMs
    }

    /** A span with the rider it is a record of. */
    data class Segment(val span: Span, val riderPubkey: String)

    /** What is wrong with a segment. */
    enum class Problem {
        /** The span ends where it starts, or before it. */
        EMPTY_SPAN,

        /** The span starts before the video or ends after it. */
        OUT_OF_RANGE,

        /** The span starts before the one in front of it in the list. */
        OUT_OF_ORDER,

        /** The same rider is in two segments that share a frame. */
        RIDER_OVERLAP,
    }

    /** One [Problem] with the segment at [index], naming [otherIndex] when a pair is at fault. */
    data class Fault(val index: Int, val problem: Problem, val otherIndex: Int? = null)

    /**
     * Reads a `segment` tag. Returns null for anything that is not `start|end`
     * with two non-negative integers in ascending order -- an offer arrives
     * from a relay, so a malformed span must not throw.
     */
    fun parseSpan(value: String?): Span? {
        if (value == null) return null
        val parts = value.split(SEPARATOR)
        if (parts.size != 2) return null
        // toLongOrNull would accept a leading `+` and surrounding space is not
        // something this format ever writes, so both are refused rather than
        // silently normalised.
        val start = parts[0].takeIf { DIGITS.matches(it) }?.toLongOrNull() ?: return null
        val end = parts[1].takeIf { DIGITS.matches(it) }?.toLongOrNull() ?: return null
        return if (end <= start) null else Span(start, end)
    }

    /**
     * Every [Fault] in [segments] against a source video of [durationMs].
     *
     * Empty rather than a boolean because the timeline needs to say *which*
     * mark is wrong. At most one fault is reported per segment: an empty span
     * is nonsense before it is out of range, and a rider overlap is worth
     * saying once. [isValid] is the yes-or-no form.
     */
    fun validate(segments: List<Segment>, durationMs: Long): List<Fault> = buildList {
        segments.forEachIndexed { index, segment ->
            val span = segment.span
            val previous = segments.getOrNull(index - 1)
            when {
                span.endMs <= span.startMs -> add(Fault(index, Problem.EMPTY_SPAN))
                span.startMs < 0 || span.endMs > durationMs -> add(Fault(index, Problem.OUT_OF_RANGE))
                previous != null && span.startMs < previous.span.startMs ->
                    add(Fault(index, Problem.OUT_OF_ORDER, otherIndex = index - 1))
                else -> {
                    val clash = segments.take(index).indexOfFirst {
                        it.riderPubkey.hexEquals(segment.riderPubkey) && it.span.overlaps(span)
                    }
                    if (clash >= 0) add(Fault(index, Problem.RIDER_OVERLAP, otherIndex = clash))
                }
            }
        }
    }

    fun isValid(segments: List<Segment>, durationMs: Long): Boolean = validate(segments, durationMs).isEmpty()

    private val DIGITS = Regex("^\\d+$")
}
