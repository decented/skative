package dev.forgesworn.skative.ui.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Where the player is in its rows, and where each swipe goes (navigation
 * overhaul §2): moves on both axes, the edges, a row's memory, and the rows
 * changing underneath.
 */
class ShelfCursorTest {

    private val rows = listOf(
        Shelf("a", "Latest", listOf("a1", "a2", "a3")),
        Shelf("b", "Landed", listOf("b1", "b2")),
        Shelf("c", "Sketchy", listOf("c1")),
    )

    private fun ShelfCursor.at(): Pair<String?, String?> = current?.id to currentId

    // ---- start ---------------------------------------------------------------

    @Test
    fun `the start is the named row, at the tapped clip`() {
        assertEquals(1 to 1, ShelfCursor.startPosition(rows, "b", "b2"))
    }

    @Test
    fun `with no row named, the first row holding the clip`() {
        assertEquals(1 to 1, ShelfCursor.startPosition(rows, null, "b2"))
        // A row id this build does not have is the same as none.
        assertEquals(1 to 1, ShelfCursor.startPosition(rows, "gone", "b2"))
    }

    @Test
    fun `a clip found nowhere opens the first row at its first clip`() {
        assertEquals(0 to 0, ShelfCursor.startPosition(rows, null, "deleted"))
    }

    @Test
    fun `a named row that does not hold the clip gives way to the row that does`() {
        // Review P3-4: the screen and the player disagreed about the row; the tapped clip wins.
        assertEquals(1 to 1, ShelfCursor.startPosition(rows, "a", "b2"))
    }

    @Test
    fun `a named row and a clip found nowhere opens the tapped row at its first clip`() {
        assertEquals(1 to 0, ShelfCursor.startPosition(rows, "b", "deleted"))
        assertEquals(0 to 0, ShelfCursor.startPosition(rows, "gone", "deleted"))
    }

    @Test
    fun `a clip id matches whatever its case`() {
        val addresses = listOf(Shelf("deck", "Friends", listOf("30580:ABC:x", "30580:abc:y")))
        assertEquals(0 to 1, ShelfCursor.startPosition(addresses, null, "30580:ABC:Y"))
    }

    @Test
    fun `empty rows are not rows the player can stop on`() {
        val cursor = ShelfCursor.start(listOf(Shelf("empty", "Nothing", emptyList())) + rows, "empty", "a1")
        assertEquals(listOf("a", "b", "c"), cursor.shelves.map { it.id })
        assertEquals("a" to "a1", cursor.at())
    }

    // ---- moves ---------------------------------------------------------------

    @Test
    fun `left and right walk the row, up and down change row`() {
        var cursor = ShelfCursor.start(rows, "a", "a1")
        cursor = cursor.move(ShelfMove.NEXT_CLIP)
        assertEquals("a" to "a2", cursor.at())
        cursor = cursor.move(ShelfMove.NEXT_ROW)
        // A row entered for the first time opens on its first clip, the leftmost on screen.
        assertEquals("b" to "b1", cursor.at())
        cursor = cursor.move(ShelfMove.PREVIOUS_ROW)
        assertEquals("a" to "a2", cursor.at())
    }

    @Test
    fun `nothing wraps, the edges stay where they are`() {
        val first = ShelfCursor.start(rows, "a", "a1")
        assertFalse(first.canMove(ShelfMove.PREVIOUS_CLIP))
        assertFalse(first.canMove(ShelfMove.PREVIOUS_ROW))
        assertSame(first, first.move(ShelfMove.PREVIOUS_CLIP))
        assertSame(first, first.move(ShelfMove.PREVIOUS_ROW))

        val endOfRow = ShelfCursor.start(rows, "a", "a3")
        assertFalse(endOfRow.canMove(ShelfMove.NEXT_CLIP))
        assertEquals("a" to "a3", endOfRow.move(ShelfMove.NEXT_CLIP).at())

        val lastRow = ShelfCursor.start(rows, "c", "c1")
        assertFalse(lastRow.canMove(ShelfMove.NEXT_ROW))
        assertTrue(lastRow.canMove(ShelfMove.PREVIOUS_ROW))
        assertEquals("c" to "c1", lastRow.move(ShelfMove.NEXT_ROW).at())
    }

    @Test
    fun `each row remembers the clip it was left on, both ways`() {
        var cursor = ShelfCursor.start(rows, "a", "a3")
        cursor = cursor.move(ShelfMove.NEXT_ROW).move(ShelfMove.NEXT_CLIP)
        assertEquals("b" to "b2", cursor.at())
        cursor = cursor.move(ShelfMove.PREVIOUS_ROW)
        assertEquals("a" to "a3", cursor.at(), "up then down returns to the clip that was left")
        cursor = cursor.move(ShelfMove.NEXT_ROW)
        assertEquals("b" to "b2", cursor.at())
        cursor = cursor.move(ShelfMove.NEXT_ROW).move(ShelfMove.PREVIOUS_ROW)
        assertEquals("b" to "b2", cursor.at())
    }

    @Test
    fun `the target of a row move is where the row would open`() {
        val cursor = ShelfCursor.start(rows, "a", "a2").move(ShelfMove.NEXT_ROW).move(ShelfMove.NEXT_CLIP)
            .move(ShelfMove.PREVIOUS_ROW)
        // Back on row a; row b was left on b2, so that is what a swipe up shows.
        assertEquals(1 to 1, cursor.target(ShelfMove.NEXT_ROW))
    }

    // ---- the rows changing underneath ---------------------------------------

    @Test
    fun `the clip on screen stays on screen when the rows are rebuilt around it`() {
        val cursor = ShelfCursor.start(rows, "a", "a2")
        val rebuilt = listOf(Shelf("a", "Latest", listOf("new", "a1", "a2", "a3"))) + rows.drop(1)
        assertEquals("a" to "a2", cursor.rebase(rebuilt).at())
    }

    @Test
    fun `a deleted clip leaves the rider on its nearest neighbour`() {
        val middle = ShelfCursor.start(rows, "a", "a2")
        assertEquals("a" to "a3", middle.rebase(listOf(Shelf("a", "Latest", listOf("a1", "a3"))) + rows.drop(1)).at())

        val last = ShelfCursor.start(rows, "a", "a3")
        assertEquals("a" to "a2", last.rebase(listOf(Shelf("a", "Latest", listOf("a1", "a2"))) + rows.drop(1)).at())
    }

    @Test
    fun `a row that empties follows its clip if another row holds it`() {
        // Re-tagged: the clip moved from Sketchy to Landed, and Sketchy is gone.
        val cursor = ShelfCursor.start(rows, "c", "c1")
        val rebuilt = listOf(rows[0], Shelf("b", "Landed", listOf("c1", "b1", "b2")))
        assertEquals("b" to "c1", cursor.rebase(rebuilt).at())
    }

    @Test
    fun `a row that empties with its clip gone gives way to the row now in its place`() {
        val cursor = ShelfCursor.start(rows, "b", "b1")
        val rebuilt = listOf(rows[0], rows[2])
        assertEquals("c" to "c1", cursor.rebase(rebuilt).at())

        val lastRow = ShelfCursor.start(rows, "c", "c1")
        assertEquals("b" to "b1", lastRow.rebase(rows.take(2)).at())
    }

    @Test
    fun `a remembered clip that has gone opens its row at the nearest place`() {
        var cursor = ShelfCursor.start(rows, "a", "a3").move(ShelfMove.NEXT_ROW)
        cursor = cursor.rebase(listOf(Shelf("a", "Latest", listOf("a1", "a2"))) + rows.drop(1))
        assertEquals("a" to "a2", cursor.move(ShelfMove.PREVIOUS_ROW).at())
    }

    @Test
    fun `every clip gone is an empty cursor, which is the screen's signal to leave`() {
        val cursor = ShelfCursor.start(rows, "a", "a1").rebase(listOf(Shelf("a", "Latest", emptyList())))
        assertTrue(cursor.isEmpty)
        assertEquals(null, cursor.currentId)
    }

    @Test
    fun `the same rows again are the same cursor, so nothing redraws`() {
        val cursor = ShelfCursor.start(rows, "b", "b2").move(ShelfMove.PREVIOUS_ROW)
        assertEquals(cursor, cursor.rebase(rows.map { it.copy(items = it.items.toList()) }))
    }
}

/** Whether a released drag is a move, and which way (§4). */
class ShelfSwipeTest {

    private val page = 1080f

    @Test
    fun `a flick is one move however many pointer events it took`() {
        // The bug this exists to stop: a drag callback fires per pointer move,
        // so acting inside it ran one flick through a dozen clips. The drag is
        // judged once, by how far it went and how fast.
        assertEquals(1, ShelfSwipe.decide(travelPx = -300f, velocityPx = 0f, pagePx = page))
        assertEquals(1, ShelfSwipe.decide(travelPx = -60f, velocityPx = -2_000f, pagePx = page))
        assertEquals(-1, ShelfSwipe.decide(travelPx = 300f, velocityPx = 0f, pagePx = page))
    }

    @Test
    fun `a wobble is not a swipe`() {
        assertEquals(0, ShelfSwipe.decide(travelPx = -20f, velocityPx = -5_000f, pagePx = page))
        assertEquals(0, ShelfSwipe.decide(travelPx = 20f, velocityPx = 5_000f, pagePx = page))
        // Slow and short: the rider was looking, not swiping.
        assertEquals(0, ShelfSwipe.decide(travelPx = -100f, velocityPx = -100f, pagePx = page))
    }

    @Test
    fun `a flick back after a long drag is a change of mind`() {
        assertEquals(0, ShelfSwipe.decide(travelPx = -500f, velocityPx = 2_000f, pagePx = page))
    }

    @Test
    fun `the axis the drag moved further along wins, and a diagonal moves only one`() {
        assertTrue(ShelfSwipe.horizontal(dx = 30f, dy = 10f))
        assertTrue(ShelfSwipe.horizontal(dx = -30f, dy = 29f))
        assertFalse(ShelfSwipe.horizontal(dx = 10f, dy = -30f))
        // An exact diagonal goes to the rows: up and down is the old habit.
        assertFalse(ShelfSwipe.horizontal(dx = 20f, dy = 20f))
    }
}
