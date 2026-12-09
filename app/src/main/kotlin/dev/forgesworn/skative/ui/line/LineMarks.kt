package dev.forgesworn.skative.ui.line

import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.ui.import.TrimSelection
import dev.forgesworn.skative.ui.import.TrimWindow
import kotlin.math.max
import kotlin.math.min

/**
 * What a line's trim handles may do (§35 session 12), on top of the single-clip
 * trim's own rules.
 *
 * The one-clip bar ([TrimSelection]) only knows about the source: a floor on
 * the length and the video's two ends. A line has neighbours. A trick's handles
 * stay inside the room between the end of the trick before it and the start of
 * the one after, because one rider cannot do two tricks at once and
 * [Lines.validate] would refuse the save; stopping the handle there is kinder
 * than letting it cross and showing an error afterwards.
 *
 * Pure, over spans in time order, so it can be tested without a screen.
 */
internal object LineMarks {

    /** The stretch of source trick [index] may occupy: from the previous trick's end to the next one's start. */
    fun room(spans: List<Lines.Span>, index: Int, sourceDurationMs: Long): Lines.Span =
        Lines.Span(
            startMs = spans.getOrNull(index - 1)?.endMs ?: 0L,
            endMs = spans.getOrNull(index + 1)?.startMs ?: sourceDurationMs,
        )

    /**
     * Trick [index] after a handle was dragged to [startMs]/[endMs]: floored
     * by [TrimSelection.moved], then kept inside [room]. Only the handle that
     * moved is ever limited; the other is returned as it was.
     */
    fun moved(spans: List<Lines.Span>, index: Int, startMs: Long, endMs: Long, sourceDurationMs: Long): Lines.Span {
        val current = spans[index]
        val room = room(spans, index, sourceDurationMs)
        val floored = TrimSelection.moved(current.startMs, current.endMs, startMs, endMs, sourceDurationMs)
        val movedEnd = endMs != current.endMs
        return if (movedEnd) {
            // The end may not pass the next trick, nor leave less than the floor.
            Lines.Span(current.startMs, min(floored.last, room.endMs).coerceAtLeast(current.startMs + TrimSelection.MIN_CLIP_MS))
        } else {
            Lines.Span(max(floored.first, room.startMs).coerceAtMost(current.endMs - TrimSelection.MIN_CLIP_MS), current.endMs)
        }
    }

    /**
     * The part of the video the handles are shown against: the room around the
     * trick, but no more than [HALF_WINDOW_MS] either side of it, so that on a
     * long take the handles stay precise ([TrimWindow] is the same zoomed bar
     * the single-clip trim uses).
     */
    fun window(spans: List<Lines.Span>, index: Int, sourceDurationMs: Long): TrimWindow {
        val current = spans[index]
        val room = room(spans, index, sourceDurationMs)
        val half = max(HALF_WINDOW_MS, current.durationMs)
        val mid = (current.startMs + current.endMs) / 2
        return TrimWindow.of(max(room.startMs, mid - half), min(room.endMs, mid + half), sourceDurationMs)
    }

    const val HALF_WINDOW_MS = 15_000L
}
