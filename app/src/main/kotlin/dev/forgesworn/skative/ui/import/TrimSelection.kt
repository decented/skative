package dev.forgesworn.skative.ui.import

/**
 * What the two trim handles are allowed to do to each other.
 *
 * The one rule so far is a floor on the clip's length. It did not matter much
 * while the bar always spanned the whole source -- the two handles were so far
 * apart in pixels that closing them to nothing took deliberate effort -- but
 * §25l's pinch can put two seconds of video across the whole width, and there
 * a flick of a handle is a clip with no trick in it. The floor is applied to
 * *the handle that moved*: it stops [MIN_CLIP_MS] short of the other one
 * rather than shoving the other one along, because the rider is placing one
 * end and has already placed the other.
 *
 * Pure, and separate from [TrimWindow] because it is about the selection
 * rather than about what is on screen: the window can be pinched to anything
 * without the cut changing, and the cut can be changed without the window
 * moving.
 */
object TrimSelection {

    /**
     * The shortest clip worth writing. Half a second is already too short to
     * read as a trick; it is here as a floor against a slip, not as a
     * judgement about what is worth keeping.
     */
    const val MIN_CLIP_MS = 500L

    /** [MIN_CLIP_MS], unless the whole source is shorter -- then the source is the floor. */
    fun minimumClipMs(sourceDurationMs: Long): Long =
        minOf(MIN_CLIP_MS, sourceDurationMs.coerceAtLeast(1L))

    /**
     * The selection after a handle moved, floored.
     *
     * [currentStartMs]/[currentEndMs] are what the selection was, which is how
     * this tells which handle the rider has hold of: the one whose value
     * changed. That handle is clamped to stop [minimumClipMs] short of the
     * other and to stay inside the source; **the other handle is returned
     * exactly as it came in**, because the rider is placing one end and has
     * already placed the other. When both changed -- which only happens if
     * something set the pair outright -- the end is treated as the mover.
     */
    fun moved(
        currentStartMs: Long,
        currentEndMs: Long,
        startMs: Long,
        endMs: Long,
        sourceDurationMs: Long,
    ): LongRange {
        val source = sourceDurationMs.coerceAtLeast(1L)
        val floor = minimumClipMs(source)
        val movedStart = startMs != currentStartMs
        val movedEnd = endMs != currentEndMs
        return when {
            // Only ever the moved handle. The `minOf`/`maxOf` are there so
            // that a handle with no room left -- the other one is already
            // inside the floor of an edge -- simply does not move, rather than
            // shoving the handle the rider is not holding.
            movedEnd -> startMs..endMs.coerceIn(minOf(startMs + floor, source), source)
            movedStart -> startMs.coerceIn(0L, maxOf(0L, endMs - floor))..endMs
            // Nothing moved: not this function's business to tidy up.
            else -> startMs..endMs
        }
    }
}
