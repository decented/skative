package dev.forgesworn.skative.ui.game

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.BothBags
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.DerivedMove
import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.PickRule
import dev.forgesworn.skative.core.PickStatus
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.displayNameFor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One move as the screen draws it: the game's reading of it, plus the local
 * things the game does not know -- whose it is, whether there is a picture,
 * and whether the other rider has asked to see it again.
 */
data class MoveRow(
    val derived: DerivedMove,
    val mine: Boolean,
    val thumbnailPath: String? = null,
    val claimId: String? = null,
    val questioned: Boolean = false,
) {
    val index: Int get() = derived.move.index
}

data class GameUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    val game: SkateGame? = null,
    val state: GameState? = null,
    val me: String = "",
    val opponentName: String = "",
    val moves: List<MoveRow> = emptyList(),
    /** The clips a "from the bag" move could legally be made with, newest first. */
    val pickable: List<ClaimDetail> = emptyList(),
    val showingPicker: Boolean = false,
    /** Matching clips exist, but every one has already been played in this game. */
    val matchingClipsUsed: Boolean = false,
    /** Catalogue trick name for an empty picker, separate from its full variant instruction. */
    val matchingTrickName: String? = null,
    /** The move an "another angle" ask is being written for. */
    val askingAngleFor: Int? = null,
    val angleNote: String = "",
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /** Set when the opponent left the game by deleting their copy (§40). */
    val leftByPubkey: String? = null,
    /** The trick the game picked for the next set, rendered (§19a). */
    val pickLabel: String? = null,
    /**
     * For the opponent of a both-bags game they have not accepted yet: the
     * pool accepting would make. Empty means nothing in common, and the
     * accept button is disabled with the reason. Null while not relevant.
     */
    val sharePreview: BothBags.Pool? = null,
    /** The challenger chose not to wait for the bag and to set their own trick (§19a). */
    val settingOwnTrick: Boolean = false,
) {
    val myTurn: Boolean get() = leftByPubkey == null && state?.isTurnOf(me) == true

    /** This rider is the one who was challenged. */
    val challenged: Boolean get() = game?.opponentPubkey?.equals(me, ignoreCase = true) == true

    /** The pick rule is what holds the move buttons back, not the turn (§19a). */
    val pickBlocksMove: Boolean
        get() {
            val derived = state ?: return false
            if (derived.game.pick != PickRule.BOTH_BAGS) return false
            return when (derived.pickStatus) {
                PickStatus.AWAITING_BAG -> challenged || !settingOwnTrick
                // A set owed with no pick is one whose seed never came: setter's choice (review P3-5).
                else -> false
            }
        }

    /** The required variant, including an active both-bags set; null keeps setter's choice intact. */
    val turnTargetLabel: String?
        get() = when {
            state?.turnRole == MoveRole.MATCH -> state.setLabel
            state?.pickActive == true -> pickLabel
            else -> null
        }

    /** Whether a clip out of the bag is a legal move here at all (§19's live-only games). */
    val bagAllowed: Boolean get() = game?.mode != GameMode.LIVE
}

/**
 * One game of SKATE (decisions-v0.2 §19).
 *
 * The screen shows a derived game and offers exactly the moves the rules
 * allow, which is the whole of what a view model can usefully do here: the
 * rules are [GameState]'s, the sending is the repository's, and the only
 * decision made in this file is which clips to put in the picker.
 *
 * That decision is worth stating. When the rider owes a **match**, the picker
 * holds clips of that trick variant and nothing else -- offering the rest
 * would be offering moves the opponent's device is going to ignore. When they
 * are **setting**, it holds their recent clips of the game's sport, because a
 * setter may set anything. Either way a clip already played in this game is
 * left out: the same video answering two moves is not a game.
 */
class GameViewModel(
    application: Application,
    private val gameId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(GameUiState())
    val state: StateFlow<GameUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                container.games.observeGame(gameId),
                container.games.observeAngleRequests(gameId),
                container.scrapbook.observeAllClaims(),
            ) { game, asks, claims -> Triple(game, asks, claims) }
                .combine(container.friends.observeFriends()) { inputs, friends -> inputs to friends }
                .collect { (inputs, friends) ->
                    val (game, asks, claims) = inputs
                    if (game == null) {
                        _state.update { it.copy(loading = false, missing = true) }
                        return@collect
                    }
                    val me = container.games.me()
                    val opponent = game.game.otherRider(me)
                    val pickLabel = game.state.pickedVariant?.let { variant ->
                        val book = container.catalogue.catalogue(game.game.sport)
                        ClaimLabel.build(book, variant.trickId, variant.contextId, variant.modifierIds)
                    }
                    val preview = if (game.state.pickStatus == PickStatus.AWAITING_BAG &&
                        game.game.opponentPubkey.equals(me, ignoreCase = true)
                    ) {
                        runCatching { container.games.previewShare(game) }.getOrNull()
                    } else {
                        null
                    }
                    val picker = GameBagPicker.select(game.state, claims, me)
                    val target = GameBagPicker.targetVariant(game.state)
                    val targetTrickName = target?.let {
                        container.catalogue.catalogue(game.game.sport).trick(it.trickId)?.name ?: it.trickId
                    }
                    val byClaimId = claims.associateBy { it.claim.id }
                    val questioned = asks.map { it.moveIndex }.toSet()

                    _state.update { current ->
                        current.copy(
                            loading = false,
                            missing = false,
                            game = game.game,
                            state = game.state,
                            me = me,
                            opponentName = displayNameFor(opponent, friends),
                            moves = game.state.moves.map { derived ->
                                val local = derived.move.claimId?.let { byClaimId[it] }
                                MoveRow(
                                    derived = derived,
                                    mine = derived.move.riderPubkey.equals(me, ignoreCase = true),
                                    thumbnailPath = local?.clip?.thumbnailPath,
                                    claimId = local?.claim?.id,
                                    questioned = derived.move.index in questioned,
                                )
                            },
                            pickable = picker.clips,
                            matchingClipsUsed = picker.matchingClipsUsed,
                            matchingTrickName = targetTrickName,
                            leftByPubkey = game.leftByPubkey,
                            pickLabel = pickLabel,
                            sharePreview = preview,
                        )
                    }
                }
        }
    }

    /** "Don't wait": the challenger sets their own trick before the bag comes (§19a). */
    fun setOwnTrick() = _state.update { it.copy(settingOwnTrick = true) }

    /** "Accept and share your bag" (§19a): the disclosure line is on the button. */
    fun shareBag() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.games.shareBag(gameId) }
                .onSuccess {
                    container.outbox.kick()
                    _state.update { it.copy(busy = false, message = SHARED) }
                }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.message) } }
        }
    }

    fun openPicker(open: Boolean) = _state.update { it.copy(showingPicker = open) }

    /** Plays a clip out of the bag as this game's next move (§19's `collection` mode). */
    fun playFromBag(claimId: String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, showingPicker = false, error = null) }
        viewModelScope.launch {
            runCatching { container.games.makeMove(gameId, claimId, MoveMode.COLLECTION) }
                .onSuccess {
                    container.outbox.kick()
                    _state.update { it.copy(busy = false, message = SENT) }
                }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.message) } }
        }
    }

    fun startAngleAsk(moveIndex: Int?) = _state.update { it.copy(askingAngleFor = moveIndex, angleNote = "") }

    fun onAngleNoteChanged(note: String) = _state.update { it.copy(angleNote = note) }

    /** §19's one disagreement: private, to the opponent, published nowhere. */
    fun sendAngleAsk() {
        val moveIndex = _state.value.askingAngleFor ?: return
        val note = _state.value.angleNote
        _state.update { it.copy(askingAngleFor = null, angleNote = "", busy = true) }
        viewModelScope.launch {
            runCatching { container.games.askForAngle(gameId, moveIndex, note) }
                .onSuccess {
                    container.outbox.kick()
                    _state.update { it.copy(busy = false, message = ASKED) }
                }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.message) } }
        }
    }

    /**
     * Takes the game out of the list, on this phone only.
     *
     * On the container's scope, not this one: the screen pops in the same
     * breath, and a write cancelled by that teardown leaves a game the rider
     * has just dismissed sitting there when they come back.
     */
    fun hide() {
        container.appScope.launch { container.games.hide(gameId) }
    }

    /**
     * Deletes the game outright (§40), on the container's scope for [hide]'s
     * reason: the screen navigates back the moment this is called.
     */
    fun delete() {
        container.appScope.launch { runCatching { container.games.delete(gameId) } }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        private const val SENT = "Sent. It is their move."
        private const val ASKED = "Asked. Only they will see it."
        private const val SHARED = "Shared. The game picks the tricks from here."

        fun factory(application: Application, gameId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    GameViewModel(application, gameId) as T
            }
    }
}

/**
 * Whether §19a holds this rider's move back: they were challenged to a
 * both-bags game and have not accepted. The challenger waiting on a bag is
 * not held back here -- an older Skative never sends one -- only on the game
 * screen, behind "set my own trick instead". A set owed with no pick is not
 * held back either: its seed is the other rider's clip hash, and a move that
 * came without one (another client) leaves that set setter's choice (review
 * P3-5).
 */
internal fun blockedByPick(game: GameWithState, me: String): Boolean {
    val state = game.state
    if (game.game.pick != PickRule.BOTH_BAGS) return false
    return state.pickStatus == PickStatus.AWAITING_BAG && game.game.opponentPubkey.equals(me, ignoreCase = true)
}
