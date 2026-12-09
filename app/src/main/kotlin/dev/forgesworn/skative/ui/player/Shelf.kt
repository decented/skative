package dev.forgesworn.skative.ui.player

import kotlin.math.abs

/**
 * One row of clips: what a screen shows sideways, and what the player pages
 * sideways (navigation overhaul §2).
 *
 * [items] are whatever names a page in its own pile -- an own claim id, a
 * friend's claim address, a feed event id -- exactly what a deck held before
 * shelves. A screen and the player build their rows with the same function,
 * so "what you see is what you swipe" is a property of the code rather than of
 * two lists that happen to agree.
 */
data class Shelf(val id: String, val title: String, val items: List<String>)

/** The four ways the player moves: along a row, or to the row above or below. */
enum class ShelfMove {
    /** Swipe left: the clip to the right of this one on screen. */
    NEXT_CLIP,

    /** Swipe right: the clip to the left. */
    PREVIOUS_CLIP,

    /** Swipe up: the row below. */
    NEXT_ROW,

    /** Swipe down: the row above. */
    PREVIOUS_ROW,
}

/**
 * Where the player is in its shelves, and where each move goes (§2).
 *
 * Pure and immutable, so every rule the rider feels -- the edges do not wrap,
 * a row remembers the clip it was left on, a deleted clip leaves the rider on
 * its neighbour -- is a unit test rather than a gesture to try on a phone.
 *
 * [shelves] are the non-empty ones only: an empty row is not a row the player
 * can stop on.
 */
class ShelfCursor private constructor(
    val shelves: List<Shelf>,
    /** The row on screen; meaningless when [shelves] is empty. */
    val shelf: Int,
    /** The clip on screen, within [shelf]. */
    val index: Int,
    /** For each row left behind, the clip it was left on. */
    private val memory: Map<String, Mark>,
) {

    /** A clip a row was left on: its id, and its position as a fallback if the id goes. */
    private data class Mark(val id: String, val index: Int)

    val isEmpty: Boolean get() = shelves.isEmpty()

    val current: Shelf? get() = shelves.getOrNull(shelf)

    val currentId: String? get() = current?.items?.getOrNull(index)

    fun canMove(move: ShelfMove): Boolean = target(move) != null

    /** Where [move] would land, as (row, clip), or null at an edge: nothing wraps. */
    fun target(move: ShelfMove): Pair<Int, Int>? {
        val row = current ?: return null
        return when (move) {
            ShelfMove.NEXT_CLIP -> (index + 1).takeIf { it <= row.items.lastIndex }?.let { shelf to it }
            ShelfMove.PREVIOUS_CLIP -> (index - 1).takeIf { it >= 0 }?.let { shelf to it }
            ShelfMove.NEXT_ROW -> (shelf + 1).takeIf { it <= shelves.lastIndex }?.let { it to entryIndex(it) }
            ShelfMove.PREVIOUS_ROW -> (shelf - 1).takeIf { it >= 0 }?.let { it to entryIndex(it) }
        }
    }

    /** The cursor after [move]; itself, unchanged, at an edge. */
    fun move(move: ShelfMove): ShelfCursor {
        val (toShelf, toIndex) = target(move) ?: return this
        val left = currentId?.let { shelves[shelf].id to Mark(it, index) }
        return ShelfCursor(shelves, toShelf, toIndex, if (left != null) memory + left else memory)
    }

    /**
     * The same position over a new set of shelves: the database changed under
     * the player (a clip deleted from the sheet, re-tagged out of its row, a
     * row emptied).
     *
     * The clip on screen stays on screen if it is still in its row. If it is
     * not, the rider lands on its nearest neighbour -- the clip that has moved
     * into its place, or the one before it if it was last. A row that has gone
     * altogether is followed by its clip if another row holds it, and
     * otherwise gives way to the row now in its place.
     */
    fun rebase(newShelves: List<Shelf>): ShelfCursor {
        val kept = newShelves.filter { it.items.isNotEmpty() }
        if (kept.isEmpty()) return ShelfCursor(kept, 0, 0, memory)
        val id = currentId
        val sameRow = current?.let { row -> kept.indexOfFirst { it.id == row.id } } ?: -1
        if (sameRow >= 0) {
            val items = kept[sameRow].items
            val at = id?.let { items.indexOf(it) } ?: -1
            return ShelfCursor(kept, sameRow, if (at >= 0) at else index.coerceIn(0, items.lastIndex), memory)
        }
        val holding = id?.let { clip -> kept.indexOfFirst { clip in it.items } } ?: -1
        if (holding >= 0) return ShelfCursor(kept, holding, kept[holding].items.indexOf(id), memory)
        val row = shelf.coerceIn(0, kept.lastIndex)
        return ShelfCursor(kept, row, 0, memory).let { ShelfCursor(kept, row, it.entryIndex(row), memory) }
    }

    /**
     * The clip a row opens on when the rider moves into it: the one it was
     * left on, else -- first visit -- its first item, the leftmost on screen.
     */
    private fun entryIndex(row: Int): Int {
        val target = shelves[row]
        val mark = memory[target.id] ?: return 0
        val at = target.items.indexOf(mark.id)
        return if (at >= 0) at else mark.index.coerceIn(0, target.items.lastIndex)
    }

    override fun equals(other: Any?): Boolean =
        other is ShelfCursor && other.shelves == shelves && other.shelf == shelf &&
            other.index == index && other.memory == memory

    override fun hashCode(): Int = ((shelves.hashCode() * 31 + shelf) * 31 + index) * 31 + memory.hashCode()

    override fun toString(): String = "ShelfCursor(shelf=$shelf, index=$index, id=$currentId)"

    companion object {

        /** A cursor at a position already resolved, clamped to what exists. */
        fun at(shelves: List<Shelf>, shelf: Int, index: Int): ShelfCursor {
            val kept = shelves.filter { it.items.isNotEmpty() }
            if (kept.isEmpty()) return ShelfCursor(kept, 0, 0, emptyMap())
            val row = shelf.coerceIn(0, kept.lastIndex)
            return ShelfCursor(kept, row, index.coerceIn(0, kept[row].items.lastIndex), emptyMap())
        }

        /**
         * Where the player opens (§2): the row named by [shelfId], if it holds
         * [startId]; else the first row holding [startId]; else the first row.
         * Within it, [startId]'s position, else the first clip.
         *
         * The named row has to hold the clip (review P3-4): where the screen
         * and the player disagree about a row -- a time zone that changed with
         * the Feed open, a page the screen grew past the player's -- the
         * tapped clip is what the rider asked for, not the row's first.
         *
         * Ids compare ignoring case, because a claim address is hex and a
         * route is free to have changed its case on the way.
         */
        fun startPosition(shelves: List<Shelf>, shelfId: String?, startId: String): Pair<Int, Int> {
            val kept = shelves.filter { it.items.isNotEmpty() }
            if (kept.isEmpty()) return 0 to 0
            fun Shelf.indexOfStart() = items.indexOfFirst { it.equals(startId, ignoreCase = true) }
            val named = shelfId?.let { id -> kept.indexOfFirst { it.id == id && it.indexOfStart() >= 0 } } ?: -1
            val holding = kept.indexOfFirst { it.indexOfStart() >= 0 }
            // The clip gone from every row: open the row that was tapped, not row 0.
            val tapped = shelfId?.let { id -> kept.indexOfFirst { it.id == id } } ?: -1
            val row = when {
                named >= 0 -> named
                holding >= 0 -> holding
                tapped >= 0 -> tapped
                else -> 0
            }
            return row to kept[row].indexOfStart().coerceAtLeast(0)
        }

        fun start(shelves: List<Shelf>, shelfId: String?, startId: String): ShelfCursor {
            val (row, index) = startPosition(shelves, shelfId, startId)
            return at(shelves, row, index)
        }
    }
}

/**
 * Whether a drag that has ended is a move, and which way (§4).
 *
 * Decided once, when the finger comes off, from how far the page travelled and
 * how fast it was going -- never inside the drag callback, which runs on every
 * pointer move and used to skate a whole history past in one flick. A short
 * fast flick counts; a slow drag counts once it has gone a fifth of the
 * screen; a wobble is not a swipe.
 */
object ShelfSwipe {

    /** Below this many pixels a release is a tap that wobbled, however fast. */
    const val MIN_TRAVEL_PX: Float = 48f

    /** A fifth of the page: a slow drag past this commits. */
    const val COMMIT_FRACTION: Float = 0.2f

    /** Pixels a second: a flick at least this fast commits. */
    const val FLING_VELOCITY: Float = 900f

    /**
     * +1 to move on (the page went left or up: the next clip or row), -1 to
     * move back, 0 to spring back. [travelPx] and [velocityPx] are signed
     * along the axis that won the drag; [pagePx] is the page's size on it.
     */
    fun decide(travelPx: Float, velocityPx: Float, pagePx: Float): Int {
        if (abs(travelPx) < MIN_TRAVEL_PX) return 0
        val far = abs(travelPx) >= pagePx * COMMIT_FRACTION
        val fast = abs(velocityPx) >= FLING_VELOCITY && (velocityPx < 0) == (travelPx < 0)
        // A flick back the other way after a long drag is the rider changing
        // their mind: it springs back rather than committing the drag.
        val reversed = abs(velocityPx) >= FLING_VELOCITY && (velocityPx < 0) != (travelPx < 0)
        if (reversed || !(far || fast)) return 0
        return if (travelPx < 0) 1 else -1
    }

    /** Which axis a drag belongs to: the one it has moved further along. A diagonal never moves both. */
    fun horizontal(dx: Float, dy: Float): Boolean = abs(dx) > abs(dy)
}
