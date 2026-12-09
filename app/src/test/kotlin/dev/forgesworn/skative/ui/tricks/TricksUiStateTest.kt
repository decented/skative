package dev.forgesworn.skative.ui.tricks

import dev.forgesworn.skative.core.TrickListFilter
import dev.forgesworn.skative.core.TrickListGrouping
import dev.forgesworn.skative.core.TrickStatus
import dev.forgesworn.skative.core.TrickStatusRow
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the Tricks list shows on each row, and the sports and filters that drive it. */
class TricksUiStateTest {

    private fun row(status: TrickStatus, landedContextCount: Int = 0, workingOn: Boolean = false) = TrickStatusRow(
        trickId = "kickflip", name = "Kickflip", family = "flip", difficulty = 3,
        status = status, landedContextCount = landedContextCount, workingOn = workingOn,
    )

    @Test
    fun `the obstacle line shows only from two obstacles`() {
        assertEquals(null, TricksRowText.obstacleCount(row(TrickStatus.LANDED, landedContextCount = 0)))
        assertEquals(null, TricksRowText.obstacleCount(row(TrickStatus.LANDED, landedContextCount = 1)))
        assertEquals(2, TricksRowText.obstacleCount(row(TrickStatus.IN_THE_BAG, landedContextCount = 2)))
    }

    @Test
    fun `the working on label shows exactly when the row passes the working on filter, except in the bag`() {
        assertEquals(true, TricksRowText.showWorkingOn(row(TrickStatus.NOT_TRIED, workingOn = true)))
        assertEquals(true, TricksRowText.showWorkingOn(row(TrickStatus.SKETCHY, workingOn = true)))
        assertEquals(true, TricksRowText.showWorkingOn(row(TrickStatus.LANDED, workingOn = true)), "a goal on another obstacle")
        assertEquals(false, TricksRowText.showWorkingOn(row(TrickStatus.IN_THE_BAG, workingOn = true)))
        assertEquals(false, TricksRowText.showWorkingOn(row(TrickStatus.FAIL, workingOn = false)))
        TrickStatus.entries.forEach { status ->
            listOf(true, false).forEach { working ->
                val r = row(status, workingOn = working)
                val inFilter = TrickListGrouping.group(listOf(r), TrickListFilter.WORKING_ON).isNotEmpty()
                assertEquals(inFilter && status != TrickStatus.IN_THE_BAG, TricksRowText.showWorkingOn(r), "$status working=$working")
            }
        }
    }

    @Test
    fun `the filters run in the order the chips are drawn`() {
        assertEquals(
            listOf(
                TrickListFilter.ALL, TrickListFilter.WORKING_ON, TrickListFilter.NOT_TRIED,
                TrickListFilter.LANDED, TrickListFilter.IN_THE_BAG,
            ),
            TrickListFilter.entries,
        )
    }
}
