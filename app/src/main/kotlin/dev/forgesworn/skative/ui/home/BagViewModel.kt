package dev.forgesworn.skative.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.FirstTutorial
import dev.forgesworn.skative.ui.trick.TutorialUploads
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Recommendations
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.GoalFact
import dev.forgesworn.skative.core.HiddenSuggestions
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.TrickGoal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One square in the bag: a trick variant, drawn from its most recent clip. */
data class StickerCardUi(
    val claimId: String,
    val variantKey: String,
    val stickerPath: String,
    // Default so ui/clip's sibling-card StickerCardUi(...) call sites (which
    // don't need the trick-detail shortcut) don't have to pass these.
    val trickId: String = "",
    val contextId: String = "",
    val trickName: String,
    val contextName: String,
    val modifierNames: List<String>,
    val state: ProgressionState,
    val clipCount: Int,
    val performedAt: Long,
    /**
     * How the clip went (§20a).
     *
     * On the card rather than a "this is a bail" flag at the call site,
     * because there are three outcomes now and a boolean badge said "Bail"
     * over a fail.
     */
    val outcome: Outcome = Outcome.LANDED,
)

/** One train in the Bag: a run the rider filmed, rather than a trick they landed (§15). */
data class TrainCardUi(
    val trainId: String,
    val title: String,
    val stickerPath: String?,
    val riderCount: Int,
    val segmentCount: Int,
    val createdAt: Long,
)

/**
 * One of the rider's clips as the map of their tricks needs it (§20c).
 *
 * The claim itself, because [dev.forgesworn.skative.core.TricksMap] counts
 * pins from claims and a second copy of the fields it reads is a second copy
 * that can disagree -- plus the two things a screen needs and a claim does not
 * carry: the trick's name out of the catalogue, and where its sticker is on
 * disk.
 */
data class MapClipUi(
    val claim: Claim,
    val trickName: String,
    /** The rest of the variant: its context and modifiers, in one line. */
    val variantLabel: String,
    val stickerPath: String,
)

/** A "working on it" goal with no clip yet, so it has no sticker to show. */
data class GoalCardUi(
    val trickId: String,
    val contextId: String,
    val trickName: String,
    val contextName: String,
)

data class BagUiState(
    val sport: Sport,
    val loading: Boolean = true,
    val recent: List<StickerCardUi> = emptyList(),
    val inTheBag: List<StickerCardUi> = emptyList(),
    val landed: List<StickerCardUi> = emptyList(),
    val working: List<StickerCardUi> = emptyList(),
    val workingGoals: List<GoalCardUi> = emptyList(),
    /** Own bail clips, newest first: §14's "bails are celebrated". */
    val bails: List<StickerCardUi> = emptyList(),
    /** Own sketchy clips, newest first: its own row beside Bails (§30). */
    val sketchy: List<StickerCardUi> = emptyList(),
    /** The runs the rider filmed, newest first (§15). */
    val trains: List<TrainCardUi> = emptyList(),
    val suggestions: List<SuggestionCardUi> = emptyList(),
    /** What friends have suggested (§36b): drawn ahead of [suggestions] in Up next. */
    val friendSuggestions: List<SuggestionCardUi> = emptyList(),
    val almostInBag: List<SuggestionCardUi> = emptyList(),
    val starters: List<SuggestionCardUi> = emptyList(),
    /**
     * The rows of clips, in screen order: [BagShelves.shelves] with a card per
     * item. The player's Bag shelves are the same function's output, so this
     * is what a swipe in the player walks.
     */
    val clipRows: List<BagRow> = emptyList(),
    /** Every clip of this sport, for the map and its sheet (§20c). */
    val mapClips: List<MapClipUi> = emptyList(),
    /**
     * The directory records for the spots those clips name.
     *
     * Only the ones this phone has: a spot id with no record is what
     * [dev.forgesworn.skative.core.TricksMap] counts as "no spot", because
     * there is no coordinate to draw a pin at.
     */
    val spotsById: Map<String, Spot> = emptyMap(),
    /**
     * For each trick of this sport with any tutorial (the rider's own or a
     * friend's, §32), the first one in §32a's order: what a suggestion card's
     * "Tutorial" chip opens. An uploaded one counts only when the report
     * filter shows it plainly.
     */
    val tutorialFirst: Map<String, FirstTutorial> = emptyMap(),
) {
    /** Collapse only the repeated presentation; all variant cards and both player decks stay intact. */
    val repeatsWholeCollection: Boolean
        get() = BagSections.repeatsWholeCollection(
            recent.map { it.claimId },
            (inTheBag + landed + working).map { it.claimId },
        )

    val isEmpty: Boolean get() = !loading && recent.isEmpty() && friendSuggestions.isEmpty()
}

/**
 * The bag for one sport: the newest stickers, then the variants that are in
 * the bag, landed, and being worked on (decisions-v0.2 §3), topped with
 * "up next" suggestions and near-misses (spec §17, §33).
 */
class BagViewModel(
    application: Application,
    private val sport: Sport,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val resources = application.resources
    private val titles = BagShelves.Titles.from(resources)

    private val _state = MutableStateFlow(BagUiState(sport = sport))
    val state: StateFlow<BagUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            container.scrapbook.observeClaims(sport)
                .combine(container.scrapbook.observeGoals(sport)) { claims, goals -> claims to goals }
                // The in-the-bag threshold is the rider's to choose (§3), so it
                // is a flow: changing it in Settings has to re-sort the bag,
                // not wait for the next clip.
                .combine(container.progressionPreferences.settings) { (claims, goals), settings ->
                    Triple(claims, goals, settings)
                }
                // "Not for me" is the rider's too: hiding a card has to take it
                // off the Bag at once.
                .combine(container.suggestionPreferences.hidden(sport.id)) { (claims, goals, settings), hidden ->
                    BagInputs(claims, goals, settings, hidden)
                }
                .collect { inputs ->
                    _state.value = buildState(inputs.claims, inputs.goals, inputs.settings, inputs.hidden)
                        .copy(
                            trains = _state.value.trains,
                            friendSuggestions = _state.value.friendSuggestions,
                            tutorialFirst = _state.value.tutorialFirst,
                        )
                }
        }
        // Friends' suggestions have a store of their own, so their cards follow
        // it rather than waiting on the next clip.
        viewModelScope.launch {
            combine(container.suggestions.observeIncoming(sport), container.friends.observeFriends()) { incoming, friends ->
                incoming to friends.associate { it.pubkey.lowercase() to it.displayName }
            }.collect { (incoming, names) ->
                val catalogue = container.catalogue.catalogue(sport)
                val wantsToSee = { name: String -> resources.getString(R.string.friend_wants_to_see, name) }
                val cards = SuggestionCards.friendCards(catalogue, sport, incoming, names)
                    .map { SuggestionCards.friendCardUi(it, wantsToSee(it.friendName)) }
                _state.update { it.copy(friendSuggestions = cards) }
            }
        }
        // §32: the "Tutorial" chip on a suggestion follows the saved links and the uploads, not the next clip.
        viewModelScope.launch {
            combine(
                container.tutorials.observeSavedBySport(sport),
                TutorialUploads.judged(container.reportFilter, container.tutorialVideos.observeForSport(sport)),
                TutorialUploads::chips,
            ).collect { first ->
                _state.update { it.copy(tutorialFirst = first) }
            }
        }
        viewModelScope.launch {
            container.trains.observeTrains(sport).collect { trains ->
                val storage = container.mediaStorage
                val cards = trains.map { detail ->
                    TrainCardUi(
                        trainId = detail.train.id,
                        title = container.database.sessionDao().byId(detail.train.sessionId)?.spotName
                            ?: container.database.sessionDao().byId(detail.train.sessionId)?.date
                            ?: "Train",
                        stickerPath = detail.train.clipId?.let { storage.stickerFile(it).absolutePath },
                        riderCount = detail.riderCount,
                        segmentCount = detail.segments.size,
                        createdAt = detail.train.createdAt,
                    )
                }
                _state.update { it.copy(trains = cards) }
            }
        }
    }

    private suspend fun buildState(
        claims: List<ClaimDetail>,
        goals: List<TrickGoal>,
        settings: ProgressionSettings,
        hidden: HiddenSuggestions,
    ): BagUiState {
        val catalogue = container.catalogue.catalogue(sport)
        val storage = container.mediaStorage

        // §2 of the navigation overhaul: the rows come from the one function
        // the player builds its shelves with, and the cards from those rows.
        val shelves = BagShelves.shelves(claims, settings, titles)
        val rows = BagCards.rows(shelves, claims, settings, catalogue) { clipId ->
            storage.stickerFile(clipId).absolutePath
        }
        fun row(id: String) = rows.firstOrNull { it.id == id }?.cards.orEmpty()
        val cards = BagShelves.variants(claims, settings).map { it.face.claim }

        // A goal only gets its own row once it has no clips of its own yet;
        // once a clip lands it already shows up as a sticker in `working`.
        val claimedTrickContexts = cards.map { it.trickId to it.contextId }.toSet()
        val workingGoals = goals
            .filter { (it.trickId to it.contextId) !in claimedTrickContexts }
            .map { goal ->
                GoalCardUi(
                    trickId = goal.trickId,
                    contextId = goal.contextId,
                    trickName = catalogue.trick(goal.trickId)?.name ?: goal.trickId,
                    contextName = catalogue.context(goal.contextId)?.name ?: goal.contextId,
                )
            }

        // §20c's map: every clip of this sport, with the words for it, and the
        // directory records for the spots they name.
        val mapClips = claims.map { detail ->
            val claim = detail.claim
            MapClipUi(
                claim = claim,
                trickName = catalogue.trick(claim.trickId)?.name ?: claim.trickId,
                variantLabel = (
                    claim.modifierIds.mapNotNull { catalogue.modifier(it)?.name } +
                        (catalogue.context(claim.contextId)?.name ?: claim.contextId)
                    ).joinToString(" · "),
                stickerPath = storage.stickerFile(claim.clipId).absolutePath,
            )
        }

        val recommendations = Recommendations.forSport(
            catalogue,
            claims.map { it.toFact() },
            settings,
            goals = goals.map { GoalFact(it.trickId, it.contextId, it.createdAt) },
            hidden = hidden,
        )
        val starters = if (claims.isEmpty()) Recommendations.starters(catalogue) else emptyList()

        return BagUiState(
            sport = sport,
            loading = false,
            recent = row(BagShelves.LATEST),
            inTheBag = row(BagShelves.IN_THE_BAG),
            landed = row(BagShelves.LANDED),
            working = row(BagShelves.WORKING),
            workingGoals = workingGoals,
            bails = row(BagShelves.BAILS),
            sketchy = row(BagShelves.SKETCHY),
            clipRows = rows,
            suggestions = recommendations.suggestions.map { SuggestionCards.card(catalogue, it, withMenu = true) },
            almostInBag = recommendations.almostInBag.map { SuggestionCards.card(catalogue, it, withMenu = false) },
            starters = starters.map { SuggestionCards.card(catalogue, it, withMenu = false) },
            mapClips = mapClips,
            spotsById = spotsFor(claims),
        )
    }

    /**
     * The directory records for the spots this rider's clips actually name.
     *
     * Asked for one id at a time rather than read off
     * [dev.forgesworn.skative.data.SpotsRepository.observeSpots], which
     * decodes every seeded park in the country -- thousands of rows -- to
     * answer a question about the handful of places one rider has been. Not
     * cached, so a spot created or edited after the Bag was opened is on the
     * map the next time the claims change rather than the next time the app
     * starts.
     */
    private suspend fun spotsFor(claims: List<ClaimDetail>): Map<String, Spot> =
        claims.mapNotNull { it.claim.spotId }
            .toSet()
            .mapNotNull { id -> container.spots.spot(id)?.let { id to it } }
            .toMap()

    /** Runs a card's menu choice; the Bag redraws itself from the stores. */
    fun apply(action: SuggestionAction) {
        viewModelScope.launch {
            when (action) {
                is SuggestionAction.HideTrick -> container.suggestionPreferences.hideTrick(sport.id, action.trickId)
                is SuggestionAction.HideContext -> container.suggestionPreferences.hideContext(sport.id, action.contextId)
                is SuggestionAction.StopWorking -> container.scrapbook.clearGoal(sport, action.trickId, action.contextId)
                is SuggestionAction.TakeOn -> container.suggestions.takeOn(action.suggestionId)
                is SuggestionAction.MakeGame -> container.suggestions.markTaken(action.suggestionId)
                is SuggestionAction.DismissFriend -> container.suggestions.dismiss(action.suggestionId)
                is SuggestionAction.MuteFriend -> container.suggestions.mute(action.friendPubkey)
            }
        }
    }

    /** Takes back a hide (the snackbar's Undo). */
    fun undo(action: SuggestionAction) {
        viewModelScope.launch {
            when (action) {
                is SuggestionAction.HideTrick -> container.suggestionPreferences.unhideTrick(sport.id, action.trickId)
                is SuggestionAction.HideContext -> container.suggestionPreferences.unhideContext(sport.id, action.contextId)
                is SuggestionAction.MuteFriend -> container.suggestions.unmute(action.friendPubkey)
                is SuggestionAction.StopWorking,
                is SuggestionAction.TakeOn,
                is SuggestionAction.MakeGame,
                is SuggestionAction.DismissFriend,
                -> Unit
            }
        }
    }

    private data class BagInputs(
        val claims: List<ClaimDetail>,
        val goals: List<TrickGoal>,
        val settings: ProgressionSettings,
        val hidden: HiddenSuggestions,
    )

    companion object {
        fun factory(application: Application, sport: Sport): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    BagViewModel(application, sport) as T
            }
    }
}
