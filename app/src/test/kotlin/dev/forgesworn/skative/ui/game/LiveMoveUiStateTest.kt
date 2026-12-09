package dev.forgesworn.skative.ui.game

import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.core.SkateMove
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.social.GameWithState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the live-move screen carries from the game into the claim it writes
 * (decisions-v0.2 §19).
 *
 * The bug this file exists for: the screen copied the set's trick and context
 * and dropped its modifiers. `TrickVariantKey` counts modifiers in its
 * equality, so a switch nollie set answered by a claim with no modifiers is
 * not a match at all -- and the refusal happens in `makeMove`, *after* the
 * clip has been written and the claim saved. The rider filmed their one take,
 * with no retake by design, and got an error instead of a move.
 */
class LiveMoveUiStateTest {

    private val ada = "a".repeat(64)
    private val bo = "b".repeat(64)

    private val game = SkateGame(
        id = "game-1",
        challengerPubkey = ada,
        opponentPubkey = bo,
        sport = Sport.SKATE,
        letters = "SKATE",
        tries = 1,
        mode = GameMode.ANY,
        createdAt = 1_757_000_000,
    )

    /** Ada's set: a switch nollie kickflip, which is three tags and not one. */
    private fun set(modifiers: List<String>) = SkateMove(
        gameId = game.id,
        index = 0,
        claimAddress = "30580:$ada:move-0",
        riderPubkey = ada,
        role = MoveRole.SET,
        mode = MoveMode.COLLECTION,
        variant = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", modifiers),
        outcome = Outcome.LANDED,
        label = "Switch nollie kickflip",
        capturedAt = 1_757_000_000_000,
        createdAt = 1_757_000_000_000,
    )

    private fun opened(moves: List<SkateMove>, me: String): LiveMoveUiState {
        val state = GameState.derive(game, moves)
        return LiveMoveUiState().openedOn(
            GameWithState(game = game, state = state, mine = false, lastActivityAt = game.createdAt * 1000),
            me = me,
            tricks = emptyList(),
        )
    }

    @Test
    fun `a match carries the whole variant it has to answer, modifiers and all`() {
        val screen = opened(listOf(set(listOf("nollie", "switch"))), me = bo)

        assertEquals(MoveRole.MATCH, screen.role)
        assertEquals("kickflip", screen.trickId)
        assertEquals("flat", screen.contextId)
        assertEquals(
            listOf("nollie", "switch"),
            screen.modifierIds,
            "the claim this screen writes has to be the same variant or it is not a match",
        )
    }

    @Test
    fun `a both-bags set is the game's pick, named and not searched for`() {
        val picked = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("fakie"))
        val bothBags = game.copy(pick = dev.forgesworn.skative.core.PickRule.BOTH_BAGS)
        val ada = dev.forgesworn.skative.core.BagSnapshot(this.ada, listOf(dev.forgesworn.skative.core.BagEntry(picked, true)))
        val bo = dev.forgesworn.skative.core.BagSnapshot(this.bo, listOf(dev.forgesworn.skative.core.BagEntry(picked, true)))
        val state = GameState.derive(bothBags, emptyList(), challengerBag = ada, opponentBag = bo)
        val screen = LiveMoveUiState().openedOn(
            GameWithState(bothBags, state, mine = true, lastActivityAt = 0, challengerBag = ada, opponentBag = bo),
            me = this.ada,
            tricks = emptyList(),
            pickedLabel = "Fakie kickflip on Flat",
        )
        assertEquals(MoveRole.SET, screen.role)
        assertEquals("kickflip", screen.trickId)
        assertEquals(listOf("fakie"), screen.modifierIds)
        assertEquals("Fakie kickflip on Flat", screen.pickedLabel)
        assertTrue(screen.trickFixed)
        assertFalse(screen.missing)

        // Bo has not accepted on his own phone: the recorder will not open for him.
        val unaccepted = GameState.derive(bothBags, listOf(set(listOf("fakie"))), challengerBag = ada)
        val onBo = LiveMoveUiState().openedOn(
            GameWithState(bothBags, unaccepted, mine = false, lastActivityAt = 0, challengerBag = ada),
            me = this.bo,
            tricks = emptyList(),
        )
        assertTrue(onBo.missing)
    }

    @Test
    fun `a set of the rider's own carries no modifiers from anywhere`() {
        val screen = opened(moves = emptyList(), me = ada)

        assertEquals(MoveRole.SET, screen.role)
        assertTrue(screen.modifierIds.isEmpty())
        assertEquals(null, screen.trickId, "nobody has set anything, so the rider names it")
    }

    @Test
    fun `naming a trick for a set does not inherit the last set's modifiers`() {
        // The screen was opened on a match, the set passed over, and the same
        // state is now being used to name a set. The modifiers belonged to the
        // trick that has gone.
        val screen = opened(listOf(set(listOf("switch"))), me = bo)
            .trickChosen("heelflip", listOf(Context("ledge", "Ledge", category = ContextCategory.STREET)))

        assertEquals("heelflip", screen.trickId)
        assertEquals("ledge", screen.contextId)
        assertTrue(screen.modifierIds.isEmpty())
    }

    @Test
    fun `a trick the catalogue lists no context for can still be sent`() {
        val screen = opened(moves = emptyList(), me = ada)
            .trickChosen("boneless", contexts = emptyList())
            .copy(take = take(), outcome = Outcome.LANDED)

        assertEquals(LiveMoveUiState.NO_CONTEXT, screen.contextId)
        assertTrue(screen.canSend, "Send greyed out for ever, with nothing on screen saying why, is the worse answer")
    }

    @Test
    fun `a set with no trick named cannot be sent`() {
        val screen = opened(moves = emptyList(), me = ada).copy(take = take(), outcome = Outcome.BAIL)

        assertFalse(screen.canSend, "the app cannot invent what a set was")
    }

    private fun take() = SourceVideo(
        id = "source-1",
        sha256 = "c".repeat(64),
        capturedAt = 1_757_000_100_000,
        durationMs = 6_000,
        width = 1080,
        height = 1920,
    )
}
