package dev.forgesworn.skative.share

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §25b and §37a: the layout maths behind the bag picture, the sticker tile and the title card. */
class ShareLayoutTest {

    /** Every character is half the font size wide. */
    private val measure: TextMeasure = { text, size -> text.length * size * 0.5f }

    // ---- text -------------------------------------------------------------

    @Test
    fun `text that fits is left alone`() {
        assertEquals("Kickflip", ShareText.ellipsize("Kickflip", 100f, 20f, measure))
    }

    @Test
    fun `text that is too wide is cut with an ellipsis and then fits`() {
        val cut = ShareText.ellipsize("Switch Backside Kickflip to fakie", 100f, 20f, measure)
        assertTrue(cut.endsWith("…"), cut)
        assertTrue(measure(cut, 20f) <= 100f, cut)
        assertTrue(cut.length > 1, "keeps something")
    }

    @Test
    fun `fit shrinks first and cuts only at the minimum`() {
        val shrunk = ShareText.fit("Kickflip", 70f, 20f, 10f, measure)
        assertEquals("Kickflip", shrunk.text)
        assertTrue(shrunk.sizePx < 20f && shrunk.sizePx >= 10f)
        assertTrue(measure(shrunk.text, shrunk.sizePx) <= 70f)

        val cut = ShareText.fit("Switch Backside Kickflip to fakie", 70f, 20f, 10f, measure)
        assertEquals(10f, cut.sizePx)
        assertTrue(cut.text.endsWith("…"))
    }

    @Test
    fun `wrap breaks at words and cuts the last line when out of lines`() {
        val lines = ShareText.wrap("Switch Backside Kickflip to fakie on Ledge", 100f, 20f, 3, measure)
        assertEquals(3, lines.size)
        assertTrue(lines.all { measure(it, 20f) <= 100f }, lines.toString())
        assertTrue(lines.last().endsWith("…"), lines.toString())
        assertEquals("Switch", lines.first().substringBefore(" "))

        val whole = ShareText.wrap("Kickflip", 200f, 20f, 3, measure)
        assertEquals(listOf("Kickflip"), whole)
        assertEquals(emptyList(), ShareText.wrap("   ", 200f, 20f, 3, measure))
    }

    @Test
    fun `a word wider than a line is cut on its own line`() {
        val lines = ShareText.wrap("Supercalifragilistic ok", 80f, 20f, 3, measure)
        assertTrue(lines.all { measure(it, 20f) <= 80f }, lines.toString())
        assertTrue(lines.first().endsWith("…"))
    }

    @Test
    fun `sample size halves while the short side stays at or above the target`() {
        assertEquals(2, ShareText.sampleSize(600, 600, 300))
        assertEquals(1, ShareText.sampleSize(600, 600, 301))
        assertEquals(1, ShareText.sampleSize(200, 200, 300))
        assertEquals(4, ShareText.sampleSize(1200, 1200, 300))
        assertEquals(2, ShareText.sampleSize(1200, 600, 300), "the short side decides")
    }

    // ---- the tile ---------------------------------------------------------

    private val tileRect = ShareRect(48f, 100f, 360f, 100f + ShareLayout.tileHeight(312f))

    @Test
    fun `a tile is a square sticker with two lines of text under it`() {
        val tile = ShareLayout.tile(tileRect, "Kickflip", "Ledge", "In the bag", measure)
        assertEquals(tileRect.left, tile.image.left)
        assertEquals(tileRect.right, tile.image.right)
        assertEquals(tile.image.width, tile.image.height, "square")
        assertEquals(tileRect.top, tile.image.top)
        assertTrue(tile.title.baseline > tile.image.bottom)
        assertNotNull(tile.subtitle)
        assertTrue(tile.subtitle!!.baseline > tile.title.baseline)
        assertTrue(tile.subtitle!!.baseline < tileRect.bottom, "the text is inside the tile")
    }

    @Test
    fun `the badge sits inside the sticker's top-right corner and is as wide as its label`() {
        val tile = ShareLayout.tile(tileRect, "Kickflip", null, "In the bag", measure)
        val badge = assertNotNull(tile.badge)
        assertTrue(badge.pill.right < tile.image.right)
        assertTrue(badge.pill.top > tile.image.top)
        assertTrue(badge.pill.left > tile.image.left)
        assertTrue(badge.textX > badge.pill.left && badge.textX < badge.pill.right)
        val longer = ShareLayout.tile(tileRect, "Kickflip", null, "In the bag now", measure).badge!!
        assertTrue(longer.pill.width > badge.pill.width)
        assertEquals("In the bag", badge.label)
    }

    @Test
    fun `no badge and no subtitle when there is none`() {
        val tile = ShareLayout.tile(tileRect, "Kickflip", " ", null, measure)
        assertNull(tile.badge)
        assertNull(tile.subtitle)
    }

    @Test
    fun `a long trick name shrinks or cuts to stay inside the tile`() {
        val tile = ShareLayout.tile(tileRect, "Switch Backside Kickflip to fakie over the gap", "Ledge", null, measure)
        val width = measure(tile.title.text, tile.title.sizePx)
        assertTrue(tile.title.x + width <= tileRect.right, "title ends at ${tile.title.x + width}")
    }

    @Test
    fun `tiles scale with their width`() {
        val small = ShareLayout.tile(ShareRect(0f, 0f, 156f, ShareLayout.tileHeight(156f)), "Kickflip", "Ledge", "Landed", measure)
        val big = ShareLayout.tile(tileRect, "Kickflip", "Ledge", "Landed", measure)
        assertTrue(small.title.sizePx < big.title.sizePx)
        assertEquals(ShareLayout.tileHeight(312f) / 2f, ShareLayout.tileHeight(156f), 0.01f)
    }

    // ---- the picture ------------------------------------------------------

    @Test
    fun `tiles are chosen in the bag first, then landed, and capped at 24`() {
        val inBag = (1..10).map { "b$it" }
        val landed = (1..20).map { "l$it" }
        val chosen = ShareLayout.selectTiles(inBag, landed)
        assertEquals(24, chosen.shown.size)
        assertEquals(inBag, chosen.shown.take(10))
        assertEquals("l14", chosen.shown.last())
        assertEquals(6, chosen.more)

        val small = ShareLayout.selectTiles(listOf("a"), listOf("b"))
        assertEquals(listOf("a", "b"), small.shown)
        assertEquals(0, small.more)

        val onlyBag = ShareLayout.selectTiles((1..30).map { "b$it" }, emptyList())
        assertEquals(24, onlyBag.shown.size)
        assertTrue(onlyBag.shown.all { it.startsWith("b") })
        assertEquals(6, onlyBag.more)
    }

    @Test
    fun `the picture is 1080 wide with three columns inside the margins`() {
        val layout = ShareLayout.bagImage("Sam's Skate bag", "3 in the bag · 7 landed", 7, null, measure)
        assertEquals(1080, layout.width)
        assertEquals(7, layout.tiles.size)
        val columns = layout.tiles.map { it.left }.distinct().sorted()
        assertEquals(3, columns.size)
        assertTrue(layout.tiles.all { it.left >= 0f && it.right <= 1080f })
        // Row-major: the first three share a top, the fourth is lower.
        assertEquals(layout.tiles[0].top, layout.tiles[2].top)
        assertTrue(layout.tiles[3].top > layout.tiles[0].bottom, "a gutter between rows")
        assertEquals(layout.tiles[0].left, layout.tiles[3].left)
        // Equal gutters and margins.
        val gutter = layout.tiles[1].left - layout.tiles[0].right
        assertEquals(gutter, layout.tiles[2].left - layout.tiles[1].right, 0.01f)
        assertEquals(layout.tiles[0].left, 1080f - layout.tiles[2].right, 0.01f)
    }

    @Test
    fun `the picture is as tall as its rows`() {
        val one = ShareLayout.bagImage("My Skate bag", "1 in the bag · 0 landed", 1, null, measure)
        val three = ShareLayout.bagImage("My Skate bag", "1 in the bag · 0 landed", 3, null, measure)
        val four = ShareLayout.bagImage("My Skate bag", "1 in the bag · 0 landed", 4, null, measure)
        assertEquals(one.height, three.height, "one row either way")
        assertTrue(four.height > three.height)
        val last = four.tiles.last()
        assertTrue(four.height > last.bottom, "room under the last row")
        // The header sits above the grid.
        assertTrue(four.title.baseline < four.subtitle.baseline)
        assertTrue(four.subtitle.baseline < four.tiles.first().top)
    }

    @Test
    fun `a full picture is eight rows and the overflow line goes under them`() {
        val without = ShareLayout.bagImage("My Skate bag", "s", 24, null, measure)
        val with = ShareLayout.bagImage("My Skate bag", "s", 24, "+ 6 more in the app", measure)
        assertEquals(24, with.tiles.size)
        val overflow = assertNotNull(with.overflow)
        assertTrue(overflow.baseline > with.tiles.last().bottom)
        assertTrue(with.height > without.height)
        assertTrue(with.height > overflow.baseline)
        assertNull(without.overflow)
        assertEquals("+ 6 more in the app", overflow.text)
    }

    @Test
    fun `a long header shrinks to the width`() {
        val layout = ShareLayout.bagImage("Bartholomew-Alexander Montgomery-Smythe's Skate bag", "s", 1, null, measure)
        assertTrue(layout.title.x + measure(layout.title.text, layout.title.sizePx) <= 1080f - 48f)
    }

    // ---- a title card -----------------------------------------------------

    @Test
    fun `a title card centres its label and puts the rule above it`() {
        val card = ShareLayout.titleCard(1080, 1920, "Kickflip", null, measure)
        assertEquals(1, card.lines.size)
        assertEquals(540f, card.lines[0].x)
        assertEquals(540f, card.rule.centreX, 0.01f)
        assertTrue(card.rule.bottom < card.lines[0].baseline - card.lines[0].sizePx * 0.5f)
        // The block is centred vertically, give or take a line.
        val mid = (card.rule.top + card.lines.last().baseline) / 2f
        assertTrue(kotlin.math.abs(mid - 960f) < 100f, "mid $mid")
    }

    @Test
    fun `a long label wraps to at most three lines inside the card`() {
        val card = ShareLayout.titleCard(1080, 1080, "Switch Backside Kickflip to fakie on Ledge at Southbank", "Ledge", measure)
        val titleLines = card.lines.filter { it.sizePx == card.lines[0].sizePx }
        assertTrue(titleLines.size in 2..3, titleLines.toString())
        assertTrue(card.lines.all { it.x - measure(it.text, it.sizePx) / 2f >= 0f })
        assertTrue(card.lines.all { measure(it.text, it.sizePx) <= 1080f * 0.84f + 0.01f })
        // The subtitle is the smallest line and the last.
        assertEquals("Ledge", card.lines.last().text)
        assertTrue(card.lines.last().sizePx < card.lines[0].sizePx)
    }

    @Test
    fun `a landscape card sizes its text from the short side`() {
        val portrait = ShareLayout.titleCard(1080, 1920, "Kickflip", null, measure)
        val landscape = ShareLayout.titleCard(1920, 1080, "Kickflip", null, measure)
        assertEquals(portrait.lines[0].sizePx, landscape.lines[0].sizePx, 0.01f)
        assertEquals(960f, landscape.lines[0].x)
    }
}
