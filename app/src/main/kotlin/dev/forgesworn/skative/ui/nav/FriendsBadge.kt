package dev.forgesworn.skative.ui.nav

import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.InboxOffer

/**
 * Whether the bottom bar's Friends item should carry a badge (§35 session 3,
 * review): a pending clip offer, or a SKATE game whose move is the rider's.
 *
 * A filmer waiting on the rider is the same fact as a pending offer read the
 * other way round -- [InboxOffer.filmerPubkey] already names them on every
 * row -- so there is no third flow to combine here, only these two.
 *
 * [GameWithState.over] rather than `state.finished`: a game the opponent
 * left (§40) is done even though its letters do not say so, and it must
 * never keep lighting the badge for a move that will never be answered.
 */
fun friendsBadge(offers: List<InboxOffer>, games: List<GameWithState>, me: String): Boolean =
    offers.isNotEmpty() || games.any { !it.over && it.state.isTurnOf(me) }
