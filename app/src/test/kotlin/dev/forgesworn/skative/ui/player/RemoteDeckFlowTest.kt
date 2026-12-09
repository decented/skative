package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "View claim" on a stranger's clip, and the two ways it used to go wrong.
 *
 * The bug this file exists for: the deck's first Room emission is an empty
 * feed -- the claim is on a relay and has never been on this device -- and a
 * state that said `loading = false` with an empty deck was the player's signal
 * that every clip in it had been deleted, so the screen called `onBack()`
 * before the relay had answered. The rider tapped "View claim" and landed back
 * where they started.
 *
 * A fake repository rather than a relay: what is under test is the order the
 * answers arrive in, which is exactly what a real one cannot be asked for.
 */
class RemoteDeckFlowTest {

    private val stranger = "aa".repeat(32)
    private val address = "30580:$stranger:claim-1"
    private val deck = PlayerDeck.friendsOf(stranger, address)

    /**
     * The two flows the deck reads, and the fetch that fills them.
     *
     * `feed` is the mirror of `remote_claims`, `opened` the one claim the deck
     * was opened on, and `settled` the answer to "has the relay been asked and
     * replied?" -- which is the flag the real ViewModel raises in a `finally`.
     */
    private class FakeRemoteClaims {
        val feed = MutableStateFlow<List<RemoteClaim>>(emptyList())
        val opened = MutableStateFlow<RemoteClaim?>(null)
        val settled = MutableStateFlow(false)

        /** The relay answers: the claim is mirrored, and the fetch is over. */
        fun answers(claim: RemoteClaim) {
            feed.value = feed.value + claim
            opened.value = claim
            settled.value = true
        }

        /** The relay answers with nothing, or never answers at all. */
        fun answersWithNothing() {
            settled.value = true
        }
    }

    private fun claim(id: String, createdAt: Long = 1) = RemoteClaim(
        address = "30580:$stranger:$id",
        authorPubkey = stranger,
        claimId = id,
        label = "Kickflip",
        trickId = "kickflip",
        sport = "skate",
        performed = "2026-09-08",
        caption = "",
        visibility = WireVisibility.PUBLIC,
        clipHash = "cc".repeat(32),
        clipUrl = "https://blossom.example/$id",
        imageUrl = null,
        contentHash = "dd".repeat(32),
        contentKeyHex = null,
        outcome = ClaimOutcome.LANDED,
        createdAt = createdAt,
    )

    /** As much of a page as this test needs: the id, and where the bytes are. */
    private fun ui(claim: RemoteClaim, fetch: Fetch?) = PlayerClipUi(
        id = claim.address,
        video = fetch?.path?.let { PlayerVideo.Local(it) }
            ?: PlayerVideo.Fetchable(claim.address, encrypted = false, error = fetch?.error),
        sheet = SheetTarget.Remote(claim.address, claim.authorPubkey),
        width = null,
        height = null,
        title = claim.label.orEmpty(),
        contextName = "",
        outcome = Outcome.LANDED,
        spotName = null,
        date = "",
        filmedByName = null,
        vouchCount = 0,
        sameTrickIds = listOf(claim.address),
    )

    /**
     * The deck, collected as the ViewModel collects it, with the pages counted
     * so a test can tell a rebuild from a redraw.
     */
    private class Collected {
        val states = mutableListOf<PlayerUiState>()
        var pagesBuilt = 0
        val latest: PlayerUiState get() = states.last()
    }

    private fun TestScope.collect(
        repository: FakeRemoteClaims,
        fetches: MutableStateFlow<Map<String, Fetch>> = MutableStateFlow(emptyMap()),
    ): Collected {
        val collected = Collected()
        // Unconfined and on the test's own scheduler: the deck is collected as
        // the ViewModel collects it, and `runCurrent` below is what stands in
        // for the frames between one answer and the next.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            RemoteDeckFlow.states(
                deck = deck,
                feed = repository.feed.map { claims -> claims.map { it to Verdict.Show } },
                opened = repository.opened.map { claim -> claim?.let { it to Verdict.Show } },
                fetches = fetches,
                startSettled = repository.settled,
                start = { shelves, complete -> if (complete) ShelfCursor.startPosition(shelves, null, address) else 0 to 0 },
                toUi = { claim, fetch ->
                    collected.pagesBuilt++
                    ui(claim, fetch)
                },
            ).collect { collected.states += it }
        }
        testScheduler.runCurrent()
        return collected
    }

    @Test
    fun `a claim still on its way keeps the player waiting rather than bouncing the rider out`() = runTest {
        val repository = FakeRemoteClaims()
        val collected = collect(repository)

        // The first emission: nothing mirrored, nothing fetched yet.
        assertTrue(collected.latest.loading, "an empty deck with an unanswered fetch is still loading")
        assertTrue(collected.latest.deck.isEmpty())

        repository.answers(claim("claim-1"))
        runCurrent()

        assertFalse(collected.latest.loading)
        assertEquals(listOf(address), collected.latest.deck.map { it.id })
    }

    @Test
    fun `a fetch that settles with nothing hands the screen its empty deck`() = runTest {
        val repository = FakeRemoteClaims()
        val collected = collect(repository)

        repository.answersWithNothing()
        runCurrent()

        // Which is the failure the player already draws: an empty deck, and a
        // way back out. It is only ever reported once the relay has been asked.
        assertFalse(collected.latest.loading)
        assertTrue(collected.latest.deck.isEmpty())
    }

    @Test
    fun `the deck opens on the clip that was tapped, not on the list it had first`() = runTest {
        val repository = FakeRemoteClaims()
        repository.feed.value = listOf(claim("other", createdAt = 9))
        val collected = collect(repository)

        // The author's other clip is newer, so the tapped one is not first.
        assertEquals(0, collected.latest.startIndex)

        repository.answers(claim("claim-1", createdAt = 2))
        runCurrent()

        assertEquals(listOf("30580:$stranger:other", address), collected.latest.deck.map { it.id })
        assertEquals(1, collected.latest.startIndex, "the deck opened on the clip the rider tapped")
    }

    @Test
    fun `a download's progress redraws the page without rebuilding the deck`() = runTest {
        val repository = FakeRemoteClaims()
        val fetches = MutableStateFlow<Map<String, Fetch>>(emptyMap())
        val collected = collect(repository, fetches)
        repository.answers(claim("claim-1"))
        runCurrent()
        val built = collected.pagesBuilt

        for (percent in 1..20) {
            fetches.value = mapOf(address to Fetch(percent = percent))
            runCurrent()
        }

        val video = collected.latest.deck.single().video as PlayerVideo.Fetchable
        assertEquals(20, video.progressPercent, "the page shows how far the download has got")
        assertEquals(built, collected.pagesBuilt, "a percentage does not resolve the deck against the database again")
    }

    @Test
    fun `a finished download does rebuild the deck, because the page now has a file`() = runTest {
        val repository = FakeRemoteClaims()
        val fetches = MutableStateFlow<Map<String, Fetch>>(emptyMap())
        val collected = collect(repository, fetches)
        repository.answers(claim("claim-1"))
        runCurrent()

        fetches.value = mapOf(address to Fetch(percent = 50))
        runCurrent()
        fetches.value = mapOf(address to Fetch(path = "/cache/feed/clip.mp4"))
        runCurrent()

        assertEquals(PlayerVideo.Local("/cache/feed/clip.mp4"), collected.latest.deck.single().video)
    }
}
