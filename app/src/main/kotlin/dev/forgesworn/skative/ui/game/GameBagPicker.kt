package dev.forgesworn.skative.ui.game

import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.ClaimDetail

internal data class GameBagSelection(val clips: List<ClaimDetail>, val matchingClipsUsed: Boolean = false)

/** The existing picker rules, with the empty reason retained before played clips are removed. */
internal object GameBagPicker {
    fun targetVariant(state: GameState): TrickVariantKey? = when {
        state.turnRole == MoveRole.MATCH -> state.setVariant
        state.pickActive -> state.pickedVariant
        else -> null
    }

    fun select(state: GameState, claims: List<ClaimDetail>, me: String): GameBagSelection {
        if (!state.isTurnOf(me) || state.game.mode == GameMode.LIVE) return GameBagSelection(emptyList())
        val target = targetVariant(state)
        if (state.turnRole == MoveRole.MATCH && target == null) return GameBagSelection(emptyList())
        val matching = claims.filter {
            it.claim.sport == state.game.sport && (target == null || it.claim.variantKey == target)
        }
        val played = state.moves.mapNotNull { it.move.claimId }.toSet()
        val available = matching.filter { it.claim.id !in played }.sortedByDescending { it.claim.performedAt }
        return GameBagSelection(
            clips = available,
            matchingClipsUsed = target != null && matching.isNotEmpty() && available.isEmpty(),
        )
    }
}
