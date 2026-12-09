package dev.forgesworn.skative.ui.tricks

import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickGroup
import dev.forgesworn.skative.core.TrickListFilter
import dev.forgesworn.skative.core.TrickStatus
import dev.forgesworn.skative.core.TrickStatusRow
import dev.forgesworn.skative.core.passes

/** The Tricks list for one sport: the groups that pass the status filter (§41). */
data class TricksUiState(
    val sport: Sport,
    val filter: TrickListFilter = TrickListFilter.ALL,
    val groups: List<TrickGroup> = emptyList(),
    val loading: Boolean = true,
)

/** What a row of the Tricks list says beyond its name, kept out of the composable so it can be tested. */
object TricksRowText {

    /** The number for "on N obstacles", only when it is more than one. */
    fun obstacleCount(row: TrickStatusRow): Int? = row.landedContextCount.takeIf { it > 1 }

    /** The small "Working on" label: whenever the row passes the Working on filter, but not on a trick that is in the bag. */
    fun showWorkingOn(row: TrickStatusRow): Boolean =
        row.passes(TrickListFilter.WORKING_ON) && row.status != TrickStatus.IN_THE_BAG
}
