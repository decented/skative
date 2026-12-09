package dev.forgesworn.skative.ui.friends

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.social.SendResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One variant a friend has shared, in words. */
data class SharedRowUi(val key: TrickVariantKey, val label: String, val times: Int)

/** A sport's rows on the friend page. */
data class SharedGroupUi(val sport: Sport, val rows: List<SharedRowUi>)

/** One of the rider's suggestions to this friend, in words. */
data class SentRowUi(val id: String, val label: String, val note: String, val line: SentLine)

data class FriendDetailUiState(
    /** Everything they have landed and shared with the rider, by sport. */
    val shared: List<SharedGroupUi> = emptyList(),
    /** The part of [shared] the rider has no landed claim of. */
    val notYetYours: List<SharedGroupUi> = emptyList(),
    /** What the rider has suggested to this friend, newest first. */
    val sent: List<SentRowUi> = emptyList(),
    /** How many are waiting (SENT): at the limit, Send explains rather than sends. */
    val waiting: Int = 0,
    /** For the page's snackbar. */
    val message: String? = null,
)

/**
 * What the friend page knows beyond the friend: what they have shared, and
 * what the rider has suggested to them (§36b).
 *
 * The writes go on the container's scope, for the reason
 * [FriendsViewModel.rename] gives: they come from sheets and dialogs that
 * close in the same tap.
 */
class FriendDetailViewModel(application: Application, private val pubkey: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val resources = application.resources

    private val _state = MutableStateFlow(FriendDetailUiState())
    val state: StateFlow<FriendDetailUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { observeShared() }
        viewModelScope.launch { observeSent() }
    }

    private suspend fun observeSent() {
        combine(
            container.suggestions.observeSentTo(pubkey),
            container.suggestions.observeWaitingCount(pubkey),
        ) { sent, waiting -> sent to waiting }.collect { (sent, waiting) ->
            val rows = sent.map { suggestion ->
                val catalogue = container.catalogue.catalogue(suggestion.sport)
                SentRowUi(
                    id = suggestion.id,
                    label = ClaimLabel.build(catalogue, suggestion.trickId, suggestion.contextId, suggestion.modifierIds),
                    note = suggestion.note,
                    line = SentSuggestions.lineFor(suggestion) { ms -> SessionGrouper.localDate(ms) },
                )
            }
            _state.update { it.copy(sent = rows, waiting = waiting) }
        }
    }

    /**
     * Sends the draft to this friend. The repository decides whether it may
     * (Kin or Kith, and fewer than the limit waiting); what comes of it is the
     * snackbar's.
     */
    fun send(draft: SuggestDraft, friendName: String) {
        val trickId = draft.trickId ?: return
        container.appScope.launch {
            val catalogue = container.catalogue.catalogue(draft.sport)
            val label = ClaimLabel.build(catalogue, trickId, draft.contextId, draft.modifierIds.sorted())
            val result = runCatching {
                container.suggestions.send(
                    toPubkey = pubkey,
                    sport = draft.sport,
                    trickId = trickId,
                    contextId = draft.contextId,
                    modifierIds = draft.modifierIds.sorted(),
                    note = draft.note,
                )
            }
            val text = when (val outcome = result.getOrNull()) {
                is SendResult.Sent -> resources.getString(R.string.suggest_sent, label, friendName)
                SendResult.NotAFriend -> resources.getString(R.string.suggest_not_a_friend, friendName)
                is SendResult.LimitReached -> resources.getString(R.string.suggest_limit, outcome.waiting, friendName)
                null -> resources.getString(R.string.suggest_failed)
            }
            _state.update { it.copy(message = text) }
        }
    }

    /** Takes one of the rider's suggestions off the list, so a stuck "Waiting" cannot hold the limit for ever. */
    fun takeBack(id: String) {
        container.appScope.launch { runCatching { container.suggestions.removeSent(id) } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observeShared() {
        val theirs = container.friends.observeFriends().flatMapLatest { roster ->
            // Only a contact's claims, the same allow-list the feed uses.
            container.database.remoteClaimDao()
                .observeByAuthorForContacts(roster.map { it.pubkey }, pubkey.lowercase(), container.games.me())
        }
        combine(theirs, container.scrapbook.observeAllClaims()) { rows, mine ->
            FriendShared.of(
                theirs = rows.filter { it.authorPubkey.equals(pubkey, ignoreCase = true) }.map { it.toSharedFact() },
                mine = mine.map { MyClaimFact(it.claim.variantKey, it.claim.outcome) },
            )
        }.collect { result ->
            val shared = group(result.shared)
            val notYours = group(result.notYetYours)
            _state.update { it.copy(shared = shared, notYetYours = notYours) }
        }
    }

    /** Rows in words, grouped by sport; the catalogue is per sport, so this is the one place it is read. */
    private suspend fun group(variants: List<SharedVariant>): List<SharedGroupUi> =
        FriendShared.bySport(variants) { it.key.sport }.map { (sport, rows) ->
            val catalogue = container.catalogue.catalogue(sport)
            SharedGroupUi(
                sport = sport,
                rows = rows.map { variant ->
                    val key = variant.key
                    SharedRowUi(key, ClaimLabel.build(catalogue, key.trickId, key.contextId, key.modifierIds), variant.times)
                },
            )
        }

    /** "Add to working on": the same goal the trick page's toggle sets. Goals carry no modifiers. */
    fun addToWorkingOn(key: TrickVariantKey, label: String) {
        container.appScope.launch {
            container.scrapbook.setGoal(key.sport, key.trickId, key.contextId)
            _state.update { it.copy(message = resources.getString(R.string.friend_added_to_working_on, label)) }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        fun factory(application: Application, pubkey: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FriendDetailViewModel(application, pubkey) as T
            }
    }
}
