package dev.forgesworn.skative.ui.tutorial

import dev.forgesworn.skative.ui.import.TrimSelection
import dev.forgesworn.skative.ui.trick.TutorialUploads

/**
 * The upload flow's trim bar, with the tutorial's 3 minute cap on top of
 * [TrimSelection]'s floor (§29a). Kept here rather than in [TrimSelection],
 * which the clip, train and line flows share and which has no maximum.
 */
object TutorialTrim {

    /** A selection after a handle moved, and whether the cap stopped it. */
    data class Cut(val startMs: Long, val endMs: Long, val capped: Boolean) {
        val lengthMs: Long get() = endMs - startMs
    }

    /** Where the bar opens: the start of the source, as much of it as the cap allows. */
    fun opening(sourceDurationMs: Long): Cut {
        val end = minOf(sourceDurationMs.coerceAtLeast(1L), TutorialUploads.MAX_LENGTH_MS)
        return Cut(0L, end, capped = sourceDurationMs > TutorialUploads.MAX_LENGTH_MS)
    }

    /**
     * The selection after a handle moved: floored by [TrimSelection.moved], and
     * then the handle that moved is stopped where the cut would pass the cap.
     * The other handle stays as the rider placed it.
     */
    fun moved(current: Cut, startMs: Long, endMs: Long, sourceDurationMs: Long): Cut {
        val floored = TrimSelection.moved(current.startMs, current.endMs, startMs, endMs, sourceDurationMs)
        var start = floored.first
        var end = floored.last
        var capped = false
        if (end - start > TutorialUploads.MAX_LENGTH_MS) {
            capped = true
            // The mover is the end unless only the start changed, as TrimSelection reads it.
            if (endMs == current.endMs && startMs != current.startMs) {
                start = end - TutorialUploads.MAX_LENGTH_MS
            } else {
                end = start + TutorialUploads.MAX_LENGTH_MS
            }
        }
        return Cut(start, end, capped)
    }
}
