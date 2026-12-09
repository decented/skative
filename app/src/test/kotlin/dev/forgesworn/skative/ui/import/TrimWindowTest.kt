package dev.forgesworn.skative.ui.import

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The trim bar's window maths (§25l): zoom about a focal point, pan, clamp to
 * the source, and the ms <-> fraction conversion the playhead and the scrub
 * both go through.
 *
 * The case the whole thing exists for is the last one: a three second cut out
 * of a three minute video, where a pixel of travel is seconds of video until
 * the timeline is zoomed.
 */
class TrimWindowTest {

    private val sourceMs = 180_000L

    @Test
    fun `opens on the whole source`() {
        val window = TrimWindow.full(sourceMs)
        assertEquals(0L, window.startMs)
        assertEquals(sourceMs, window.endMs)
        assertEquals(false, window.isZoomedIn(sourceMs))
    }

    @Test
    fun `a fraction of the width is a time in the window`() {
        val window = TrimWindow(10_000L, 20_000L)
        assertEquals(10_000L, window.timeAt(0f))
        assertEquals(15_000L, window.timeAt(0.5f))
        assertEquals(20_000L, window.timeAt(1f))
        // Out of range on either side is the edge, not a time off the bar.
        assertEquals(10_000L, window.timeAt(-0.5f))
        assertEquals(20_000L, window.timeAt(4f))
    }

    @Test
    fun `a time in the window is a fraction of the width`() {
        val window = TrimWindow(10_000L, 20_000L)
        assertEquals(0f, window.fractionOf(10_000L))
        assertEquals(0.5f, window.fractionOf(15_000L))
        assertEquals(1f, window.fractionOf(20_000L))
        // The playhead never leaves the bar, whatever the player says.
        assertEquals(0f, window.fractionOf(0L))
        assertEquals(1f, window.fractionOf(90_000L))
    }

    @Test
    fun `the time under the fingers does not move when they pinch`() {
        val window = TrimWindow(0L, 100_000L)
        val anchorMs = window.timeAt(0.25f)

        val zoomed = window.zoomedBy(factor = 2f, focusFraction = 0.25f, sourceDurationMs = sourceMs)

        assertEquals(50_000L, zoomed.durationMs)
        assertEquals(anchorMs, zoomed.timeAt(0.25f))
        assertEquals(12_500L, zoomed.startMs)
    }

    @Test
    fun `pinching in narrows the window and pinching out widens it`() {
        val window = TrimWindow(40_000L, 80_000L)

        val narrower = window.zoomedBy(2f, 0.5f, sourceMs)
        assertEquals(20_000L, narrower.durationMs)
        assertTrue(narrower.isZoomedIn(sourceMs))

        val wider = narrower.zoomedBy(0.5f, 0.5f, sourceMs)
        assertEquals(40_000L, wider.durationMs)
    }

    @Test
    fun `the window never shrinks below two seconds`() {
        var window = TrimWindow.full(sourceMs)
        repeat(20) { window = window.zoomedBy(4f, 0.5f, sourceMs) }

        assertEquals(TrimWindow.MIN_WINDOW_MS, window.durationMs)
        assertTrue(window.startMs >= 0L)
        assertTrue(window.endMs <= sourceMs)
    }

    @Test
    fun `a source shorter than the minimum window is the minimum window`() {
        val shortMs = 900L
        var window = TrimWindow.full(shortMs)
        window = window.zoomedBy(8f, 0.5f, shortMs)

        assertEquals(TrimWindow(0L, shortMs), window)
    }

    @Test
    fun `the window never grows past the source`() {
        var window = TrimWindow(1_000L, 3_000L)
        repeat(20) { window = window.zoomedBy(0.25f, 0.5f, sourceMs) }

        assertEquals(TrimWindow(0L, sourceMs), window)
    }

    @Test
    fun `panning moves the window by a fraction of its own width`() {
        val window = TrimWindow(10_000L, 20_000L)

        val later = window.pannedBy(0.5f, sourceMs)
        assertEquals(TrimWindow(15_000L, 25_000L), later)

        val earlier = later.pannedBy(-0.5f, sourceMs)
        assertEquals(window, earlier)
    }

    @Test
    fun `panning off the end stops at the end and keeps its width`() {
        val window = TrimWindow(170_000L, 180_000L)

        val past = window.pannedBy(5f, sourceMs)

        assertEquals(10_000L, past.durationMs)
        assertEquals(sourceMs, past.endMs)
    }

    @Test
    fun `panning off the front stops at zero and keeps its width`() {
        val window = TrimWindow(1_000L, 11_000L)

        val before = window.pannedBy(-5f, sourceMs)

        assertEquals(TrimWindow(0L, 10_000L), before)
    }

    @Test
    fun `a pinch at the far edge keeps the window inside the source`() {
        val window = TrimWindow(0L, sourceMs)

        val zoomed = window.zoomedBy(factor = 60f, focusFraction = 1f, sourceDurationMs = sourceMs)

        assertEquals(sourceMs, zoomed.endMs)
        assertEquals(3_000L, zoomed.durationMs)
        assertTrue(zoomed.startMs >= 0L)
    }

    @Test
    fun `a nonsense gesture leaves the window alone`() {
        val window = TrimWindow(10_000L, 20_000L)

        assertEquals(window, window.zoomedBy(0f, 0.5f, sourceMs))
        assertEquals(window, window.zoomedBy(Float.NaN, 0.5f, sourceMs))
        assertEquals(window, window.pannedBy(Float.NaN, sourceMs))
        assertEquals(window, window.pannedBy(0f, sourceMs))
    }

    @Test
    fun `a three second cut is a sliver of three minutes and wider than a pinched-in window`() {
        // The owner's case: at full zoom the two handles are 1/60th of the bar
        // apart -- the same pixel on a phone. Pinched to the minimum they are
        // most of it, which is what makes the cut placeable.
        val cutMs = 3_000L
        val full = TrimWindow.full(sourceMs)
        assertTrue(cutMs.toFloat() / full.durationMs < 0.02f)

        var window = full
        repeat(20) { window = window.zoomedBy(2f, 0.5f, sourceMs) }

        assertEquals(TrimWindow.MIN_WINDOW_MS, window.durationMs)
        assertTrue(cutMs.toFloat() / window.durationMs > 1f)
    }

    // --- shownRange: what the slider may be handed ------------------------
    //
    // Material coerces the start it is given into `valueRange.start .. end`,
    // and `coerceIn` throws on an empty range, so a window that has been
    // panned clear of the cut is a crash unless both ends are pulled in first.

    @Test
    fun `a window containing the cut shows the cut`() {
        val window = TrimWindow(0L, 60_000L)

        assertEquals(10_000f..20_000f, window.shownRange(10_000L, 20_000L))
    }

    @Test
    fun `a window overlapping the cut shows the part it has`() {
        val window = TrimWindow(15_000L, 40_000L)

        assertEquals(15_000f..20_000f, window.shownRange(10_000L, 20_000L))
    }

    @Test
    fun `a window entirely past the cut parks both handles on its start`() {
        // The crash: default trim of 0..8s on a three minute video, pinched
        // into the middle. Both handles land on the window's near edge, and
        // crucially the start is not above the end.
        val window = TrimWindow(8_500L, 171_000L)

        val shown = window.shownRange(0L, 8_000L)

        assertEquals(8_500f..8_500f, shown)
        assertTrue(shown.start <= shown.endInclusive)
        assertTrue(shown.start >= window.startMs.toFloat())
    }

    @Test
    fun `a window entirely before the cut parks both handles on its end`() {
        val window = TrimWindow(0L, 5_000L)

        val shown = window.shownRange(60_000L, 90_000L)

        assertEquals(5_000f..5_000f, shown)
        assertTrue(shown.start <= shown.endInclusive)
    }

    @Test
    fun `a shown range is never inverted, wherever the window is`() {
        val cut = 40_000L to 44_000L
        // Every window position across the source, at a few widths.
        for (width in listOf(2_000L, 10_000L, 90_000L, sourceMs)) {
            var start = 0L
            while (start + width <= sourceMs) {
                val shown = TrimWindow(start, start + width).shownRange(cut.first, cut.second)
                assertTrue(
                    shown.start <= shown.endInclusive,
                    "inverted at $start..${start + width}: $shown",
                )
                start += 1_000L
            }
        }
    }

    @Test
    fun `of clamps a window that came from nowhere sensible`() {
        assertEquals(TrimWindow(0L, sourceMs), TrimWindow.of(-50_000L, 500_000L, sourceMs))
        assertEquals(
            TrimWindow.MIN_WINDOW_MS,
            TrimWindow.of(5_000L, 5_010L, sourceMs).durationMs,
        )
        // A source that reported no duration still gets a bar rather than a point.
        assertTrue(TrimWindow.full(0L).durationMs > 0L)
    }
}
