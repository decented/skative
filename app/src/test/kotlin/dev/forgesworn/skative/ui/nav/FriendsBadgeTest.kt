package dev.forgesworn.skative.ui.nav

import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.social.ClipOfferState
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.InboxOffer
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The bottom bar's Friends badge (§35 session 3, review). */
class FriendsBadgeTest {

    private val me = "a".repeat(64)
    private val them = "b".repeat(64)

    private fun offer() = InboxOffer(
        id = "offer-1",
        filmerPubkey = them,
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = emptyList(),
        label = "Kickflip",
        performed = null,
        spotId = null,
        trainId = "train-1",
        startMs = 0,
        endMs = 3_000,
        blobHash = "a".repeat(64),
        blobUrl = "https://example.test/blob",
        imageUrl = null,
        contentKeyHex = "b".repeat(64),
        chunkSize = null,
        caption = "",
        state = ClipOfferState.PENDING,
        createdAt = 1L,
        claimId = null,
        stickerPath = null,
    )

    private fun game(challenger: String, opponent: String = them, leftByPubkey: String? = null): GameWithState {
        val wire = SkateGame(
            id = "game-1",
            challengerPubkey = challenger,
            opponentPubkey = opponent,
            sport = Sport.SKATE,
            createdAt = 1L,
        )
        val state = GameState.derive(wire, emptyList())
        return GameWithState(
            game = wire,
            state = state,
            mine = challenger == me,
            lastActivityAt = 1L,
            leftByPubkey = leftByPubkey,
        )
    }

    @Test
    fun `no badge with nothing waiting`() {
        assertFalse(friendsBadge(emptyList(), emptyList(), me))
    }

    @Test
    fun `a pending offer lights the badge`() {
        assertTrue(friendsBadge(listOf(offer()), emptyList(), me))
    }

    @Test
    fun `the rider's own move in an open game lights the badge`() {
        // The challenger sets first, so a fresh game with the rider as
        // challenger is the rider's move.
        assertTrue(friendsBadge(emptyList(), listOf(game(challenger = me)), me))
    }

    @Test
    fun `waiting on the opponent's move does not light the badge`() {
        assertFalse(friendsBadge(emptyList(), listOf(game(challenger = them, opponent = me)), me))
    }

    @Test
    fun `a game the opponent left does not light the badge, even though it was the rider's move`() {
        val leftGame = game(challenger = me, leftByPubkey = them)
        assertFalse(friendsBadge(emptyList(), listOf(leftGame), me))
    }
}
