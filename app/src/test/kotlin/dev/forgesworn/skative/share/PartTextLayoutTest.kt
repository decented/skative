package dev.forgesworn.skative.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The part editor's overlay bitmaps (§37a.2, §37a.3): tight, at the frame's own scale. */
class PartTextLayoutTest {

    private val measure: TextMeasure = { text, size -> text.length * size * 0.5f }

    @Test
    fun `a short text is one line at six percent of the short side`() {
        val layout = PartTextLayout.text("Southbank", 1920, 1080, measure)
        assertEquals(listOf("Southbank"), layout.lines)
        assertEquals(1080 * 0.06f, layout.sizePx, 0.01f)
        assertTrue(layout.width < 1920 / 2)
        assertEquals(0, layout.width % 2)
        assertEquals(0, layout.height % 2)
    }

    @Test
    fun `a long text wraps to two lines and never runs wider than the frame`() {
        val text = "Switch backside kickflip down the big four at the bank on a cold Sunday"
        val layout = PartTextLayout.text(text, 1080, 1920, measure)
        assertTrue(layout.lines.size <= 2)
        assertTrue(layout.width <= 1080, "${layout.width}")
        assertTrue(layout.sizePx >= 1080 * 0.06f * 0.7f - 0.01f)
    }

    @Test
    fun `the date stamp is one line, smaller than text, with room for its glow`() {
        val layout = PartTextLayout.dateStamp("OCT 04 2026", 1440, 1080, measure)
        assertEquals(listOf("OCT 04 2026"), layout.lines)
        assertEquals(1080 * 0.045f, layout.sizePx, 0.01f)
        assertTrue(layout.width > measure("OCT 04 2026", layout.sizePx))
        assertTrue(layout.height > layout.sizePx)
    }
}
