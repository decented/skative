package dev.forgesworn.skative.ui.game

import dev.forgesworn.skative.core.BagEntry
import dev.forgesworn.skative.core.BagSnapshot
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.PickRule
import dev.forgesworn.skative.core.PickStatus
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.core.SkateMove
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.ClaimDetail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GameBagPresentationTest {
    private val ada = "a".repeat(64)
    private val bo = "b".repeat(64)
    private val game = SkateGame("game", ada, bo, Sport.SKATE, createdAt = 0)
    private val variant = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("fakie"))

    private fun move(index: Int, rider: String, role: MoveRole, claimId: String) = SkateMove(
        gameId = game.id, index = index, claimAddress = "30580:$rider:$claimId",
        riderPubkey = rider, role = role, mode = MoveMode.COLLECTION,
        variant = variant, outcome = Outcome.LANDED, label = "Fakie kickflip on Flat ground",
        createdAt = index * 1000L, claimId = claimId,
    )

    private fun matchState() = GameState.derive(game, listOf(
        move(0, ada, MoveRole.SET, "used"),
        move(1, bo, MoveRole.MATCH, "theirs-match"),
        move(2, ada, MoveRole.SET, "missed-set").copy(outcome = Outcome.BAIL),
        move(3, bo, MoveRole.SET, "theirs-set"),
    ))

    private fun claim(id: String, modifiers: List<String> = listOf("fakie"), at: Long = 0) = ClaimDetail(
        Claim(id = id, sport = Sport.SKATE, trickId = "kickflip", contextId = "flat",
            modifierIds = modifiers, label = "Fakie kickflip on Flat ground", clipId = "clip-$id",
            sessionId = "session", performedAt = at, claimedAt = at, outcome = Outcome.LANDED),
        clip = null, source = null, session = null,
    )

    @Test fun `an active both-bags set supplies the turn instruction and limits the picker`() {
        val picking = game.copy(pick = PickRule.BOTH_BAGS)
        val state = GameState.derive(picking, emptyList(),
            challengerBag = BagSnapshot(ada, listOf(BagEntry(variant, true))),
            opponentBag = BagSnapshot(bo, listOf(BagEntry(variant, true))))
        val ui = GameUiState(game = picking, state = state, me = ada, pickLabel = "Fakie kickflip on Flat ground")
        assertEquals("Fakie kickflip on Flat ground", ui.turnTargetLabel)
        assertEquals(listOf("right"), GameBagPicker.select(state, listOf(claim("right"), claim("wrong", emptyList())), ada).clips.map { it.claim.id })
    }

    @Test fun `waiting and declined games retain setter choice`() {
        val waiting = GameState.derive(game.copy(pick = PickRule.BOTH_BAGS), emptyList())
        assertEquals(PickStatus.AWAITING_BAG, waiting.pickStatus)
        val ui = GameUiState(game = waiting.game, state = waiting, me = ada)
        assertNull(ui.turnTargetLabel)
        assertTrue(ui.pickBlocksMove)
        assertFalse(ui.copy(settingOwnTrick = true).pickBlocksMove)
        assertNull(ui.copy(state = waiting.copy(pickStatus = PickStatus.DECLINED)).turnTargetLabel)
        assertEquals(2, GameBagPicker.select(waiting, listOf(claim("one"), claim("two", emptyList())), ada).clips.size)
    }

    @Test fun `a missing seed retains setter choice even in an active game`() {
        val state = GameState.derive(game, emptyList()).copy(pickStatus = PickStatus.ACTIVE, pickWaitingOnUpload = true)
        assertNull(GameUiState(game = game, state = state, me = ada).turnTargetLabel)
        assertEquals(2, GameBagPicker.select(state, listOf(claim("one"), claim("two", emptyList())), ada).clips.size)
    }

    @Test fun `a match with a missing variant stays closed to all bag clips`() {
        val state = GameState.derive(game, emptyList()).copy(turnRole = MoveRole.MATCH, setVariant = null)
        val result = GameBagPicker.select(state, listOf(claim("one")), ada)
        assertTrue(result.clips.isEmpty())
        assertFalse(result.matchingClipsUsed)
    }

    @Test fun `matching clips already played have a different empty reason`() {
        val result = GameBagPicker.select(matchState(), listOf(claim("used")), ada)
        assertTrue(result.clips.isEmpty())
        assertTrue(result.matchingClipsUsed)
    }

    @Test fun `another modifier is not a matching clip even when already used`() {
        val result = GameBagPicker.select(matchState(), listOf(claim("used", emptyList())), ada)
        assertTrue(result.clips.isEmpty())
        assertFalse(result.matchingClipsUsed)
    }

    @Test fun `unused matches remain available newest first without replaying a clip`() {
        val result = GameBagPicker.select(matchState(), listOf(claim("used"), claim("old", at = 10), claim("new", at = 20)), ada)
        assertEquals(listOf("new", "old"), result.clips.map { it.claim.id })
        assertFalse(result.matchingClipsUsed)
        assertEquals("Fakie kickflip on Flat ground", GameUiState(state = matchState(), me = ada).turnTargetLabel)
    }

    @Test fun `live-only and another riders turn cannot offer a bag move`() {
        assertTrue(GameBagPicker.select(GameState.derive(game.copy(mode = GameMode.LIVE), emptyList()), listOf(claim("one")), ada).clips.isEmpty())
        val result = GameBagPicker.select(matchState(), listOf(claim("used")), bo)
        assertTrue(result.clips.isEmpty())
        assertFalse(result.matchingClipsUsed)
    }
}
