package dev.forgesworn.skative.share

import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.TrickGroup
import dev.forgesworn.skative.core.TrickStatus
import dev.forgesworn.skative.core.TrickStatusRow
import dev.forgesworn.skative.ui.home.StickerCardUi

/** The header counts of the paper bag: tricks in the bag, and tricks landed but not yet in it (as the Bag's own sections). */
data class PaperCounts(val inTheBag: Int, val landed: Int)

/** What a share says, worked out from what the Bag already holds. Pure, so it is tested without a device. */
object BagShareContent {

    fun paperCounts(rows: List<TrickStatusRow>): PaperCounts = PaperCounts(
        inTheBag = rows.count { it.status == TrickStatus.IN_THE_BAG },
        landed = rows.count { it.status == TrickStatus.LANDED },
    )

    /** The Tricks list's own grouping and order, as the paper bag's families. */
    fun paperFamilies(groups: List<TrickGroup>): List<PaperFamily> = groups.map { group ->
        PaperFamily(group.name, group.rows.map { PaperRow(it.name, it.difficulty, it.bestLandedCount) })
    }

    /** "Switch · Ledge": the modifiers and the context, as the trick's own page lists a variant. */
    fun tileSubtitle(modifierNames: List<String>, contextName: String): String =
        (modifierNames + contextName).filter { it.isNotBlank() }.joinToString(" · ")

    /** The tiles of the bag picture: [selected] cards, each badged by its own state. */
    fun pictureTiles(selected: List<StickerCardUi>, inTheBagBadge: String, landedBadge: String): List<BagImageTile> =
        selected.map { card ->
            BagImageTile(
                stickerPath = card.stickerPath,
                title = card.trickName,
                subtitle = tileSubtitle(card.modifierNames, card.contextName),
                badge = if (card.state == ProgressionState.IN_THE_BAG) {
                    TileBadge(TileBadge.Kind.IN_THE_BAG, inTheBagBadge)
                } else {
                    TileBadge(TileBadge.Kind.LANDED, landedBadge)
                },
            )
        }
}
