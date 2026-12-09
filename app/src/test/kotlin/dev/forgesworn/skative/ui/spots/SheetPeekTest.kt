package dev.forgesworn.skative.ui.spots

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the Spots list sheet rests, so landscape leaves the map and the area chip showing (device check 2026-10-01). */
class SheetPeekTest {

    @Test
    fun `portrait keeps the 200dp peek whatever the height`() {
        assertEquals(200.dp, sheetPeekFor(landscape = false, available = 600.dp))
        assertEquals(200.dp, sheetPeekFor(landscape = false, available = null))
    }

    @Test
    fun `a landscape phone with about 150dp under the bars leaves most of it to the map`() {
        val available = 150.dp
        val peek = sheetPeekFor(landscape = true, available = available)

        assertTrue(peek < SHEET_PEEK_FOR_TEST, "was the whole 200dp, which is more than the room there is")
        assertTrue(available - peek >= 90.dp, "the search row and the area chip need about 90dp: $peek of $available")
    }

    @Test
    fun `landscape never goes under its floor or over the portrait peek`() {
        assertEquals(56.dp, sheetPeekFor(landscape = true, available = 60.dp))
        assertEquals(200.dp, sheetPeekFor(landscape = true, available = 2000.dp))
    }

    private val SHEET_PEEK_FOR_TEST = 200.dp
}
