package dev.forgesworn.skative.ui.feed

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.player.DeckKind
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
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Feed tab's rows and the player's Feed and Everyone shelves are one
 * function's output (navigation overhaul §2, §3): what the rider sees on the
 * Feed tab is what they swipe in the player -- the same day rows, the same
 * titles, the same clips in the same order, under the same chip.
 *
 * A fixed zone and a fixed "today", so midnight is a test rather than a wait.
 * Thursday 8 October 2026, in London (British Summer Time, UTC+1).
 */
class FeedShelvesTest {

    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val calendar = FeedShelves.Calendar(zone, LocalDate.of(2026, 10, 8))
    private val titles = FeedShelves.Titles("Today", "Yesterday") { day ->
        DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK).format(day)
    }

    private val ada = "aa".repeat(32)
    private val bo = "bb".repeat(32)

    /** Seconds since the epoch of a wall-clock time in London. */
    private fun at(day: Int, hour: Int, minute: Int = 0, second: Int = 0): Long =
        LocalDateTime.of(2026, 10, day, hour, minute, second).atZone(zone).toEpochSecond()

    private fun claim(
        id: String,
        createdAt: Long,
        author: String = ada,
        outcome: ClaimOutcome = ClaimOutcome.LANDED,
    ) = RemoteClaim(
        address = "30580:$author:$id",
        authorPubkey = author,
        claimId = id,
        label = "Clip $id",
        trickId = "kickflip",
        sport = "skate",
        performed = "2026-10-08",
        caption = "",
        visibility = WireVisibility.PUBLIC,
        clipHash = "cc".repeat(32),
        clipUrl = "https://blossom.example/$id",
        imageUrl = null,
        contentHash = "dd".repeat(32),
        contentKeyHex = null,
        outcome = outcome,
        createdAt = createdAt,
    )

    private fun event(id: String, createdAt: Long, video: String? = "https://video.example/$id.mp4") = PublicFeedEntity(
        id = id,
        kind = 34235,
        authorPubkey = bo,
        createdAt = createdAt,
        title = "Event $id",
        videoUrl = video,
        imageUrl = null,
        dim = null,
        durationSeconds = null,
    )

    @Test
    fun `an unreadable timestamp does not stop the rest of the feed loading`() {
        val rows = listOf(event("bad", Long.MAX_VALUE), event("valid", at(8, 12)))
        assertEquals(listOf("valid"), FeedShelves.everyone(rows, calendar, titles).single().items)
    }

    /** A feed across three days and a midnight, in the order Room hands it over (newest first). */
    private val feed = listOf(
        claim("late", at(8, 23, 59, 59)),
        claim("sketch", at(8, 18), author = bo, outcome = ClaimOutcome.SKETCHY),
        claim("midnight", at(8, 0, 0, 0)),
        claim("bail", at(7, 23, 59, 59), outcome = ClaimOutcome.BAIL),
        claim("noon", at(7, 12), author = bo),
        claim("fail", at(6, 9), author = bo, outcome = ClaimOutcome.FAIL),
        claim("old", at(6, 8)),
    )

    private fun address(id: String, author: String = ada) = "30580:$author:$id"

    // ---- one row per day ------------------------------------------------------

    @Test
    fun `the Friends feed is one row per day, newest day first, newest clip first within a day`() {
        val rows = FeedShelves.friends(feed.shuffled(java.util.Random(4)), FeedChip.ALL, calendar, titles)

        assertEquals(listOf("day:2026-10-08", "day:2026-10-07", "day:2026-10-06"), rows.map { it.id })
        assertEquals(listOf("Today", "Yesterday", "Tue 6 Oct"), rows.map { it.title })
        assertEquals(
            listOf(address("late"), address("sketch", bo), address("midnight")),
            rows[0].items,
            "a second before midnight and midnight itself are the same day; newest first",
        )
        assertEquals(listOf(address("bail"), address("noon", bo)), rows[1].items)
        assertEquals(listOf(address("fail", bo), address("old")), rows[2].items)
    }

    @Test
    fun `the day line is the device's midnight, not UTC's`() {
        // 23:30 UTC on the 7th is half past midnight on the 8th in London.
        val utcLate = java.time.ZonedDateTime.of(2026, 10, 7, 23, 30, 0, 0, ZoneId.of("UTC")).toEpochSecond()
        val rows = FeedShelves.friends(listOf(claim("x", utcLate)), FeedChip.ALL, calendar, titles)
        assertEquals(listOf("day:2026-10-08" to "Today"), rows.map { it.id to it.title })

        val inUtc = FeedShelves.Calendar(ZoneId.of("UTC"), LocalDate.of(2026, 10, 8))
        assertEquals(listOf("day:2026-10-07" to "Yesterday"), FeedShelves.friends(listOf(claim("x", utcLate)), FeedChip.ALL, inUtc, titles).map { it.id to it.title })
    }

    @Test
    fun `older days are titled with the weekday and the date`() {
        val rows = FeedShelves.friends(listOf(claim("a", at(1, 10)), claim("b", at(5, 10))), FeedChip.ALL, calendar, titles)
        assertEquals(listOf("Mon 5 Oct", "Thu 1 Oct"), rows.map { it.title })
    }

    @Test
    fun `two clips posted in the same second keep one order wherever they are drawn`() {
        val same = at(8, 10)
        val one = FeedShelves.friends(listOf(claim("b", same), claim("a", same)), FeedChip.ALL, calendar, titles)
        val other = FeedShelves.friends(listOf(claim("a", same), claim("b", same)), FeedChip.ALL, calendar, titles)
        assertEquals(one, other)
    }

    // ---- the chip filters the rows -------------------------------------------

    @Test
    fun `a chip filters the rows and drops the days it empties`() {
        val bails = FeedShelves.friends(feed, FeedChip.BAILS, calendar, titles)
        assertEquals(listOf("day:2026-10-07", "day:2026-10-06"), bails.map { it.id }, "nothing bailed today")
        assertEquals(listOf(listOf(address("bail")), listOf(address("fail", bo))), bails.map { it.items })

        val sketchy = FeedShelves.friends(feed, FeedChip.SKETCHY, calendar, titles)
        assertEquals(listOf(Shelf("day:2026-10-08", "Today", listOf(address("sketch", bo)))), sketchy)

        assertTrue(FeedShelves.friends(emptyList(), FeedChip.ALL, calendar, titles).isEmpty())
    }

    // ---- the screen's rows are the player's shelves --------------------------

    /** The player's shelves, through the very flow the player collects them from. */
    private suspend fun playerShelves(
        deck: PlayerDeck,
        feed: List<RemoteClaim>,
        opened: RemoteClaim? = null,
    ): PlayerUiState = RemoteDeckFlow.states(
        deck = deck,
        feed = flowOf(feed.map { it to Verdict.Show }),
        opened = flowOf(opened?.let { it to Verdict.Show }),
        fetches = MutableStateFlow<Map<String, Fetch>>(emptyMap()),
        startSettled = flowOf(true),
        start = { shelves, _ -> ShelfCursor.startPosition(shelves, deck.shelf, deck.startId) },
        toUi = { claim, _ -> page(claim) },
        shelves = { f, o, resolved -> DeckResolver.friendShelves(deck, f, o, resolved, calendar, titles, "Recent clips") },
    ).first { !it.loading }

    private fun page(claim: RemoteClaim) = PlayerClipUi(
        id = claim.address,
        video = PlayerVideo.None,
        sheet = SheetTarget.Remote(claim.address, claim.authorPubkey),
        width = null,
        height = null,
        title = claim.title,
        contextName = "",
        outcome = Outcome.LANDED,
        spotName = null,
        date = "",
        filmedByName = null,
        vouchCount = 0,
        sameTrickIds = listOf(claim.address),
    )

    @Test
    fun `for every chip, the Feed tab's rows are the player's shelves and it opens on the tapped clip`() = runTest {
        FeedChip.FRIENDS.forEach { chip ->
            val screen = FeedShelves.friends(feed, chip, calendar, titles)
            screen.forEachIndexed { rowIndex, row ->
                row.items.forEachIndexed { clipIndex, tapped ->
                    // The tap on the Feed tab, exactly as the screen builds it.
                    val deck = PlayerDeck.feed(chip, row.id, tapped)
                    val player = playerShelves(deck, feed, opened = feed.first { it.address == tapped })

                    assertEquals(screen, player.shelves, "$chip: what you see is what you swipe")
                    assertEquals(rowIndex to clipIndex, player.startShelf to player.startIndex, "$chip: $tapped")
                    assertEquals(player.shelves.flatMap { it.items }, player.deck.map { it.id })
                }
            }
        }
    }

    @Test
    fun `the player's Feed deck honours the chip, which the old deck ignored`() = runTest {
        val tapped = address("bail")
        val player = playerShelves(PlayerDeck.feed(FeedChip.BAILS, "day:2026-10-07", tapped), feed)
        assertEquals(setOf(address("bail"), address("fail", bo)), player.byId.keys, "no landed clip is a page under Fails & Bails")
    }

    @Test
    fun `a friend's clip from outside the tab opens the Feed's rows at that clip`() = runTest {
        // A game's move or a notification: no chip and no row, just the clip.
        val deck = PlayerDeck.friends(address("noon", bo))
        val player = playerShelves(deck, feed, opened = feed.first { it.address == deck.startId })

        assertEquals(FeedShelves.friends(feed, FeedChip.ALL, calendar, titles), player.shelves)
        assertEquals(1 to 1, player.startShelf to player.startIndex, "Yesterday, second clip")
    }

    @Test
    fun `a friend's clip the feed does not hold opens as one shelf of one`() = runTest {
        val stranger = claim("elsewhere", at(8, 9), author = "cc".repeat(32))
        val player = playerShelves(PlayerDeck.friends(stranger.address), feed, opened = stranger)

        // Titled "Clip", never with the claim's own text: a hidden clip's title would sit in the header over its cover.
        assertEquals(listOf(Shelf(FeedShelves.SINGLE, FeedShelves.Titles.DEFAULT_CLIP_TITLE, listOf(stranger.address))), player.shelves)
        assertEquals(0 to 0, player.startShelf to player.startIndex)
    }

    @Test
    fun `the one-clip shelf is titled with the app's word, never the claim's text`() {
        // A clip the rider hid: Hide took it out of the feed, so it opens alone.
        val hidden = claim("abusive words", at(8, 9), author = bo)
        val words = FeedShelves.Titles("Today", "Yesterday", clip = "Clip") { it.toString() }
        val shelves = FeedShelves.feedOrigin(feed, FeedChip.ALL, hidden.address, hidden, calendar, words)

        assertEquals(listOf(Shelf(FeedShelves.SINGLE, "Clip", listOf(hidden.address))), shelves)
        assertTrue(shelves.none { it.title.contains("abusive") })
    }

    @Test
    fun `a Feed route from before rows still opens the Feed's rows`() = runTest {
        // 0.4.3's back stack: player/friends/all?start=<address>.
        val old = PlayerDeck(DeckKind.FRIENDS, PlayerDeck.ALL, address("old"))
        assertTrue(old.isFeed)
        assertEquals(FeedChip.ALL, old.feedChip)
        val player = playerShelves(old, feed)
        assertEquals(FeedShelves.friends(feed, FeedChip.ALL, calendar, titles), player.shelves)
        assertEquals(2 to 1, player.startShelf to player.startIndex)
    }

    // ---- Everyone -------------------------------------------------------------

    private val events = listOf(
        event("e-late", at(8, 22)),
        event("e-novideo", at(8, 21), video = null),
        event("e-blank", at(8, 20), video = " "),
        event("e-morning", at(8, 7)),
        event("e-yesterday", at(7, 15)),
        event("e-monday", at(5, 15)),
    )

    @Test
    fun `the Everyone feed is one row per day, and a clip with nothing to play is not a card`() {
        val rows = FeedShelves.everyone(events, calendar, titles)
        assertEquals(
            listOf(
                Shelf("day:2026-10-08", "Today", listOf("e-late", "e-morning")),
                Shelf("day:2026-10-07", "Yesterday", listOf("e-yesterday")),
                Shelf("day:2026-10-05", "Mon 5 Oct", listOf("e-monday")),
            ),
            rows,
        )
    }

    @Test
    fun `the Everyone tab's rows are the player's shelves, and the deck names only what they hold`() {
        val screen = FeedShelves.everyone(events, calendar, titles)
        val player = DeckResolver.everyoneShelves(events, calendar, titles)
        assertEquals(screen, player)
        // Every shelf item is a page the player can build: it has a video.
        val playable = DeckResolver.everyone(events).map { it.id }.toSet()
        assertTrue(player.flatMap { it.items }.all { it in playable })

        screen.forEachIndexed { rowIndex, row ->
            row.items.forEachIndexed { clipIndex, id ->
                val deck = PlayerDeck.everyone(FeedChip.BAILS.name, id, row.id, 90)
                assertEquals(rowIndex to clipIndex, ShelfCursor.startPosition(player, deck.shelf, deck.startId))
            }
        }
    }

    @Test
    fun `an Everyone tap carries its chip and how far the screen had paged`() {
        val first = PlayerDeck.everyone(FeedChip.SKETCHY.name, "e1", "day:2026-10-08", 30)
        assertEquals("SKETCHY", first.key, "the first page is the chip alone, as every route before rows was")
        assertEquals(FeedChip.SKETCHY, FeedChip.fromKey(first.key))
        assertEquals(30, first.everyoneLimit)

        val older = PlayerDeck.everyone(FeedChip.BAILS.name, "e1", "day:2026-10-06", 90)
        assertEquals("BAILS:90", older.key)
        assertEquals(FeedChip.BAILS, FeedChip.fromKey(older.key))
        assertEquals(90, older.everyoneLimit)

        // A route is untrusted: nonsense and greed are both bounded.
        assertEquals(PlayerDeck.EVERYONE_MAX, PlayerDeck(DeckKind.EVERYONE, "ALL:99999", "e").everyoneLimit)
        assertEquals(PlayerDeck.EVERYONE_PAGE, PlayerDeck(DeckKind.EVERYONE, "ALL:lots", "e").everyoneLimit)
        assertEquals(FeedChip.ALL, FeedChip.fromKey("not-a-chip"))
        assertEquals(FeedChip.ALL, FeedChip.fromKey("all"))
    }
}
