package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.ClipFlag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Whether the player may ask the relays for a claim this device does not hold
 * (navigation overhaul review, P2-3).
 *
 * The fetch is how "View claim" on the Everyone feed opens a stranger's claim
 * in one screen. It is also a relay query, and it stores what comes back, so
 * it is only made where a stranger's claim could have been reached in the app
 * at all: the open feed. With the feed closed only a friend's claim is
 * fetched -- a move in a game, a clip a notification names -- and anything
 * else (a crafted intent, say) opens on nothing, which the deck already draws
 * as "gone". A malformed or non-claim address is never fetched.
 */
internal object PublicClaimFetch {
    suspend fun allowed(address: String, feedOpen: Boolean, isFriend: suspend (String) -> Boolean): Boolean {
        val author = dev.forgesworn.skative.protocol.SkativeClaim.parseAddress(address)
            ?.takeIf { it.first == dev.forgesworn.skative.protocol.SkativeClaim.KIND }
            ?.second
            ?: return false
        return feedOpen || isFriend(author)
    }
}

/** A fetch of a friend's clip, while it is running or after it has ended. */
internal data class Fetch(val percent: Int? = null, val error: String? = null, val path: String? = null) {
    /** Whether the fetch is over, either way: a file on disk, or a message to show. */
    val settled: Boolean get() = path != null || error != null
}

/**
 * The friends' deck as a flow, kept away from the ViewModel so it can be run
 * against fakes (§20b).
 *
 * Two rules live here and both of them are about a deck that is *not yet* what
 * it is going to be.
 *
 * **A deck that is empty because the answer has not arrived is still loading.**
 * "View claim" on a stranger's clip opens a deck whose one claim is on a relay
 * and not on this device: the first Room emission is an empty feed, and a
 * screen told `loading = false` with nothing in the deck bounces the rider
 * straight back out before the relay has answered. So the deck stays loading
 * while it is empty and the fetch of the claim it opened on has not settled --
 * and the empty deck, which is the failure the screen already draws, is only
 * reported once that fetch has settled with nothing.
 *
 * **A download's progress does not rebuild the deck.** Every page of the deck
 * is resolved through [toUi], which reads the database; doing that again for
 * each percent of a running download is a deck rebuild per 64 KB of video. So
 * the build is keyed on the fetches that have *settled* -- the set that
 * actually changes what a page shows -- and the running percentage is folded
 * onto the finished deck afterwards, which touches nothing but one field of
 * one page.
 */
internal object RemoteDeckFlow {

    /**
     * [start] is asked for the deck's rows and whether the deck can be
     * trusted to be complete, and answers with (row, clip); the ViewModel
     * resolves the start page once, and must not fix it on a deck that is
     * still waiting for its own claim.
     *
     * [shelves] cuts the deck into rows (navigation overhaul §2): handed the
     * feed as the screen has it (report filter applied, nothing else), the
     * one claim the deck opened on if the device has it, and the deck --
     * the clips [DeckResolver.friends] names, newest first. One row of the
     * whole deck unless the origin says otherwise.
     */
    fun states(
        deck: PlayerDeck,
        feed: Flow<List<Pair<RemoteClaim, Verdict>>>,
        opened: Flow<Pair<RemoteClaim, Verdict>?>,
        fetches: Flow<Map<String, Fetch>>,
        startSettled: Flow<Boolean>,
        start: (shelves: List<Shelf>, complete: Boolean) -> Pair<Int, Int>,
        toUi: suspend (RemoteClaim, Fetch?) -> PlayerClipUi,
        shelves: suspend (feed: List<RemoteClaim>, opened: RemoteClaim?, deck: List<RemoteClaim>) -> List<Shelf> =
            { _, _, resolved -> listOf(Shelf(PlayerUiState.ONE_ROW, "", resolved.map { it.address })) },
    ): Flow<PlayerUiState> {
        val finished = fetches
            .map { running -> running.filterValues { it.settled } }
            .distinctUntilChanged()
        return combine(feed, opened, finished, startSettled) { feedClaims, openedClaim, done, fetchSettled ->
            // The feed *and* the one claim the deck opened on. They are not
            // the same question: the feed is the rider's friends' claims,
            // while "View claim" on a stranger's clip in the Everyone feed
            // fetches a 30580 that is in nobody's friends list.
            //
            // Each comes with the report filter's verdict. The feed's are already
            // free of anything hidden; the opened claim is the one way a hidden
            // claim can reach a deck, so it keeps its Hide and the page covers it.
            val judged = (feedClaims + listOfNotNull(openedClaim)).distinctBy { it.first.address }
            val verdicts = judged.associate { (claim, verdict) -> claim.address to verdict }
            val resolved = DeckResolver.friends(deck, judged.map { it.first })
            val rows = shelves(feedClaims.map { it.first }, openedClaim?.first, resolved)
                .filter { it.items.isNotEmpty() }
            // Only the clips the rows name are pages: a chip's rows are a
            // slice of the feed, and every page is a database read.
            val named = rows.flatMap { it.items }.toSet()
            val ui = resolved.filter { it.address in named }.map { claim ->
                toUi(claim, done[claim.address]).copy(
                    flag = ClipFlag(
                        itemKey = ReportItems.key(claim),
                        verdict = verdicts.getValue(claim.address),
                        contentWarningU18 = claim.contentWarningU18,
                    ),
                )
            }
            val byId = ui.associateBy { it.id }
            // The deck is settled enough to open on a page once it actually
            // holds the clip that was tapped, or once the fetch that would
            // have brought it has finished trying. Until then it is loading:
            // a deck opened on its first row while the tapped clip was still
            // on its way would play the wrong clip first.
            val complete = fetchSettled || resolved.any { it.address.equals(deck.startId, ignoreCase = true) }
            val (startShelf, startIndex) = start(rows, complete)
            PlayerUiState(
                loading = !complete,
                deck = rows.flatMap { it.items }.distinct().mapNotNull { byId[it] },
                startIndex = startIndex,
                byId = byId,
                shelves = rows,
                startShelf = startShelf,
            )
        }.combine(fetches) { state, running -> state.withProgress(running) }
    }

    /** The deck with each running download's percentage on its own page. */
    private fun PlayerUiState.withProgress(running: Map<String, Fetch>): PlayerUiState {
        if (running.isEmpty()) return this
        val pages = deck.map { clip -> clip.withProgress(running[clip.id]) }
        return copy(deck = pages, byId = pages.associateBy { it.id })
    }

    private fun PlayerClipUi.withProgress(fetch: Fetch?): PlayerClipUi {
        val fetchable = video as? PlayerVideo.Fetchable ?: return this
        if (fetch == null || fetch.settled) return this
        if (fetchable.progressPercent == fetch.percent) return this
        return copy(video = fetchable.copy(progressPercent = fetch.percent, error = null))
    }
}
