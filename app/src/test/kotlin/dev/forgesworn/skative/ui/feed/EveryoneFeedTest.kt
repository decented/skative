package dev.forgesworn.skative.ui.feed

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When the Everyone subscription is open, and what "no more" means (§14). */
class SegmentSubscriptionTest {

    private class Recorder {
        var opens = 0
        var closes = 0
        val subscription = SegmentSubscription(open = { opens++ }, close = { closes++ })
    }

    @Test
    fun `the switch going off and back on re-subscribes`() = runTest {
        val recorder = Recorder()

        recorder.subscription.set(true)
        recorder.subscription.set(false)
        recorder.subscription.set(true)

        assertEquals(2, recorder.opens, "turning the feed back on has to open the subscription again")
        assertEquals(1, recorder.closes)
    }

    @Test
    fun `being told the same thing twice does nothing twice`() = runTest {
        val recorder = Recorder()

        assertTrue(recorder.subscription.set(true))
        assertFalse(recorder.subscription.set(true), "recomposition must not re-open a live subscription")

        assertEquals(1, recorder.opens)
    }

    @Test
    fun `closing one that was never open asks the relays for nothing`() = runTest {
        val recorder = Recorder()

        assertFalse(recorder.subscription.set(false))

        assertEquals(0, recorder.closes)
    }
}

/** What "load older" leaves behind when the relays do not answer (§14). */
class LoadOlderTest {

    @Test
    fun `a failure is not the end of the feed`() {
        val before = EveryoneFeedUiState(loadingOlder = true)

        val after = before.afterLoadOlder(Result.failure(java.io.IOException("socket closed")))

        assertFalse(after.reachedEnd, "one dropped socket used to mean 'no older clips' for the whole session")
        assertFalse(after.loadingOlder)
        assertNotNull(after.message)
    }

    @Test
    fun `a successful fetch that came back with nothing is the end of the feed`() {
        val after = EveryoneFeedUiState(loadingOlder = true).afterLoadOlder(Result.success(0))

        assertTrue(after.reachedEnd)
        assertFalse(after.loadingOlder)
        assertNull(after.message, "reaching the end is not something to apologise for in a snackbar")
    }

    @Test
    fun `a successful fetch that brought something back leaves the door open`() {
        val after = EveryoneFeedUiState(loadingOlder = true).afterLoadOlder(Result.success(12))

        assertFalse(after.reachedEnd)
        assertFalse(after.loadingOlder)
    }
}

/** "Load older" stops where the player stops reading (navigation overhaul review, P3-3). */
class EveryonePageCapTest {

    private val page = dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_PAGE
    private val max = dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_MAX

    @Test
    fun `each Load older adds a page, and none goes past the player's limit`() {
        assertEquals(page * 2, EveryoneFeedUiState.nextPageSize(page))
        assertEquals(max, EveryoneFeedUiState.nextPageSize(max - 1))
        assertEquals(max, EveryoneFeedUiState.nextPageSize(max))
    }

    @Test
    fun `the page is at its cap exactly when the player's deck is as long as it gets`() {
        var size = page
        var taps = 0
        while (!EveryoneFeedUiState(pageSize = size).atCap) {
            size = EveryoneFeedUiState.nextPageSize(size)
            taps++
        }
        assertEquals(max, size)
        assertTrue(taps > 0)
        assertFalse(EveryoneFeedUiState(pageSize = max - page).atCap)
        // The player reads exactly this many: the deck's key carries the page size, clamped the same way.
        assertEquals(max, dev.forgesworn.skative.ui.player.PlayerDeck.everyone(FeedChip.ALL.name, "e", "day:2026-10-08", size).everyoneLimit)
    }
}
