package dev.forgesworn.skative.ui.search

import dev.forgesworn.skative.core.SearchIndex
import dev.forgesworn.skative.core.SearchResult
import dev.forgesworn.skative.core.SearchableClaim
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.Shelf

/**
 * Search's row of the rider's own clips (navigation overhaul §3): the clips
 * whose label matches, in result order. The one function the Search screen and
 * the player build it with.
 *
 * The index ranks by how well a label matches and keeps ties in the order it
 * was handed them, so the claims go in newest first: a database that hands
 * them back in another order must not reorder the row.
 */
object SearchShelves {

    const val CLIPS = "clips"

    /** The claims as the index reads them. */
    fun searchable(claims: List<ClaimDetail>): List<SearchableClaim> =
        claims.sortedWith(BagShelves.NEWEST_FIRST)
            .map { SearchableClaim(claimId = it.claim.id, sport = it.claim.sport, label = it.claim.label) }

    /** The matching clips of [claims] for [query], best match first. */
    fun clipResults(claims: List<ClaimDetail>, query: String): List<SearchResult> =
        SearchIndex.search(emptyMap(), emptyList(), searchable(claims), query).claims

    /** The row for a list of clip results ([title] is "Your clips"), or no row when there are none. */
    fun shelf(results: List<SearchResult>, title: String): List<Shelf> =
        listOf(Shelf(CLIPS, title, results.map { it.id })).filter { it.items.isNotEmpty() }

    /** The player's side: the row for [query] over every claim. */
    fun shelves(claims: List<ClaimDetail>, query: String, title: String): List<Shelf> =
        shelf(clipResults(claims, query), title)
}
