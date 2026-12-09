package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.Shelf

/**
 * The Spot page's row of the rider's own clips (navigation overhaul §3): the
 * clips filmed at the spot, every sport's, newest first. The one function the
 * page and the player build it with.
 */
object SpotShelves {

    const val YOUR_CLIPS = "your-clips"

    /** The one row, "Your clips here" ([title]), or no row when there is no clip at the spot. */
    fun yourClipsHere(atSpot: List<ClaimDetail>, title: String): List<Shelf> =
        listOf(Shelf(YOUR_CLIPS, title, atSpot.sortedWith(BagShelves.NEWEST_FIRST).map { it.claim.id }))
            .filter { it.items.isNotEmpty() }
}
