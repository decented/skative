package dev.forgesworn.skative.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §25f: the paper bag's pages, columns and ticks. */
class PaperBagLayoutTest {

    private val measure: TextMeasure = { text, size -> text.length * size * 0.5f }

    private fun family(name: String, count: Int, landed: (Int) -> Int = { 0 }) =
        PaperFamily(name, (1 until count + 1).map { PaperRow("$name trick $it", difficulty = it, bestLandedCount = landed(it)) })

    private fun layout(families: List<PaperFamily>, n: Int = 3) = PaperBagLayoutMaths.layout(
        families, n, "My Skate bag", "Printed 4 October 2026 · 1 in the bag · 2 landed",
        "Landed", "In the bag", "continued", measure,
    )

    private fun PaperPage.rows() = items.filterIsInstance<PaperItem.Row>()
    private fun PaperPage.headings() = items.filterIsInstance<PaperItem.Heading>()

    // ---- ticks ------------------------------------------------------------

    @Test
    fun `nothing landed ticks nothing`() {
        assertEquals(PaperTicks(false, 0), PaperBagLayoutMaths.ticksFor(0, 3))
    }

    @Test
    fun `one landed ticks Landed and one bag box`() {
        assertEquals(PaperTicks(true, 1), PaperBagLayoutMaths.ticksFor(1, 3))
        assertEquals(PaperTicks(true, 2), PaperBagLayoutMaths.ticksFor(2, 3))
    }

    @Test
    fun `the bag boxes stop at the riders setting`() {
        assertEquals(PaperTicks(true, 3), PaperBagLayoutMaths.ticksFor(3, 3))
        assertEquals(PaperTicks(true, 3), PaperBagLayoutMaths.ticksFor(9, 3))
        assertEquals(PaperTicks(true, 5), PaperBagLayoutMaths.ticksFor(9, 5))
        assertEquals(PaperTicks(true, 2), PaperBagLayoutMaths.ticksFor(3, 2))
    }

    // ---- columns ----------------------------------------------------------

    @Test
    fun `there are as many bag boxes as the setting and the columns fit the page`() {
        for (n in 2..5) {
            val c = PaperBagLayoutMaths.columns(n, "Landed", "In the bag", measure)
            assertEquals(n, c.bagBoxes.size)
            assertTrue(c.bagBoxes.last().right <= PaperBagLayoutMaths.PAGE_WIDTH - PaperBagLayoutMaths.MARGIN + 0.01f)
            assertTrue(c.bagBoxes.zipWithNext().all { (a, b) -> b.left - a.right == PaperBagLayoutMaths.BOX_GAP })
            assertTrue(c.landedBox.right < c.bagBoxes.first().left, "Landed is left of the bag boxes")
            assertTrue(c.difficultyRight < c.landedBox.left)
            assertTrue(c.nameWidth > 100f, "room for a name at n=$n: ${c.nameWidth}")
            assertEquals(PaperBagLayoutMaths.BOX, c.landedBox.width)
        }
    }

    @Test
    fun `column headings are centred over their boxes`() {
        val c = PaperBagLayoutMaths.columns(3, "Landed", "In the bag", measure)
        assertEquals(c.landedBox.centreX, c.landedLabelX, 0.01f)
        val bagMid = (c.bagBoxes.first().left + c.bagBoxes.last().right) / 2f
        assertEquals(bagMid, c.bagLabelX, 0.01f)
    }

    // ---- pages ------------------------------------------------------------

    @Test
    fun `a short list is one page with a header`() {
        val l = layout(listOf(family("Flip", 5), family("Grind", 4)))
        assertEquals(1, l.pages.size)
        assertTrue(l.pages[0].hasHeader)
        assertEquals(9, l.pages[0].rows().size)
        assertEquals(listOf("Flip", "Grind"), l.pages[0].headings().map { it.text })
        assertEquals("My Skate bag", l.title.text)
        assertTrue(l.subtitle.baseline > l.title.baseline)
        assertTrue(l.pages[0].items.first().let { it is PaperItem.Heading && it.y > l.subtitle.baseline })
    }

    @Test
    fun `every row is on the page and none overlap`() {
        val l = layout(listOf(family("Flip", 60), family("Grind", 40), family("Manual", 30)))
        assertTrue(l.pages.size >= 3)
        for (page in l.pages) {
            val tops = page.items.map { if (it is PaperItem.Row) it.y else (it as PaperItem.Heading).y }
            assertTrue(tops.zipWithNext().all { (a, b) -> b > a }, "ascending on page ${page.index}")
            assertTrue(page.rows().all { it.y + PaperBagLayoutMaths.ROW_PITCH <= PaperBagLayoutMaths.FOOTER_BASELINE }, "above the footer")
            assertTrue(page.items.all { (if (it is PaperItem.Row) it.y else (it as PaperItem.Heading).y) >= PaperBagLayoutMaths.MARGIN })
        }
        assertEquals(130, l.pages.sumOf { it.rows().size }, "every trick appears exactly once")
        assertEquals(l.pages.indices.toList(), l.pages.map { it.index })
        assertEquals(listOf(true), l.pages.map { it.hasHeader }.filter { it })
    }

    @Test
    fun `a family heading never sits alone at the foot of a page`() {
        // Sweep family sizes so a heading lands at every possible spot near the foot.
        for (firstSize in 20..50) {
            val l = layout(listOf(family("Flip", firstSize), family("Grind", 8)))
            for (page in l.pages) {
                val last = page.items.last()
                assertFalse(last is PaperItem.Heading, "page ${page.index} ends on a heading at firstSize=$firstSize")
            }
            // And a heading is always followed by a row on its page.
            for (page in l.pages) {
                page.items.forEachIndexed { i, item ->
                    if (item is PaperItem.Heading) assertTrue(page.items.getOrNull(i + 1) is PaperItem.Row)
                }
            }
        }
    }

    @Test
    fun `a family that runs over a page repeats its heading with continued`() {
        val l = layout(listOf(family("Flip", 80)))
        assertTrue(l.pages.size >= 2)
        assertEquals("Flip", l.pages[0].headings().single().text)
        assertEquals("Flip (continued)", l.pages[1].headings().single().text)
        assertTrue(l.pages[1].items.first() is PaperItem.Heading)
    }

    @Test
    fun `later pages start higher because they carry no header`() {
        val l = layout(listOf(family("Flip", 80)))
        val firstRowPage0 = l.pages[0].rows().first().y
        val firstRowPage1 = l.pages[1].rows().first().y
        assertTrue(firstRowPage1 < firstRowPage0)
        assertTrue(l.pages[1].labelBaseline < l.pages[0].labelBaseline)
        assertEquals(PaperBagLayoutMaths.MARGIN + PaperBagLayoutMaths.LABEL_SIZE, l.pages[1].labelBaseline, 0.01f)
    }

    @Test
    fun `rows carry their ticks and names are cut to the name column`() {
        val long = PaperFamily("Flip", listOf(
            PaperRow("Kickflip", 3, 4),
            PaperRow("A very long trick name that cannot possibly fit in the name column of an A5 page at nine points", 5, 0),
        ))
        val l = layout(listOf(long), n = 3)
        val rows = l.pages[0].rows()
        assertEquals(PaperTicks(true, 3), rows[0].ticks)
        assertEquals(3, rows[0].difficulty)
        assertEquals(PaperTicks(false, 0), rows[1].ticks)
        assertTrue(rows[1].name.endsWith("…"))
        assertTrue(measure(rows[1].name, PaperBagLayoutMaths.TEXT_SIZE) <= l.columns.nameWidth)
    }

    @Test
    fun `a family with no rows is skipped and an empty bag is still one page`() {
        val l = layout(listOf(PaperFamily("Flip", emptyList())))
        assertEquals(1, l.pages.size)
        assertTrue(l.pages[0].items.isEmpty())
    }

    @Test
    fun `an A5 page holds a few dozen rows`() {
        val l = layout(listOf(family("Flip", 80)))
        val onFirst = l.pages[0].rows().size
        assertTrue(onFirst in 30..45, "first page rows $onFirst")
        // 171 tricks at a 14 pt pitch is about 36 a page: five or six pages, not the plan's "2 to 4" (that assumed ~50 rows).
        val skate = layout((1..9).map { family("F$it", 19) })
        assertTrue(skate.pages.size in 5..7, "pages ${skate.pages.size}")
    }
}
