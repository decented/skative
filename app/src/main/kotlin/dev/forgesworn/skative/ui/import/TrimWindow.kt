package dev.forgesworn.skative.ui.import

/**
 * The stretch of the source video the trim bar is currently showing: the
 * slider's value range, the filmstrip's twelve frames and the scrub's
 * ms-per-pixel all read from this one pair of times (decisions §25l).
 *
 * The problem it exists for: a three second cut out of a three minute video
 * puts both range handles inside the same pixel, where a pixel of travel is
 * seconds of video and the two handles fight for the same touch target. The
 * owner's fix is to zoom the *timeline* rather than the video, so the region
 * between the handles can be stretched across the width and the cut made
 * precisely.
 *
 * Every operation goes back through [of], so a window that has been zoomed and
 * panned about for a minute is still inside the source, still at least
 * [MIN_WINDOW_MS] wide, and still no wider than the source itself. Clamping
 * *slides* rather than truncates: a pan that runs off the end keeps the width
 * the rider zoomed to and stops at the end, instead of quietly zooming out.
 *
 * Pure: no Android, no Compose, no view model. It is handed fractions of a
 * width by the gesture and hands back times, which is the whole of the
 * ms <-> px conversion the trim bar needs.
 */
data class TrimWindow(val startMs: Long, val endMs: Long) {

    val durationMs: Long get() = endMs - startMs

    /** Whether this is a zoomed-in view of [sourceDurationMs] rather than the whole of it. */
    fun isZoomedIn(sourceDurationMs: Long): Boolean = durationMs < sourceDurationMs

    /**
     * Where [timeMs] sits across the window's width: 0 at its start, 1 at its
     * end. This is the playhead's x on both the filmstrip and the slider
     * track, which is what makes the two read as one control.
     */
    fun fractionOf(timeMs: Long): Float {
        if (durationMs <= 0L) return 0f
        return ((timeMs - startMs).toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /**
     * The selection as the slider may be *shown* it: both ends pulled inside
     * the window.
     *
     * Not cosmetic -- it is what keeps the screen from crashing. Material's
     * `RangeSliderState` coerces the start it is handed into
     * `valueRange.start..activeRangeEnd`, and `coerceIn` throws on an empty
     * range, so a window panned clear of the cut (pinch into the middle of a
     * three minute video whose selection is the first eight seconds) would
     * hand it a start above its own end and take the composition down with an
     * "Cannot coerce value to an empty range". Clamping both ends first means
     * the handles park on the edge the cut ran off, which is also the honest
     * picture: the cut is that way.
     *
     * The real selection is untouched; only the slider is told this. The
     * screen writes back just the handle the rider moved, so a parked handle
     * does not become the edge it is parked on.
     */
    fun shownRange(trimStartMs: Long, trimEndMs: Long): ClosedFloatingPointRange<Float> {
        val start = trimStartMs.coerceIn(startMs, endMs)
        val end = trimEndMs.coerceIn(start, endMs)
        return start.toFloat()..end.toFloat()
    }

    /** The time a fraction of the width lands on: a tap or a scrub, converted. */
    fun timeAt(fraction: Float): Long {
        val across = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        return startMs + (durationMs * across.toDouble()).toLong()
    }

    /**
     * A pinch, about the point the fingers are pinching around.
     *
     * [factor] is the gesture's own zoom -- above 1 the fingers are spreading,
     * which stretches less video across the same width, so the window gets
     * *narrower*. [focusFraction] is where the fingers are across the width;
     * the time under that point does not move, which is what makes a pinch
     * feel like it is holding the frame it started on.
     */
    fun zoomedBy(factor: Float, focusFraction: Float, sourceDurationMs: Long): TrimWindow {
        if (!factor.isFinite() || factor <= 0f) return this
        val focus = if (focusFraction.isFinite()) focusFraction.coerceIn(0f, 1f).toDouble() else 0.5
        val anchorMs = startMs + (durationMs * focus).toLong()
        val source = sourceDurationMs.coerceAtLeast(1L)
        val width = (durationMs / factor.toDouble()).toLong()
            .coerceIn(minimumWidthMs(source), source)
        val start = anchorMs - (width * focus).toLong()
        return of(start, start + width, source)
    }

    /**
     * A one-finger drag along a zoomed-in timeline, as a fraction of the
     * window's own width -- positive moves the window later, which is what a
     * finger dragging the frames to the left means.
     */
    fun pannedBy(deltaFraction: Float, sourceDurationMs: Long): TrimWindow {
        if (!deltaFraction.isFinite() || deltaFraction == 0f) return this
        val shift = (durationMs * deltaFraction.toDouble()).toLong()
        return of(startMs + shift, endMs + shift, sourceDurationMs)
    }

    companion object {
        /**
         * The narrowest the timeline goes.
         *
         * Two seconds is about a trick: narrower and the filmstrip's twelve
         * frames are the same frame twelve times, and a pinch that could run
         * to zero would let the rider lose the video entirely.
         */
        const val MIN_WINDOW_MS = 2_000L

        /** The whole source, which is what the trim bar opens on. */
        fun full(sourceDurationMs: Long): TrimWindow = TrimWindow(0L, sourceDurationMs.coerceAtLeast(1L))

        /** [MIN_WINDOW_MS], unless the source is shorter than that -- then it is the source. */
        fun minimumWidthMs(sourceDurationMs: Long): Long =
            minOf(MIN_WINDOW_MS, sourceDurationMs.coerceAtLeast(1L))

        /**
         * A window inside the source's bounds: the width first, clamped
         * between the minimum and the whole source, and then slid so it
         * begins somewhere the source actually has.
         */
        fun of(startMs: Long, endMs: Long, sourceDurationMs: Long): TrimWindow {
            val source = sourceDurationMs.coerceAtLeast(1L)
            val width = (endMs - startMs).coerceIn(minimumWidthMs(source), source)
            val start = startMs.coerceIn(0L, source - width)
            return TrimWindow(start, start + width)
        }
    }
}
