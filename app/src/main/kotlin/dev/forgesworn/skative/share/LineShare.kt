package dev.forgesworn.skative.share

import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Lines

/**
 * "Share the whole take" (§25o, §35 session 12): what is cut out of the source
 * video and handed to the share sheet. Nothing is published; the whole take is
 * the rider's to send where they like, while each trick stays its own claim.
 *
 * Pure, so the span can be tested without a device.
 */
object LineShare {

    /**
     * The stretch of the source to cut: from the first trick's start to the
     * last one's end ([Lines.takeSpan]), held inside the video. Null when there
     * is nothing sensible to cut -- no tricks, or a span shorter than one trick
     * may be -- so the share button is simply not offered.
     */
    fun span(segments: List<LineSegment>, sourceDurationMs: Long): Lines.Span? {
        val take = Lines.takeSpan(segments) ?: return null
        val span = Lines.Span(take.startMs.coerceAtLeast(0), take.endMs.coerceAtMost(sourceDurationMs))
        return span.takeIf { it.durationMs >= Lines.MIN_SEGMENT_MS }
    }
}
