package dev.forgesworn.skative.ui.feed

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.Fetch
import dev.forgesworn.skative.ui.player.PlayerClipUi
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.PlayerUiState
import dev.forgesworn.skative.ui.player.PlayerVideo
import dev.forgesworn.skative.ui.player.RemoteDeckFlow
import dev.forgesworn.skative.ui.player.SheetTarget
import dev.forgesworn.skative.ui.player.Shelf
import dev.forgesworn.skative.ui.player.ShelfCursor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A friend's page is one row, "Recent clips", and the player opened from it is
 * that row (navigation overhaul §3): the same clips in the same order, under
 * the friend's name.
 */
class FriendPageShelvesTest {

    private val ada = "aa".repeat(32)
    private val bo = "bb".repeat(32)
    private val calendar = FeedShelves.Calendar(ZoneId.of("Europe/London"), LocalDate.of(2026, 10, 8))
    private val titles = FeedShelves.Titles("Today", "Yesterday") { it.toString() }

    private fun claim(id: String, createdAt: Long, author: String = ada) = RemoteClaim(
        address = "30580:$author:$id",
        authorPubkey = author,
        claimId = id,
        label = "Clip $id",
        trickId = "kickflip",
        sport = "skate",
        performed = null,
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "dd".repeat(32),
        contentKeyHex = null,
        outcome = ClaimOutcome.LANDED,
        createdAt = createdAt,
    )

    /** The Friends feed both the page and the player read: two friends, interleaved. */
    private val feed = listOf(
        claim("a3", 300),
        claim("b2", 250, author = bo),
        claim("a2", 200),
        claim("b1", 150, author = bo),
        claim("a1", 100),
    )

    private suspend fun player(deck: PlayerDeck, opened: RemoteClaim? = null): PlayerUiState = RemoteDeckFlow.states(
        deck = deck,
        feed = flowOf(feed.map { it to Verdict.Show }),
        opened = flowOf(opened?.let { it to Verdict.Show }),
        fetches = MutableStateFlow<Map<String, Fetch>>(emptyMap()),
        startSettled = flowOf(true),
        start = { shelves, _ -> ShelfCursor.startPosition(shelves, deck.shelf, deck.startId) },
        toUi = { claim, _ ->
            PlayerClipUi(
                id = claim.address, video = PlayerVideo.None, sheet = SheetTarget.Remote(claim.address, claim.authorPubkey),
                width = null, height = null, title = claim.title, contextName = "", outcome = Outcome.LANDED,
                spotName = null, date = "", filmedByName = null, vouchCount = 0, sameTrickIds = listOf(claim.address),
            )
        },
        shelves = { f, o, resolved -> DeckResolver.friendShelves(deck, f, o, resolved, calendar, titles, "Recent clips") },
    ).first { !it.loading }

    @Test
    fun `the page's one row is the player's one shelf, and each card opens on itself`() = runTest {
        // The page, exactly as FriendDetailScreen builds it.
        val page = FeedShelves.friendPage(feed, ada.uppercase(), "Recent clips")
        assertEquals(
            listOf(Shelf(FeedShelves.RECENT, "Recent clips", listOf("30580:$ada:a3", "30580:$ada:a2", "30580:$ada:a1"))),
            page,
            "only this friend's clips, newest first, whatever case the key arrived in",
        )
        page.single().items.forEachIndexed { index, address ->
            val shown = player(PlayerDeck.friendsOf(ada, address))
            assertEquals(page, shown.shelves)
            assertEquals(0 to index, shown.startShelf to shown.startIndex)
        }
    }

    @Test
    fun `a friend with nothing published has no row on the page`() {
        assertTrue(FeedShelves.friendPage(feed, "cc".repeat(32), "Recent clips").isEmpty())
    }

    @Test
    fun `a stranger's claim opened from the Everyone feed is still its author's row`() = runTest {
        // "View claim": a 30580 the friends' feed never held, fetched on the way in.
        val stranger = "cc".repeat(32)
        val theirs = claim("s1", 400, author = stranger)
        val shown = player(PlayerDeck.friendsOf(stranger, theirs.address), opened = theirs)
        assertEquals(listOf(Shelf(FeedShelves.RECENT, "Recent clips", listOf(theirs.address))), shown.shelves)
    }
}
