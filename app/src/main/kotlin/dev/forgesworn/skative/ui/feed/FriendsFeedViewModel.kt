package dev.forgesworn.skative.ui.feed

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FriendsFeedUiState(
    /** Friends' claims, newest first, the report filter's Hide already taken out. */
    val feed: List<RemoteClaim> = emptyList(),
    /** The report filter's verdict per address: a note, or a Blur the card covers. */
    val verdicts: Map<String, Verdict> = emptyMap(),
    /** Each friend's name, by lower-case pubkey. */
    val names: Map<String, String> = emptyMap(),
    val chip: FeedChip = FeedChip.ALL,
    val refreshing: Boolean = false,
    /** A refresh that did not reach the relays: shown once, then dismissed. */
    val message: String? = null,
)

/**
 * The Feed tab's Friends feed (navigation overhaul §5): what the Friends tab's
 * Feed segment held before the feed had a tab of its own.
 *
 * The same report-filtered flow the player's Feed deck reads, so the tab's rows
 * and the player's shelves are cut from one list. The subscription itself is
 * the container's and follows the friend list; pull to refresh asks the
 * relays once more, the way the Friends tab's Refresh does.
 */
class FriendsFeedViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(FriendsFeedUiState())
    val state: StateFlow<FriendsFeedUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            container.reportFilter.filter(container.feed.observeFeed()) { ReportItems.filterItem(it) }
                .collect { judged ->
                    _state.update {
                        it.copy(
                            feed = judged.map { (claim, _) -> claim },
                            verdicts = judged.associate { (claim, verdict) -> claim.address to verdict },
                        )
                    }
                }
        }
        viewModelScope.launch {
            container.friends.observeFriends().collect { friends ->
                _state.update { state -> state.copy(names = friends.associate { it.pubkey.lowercase() to it.displayName }) }
            }
        }
    }

    fun selectChip(chip: FeedChip) = _state.update { it.copy(chip = chip) }

    /** Pulls the feed once, with the friend list as My Signet has it now. */
    fun refresh() {
        if (_state.value.refreshing) return
        _state.update { it.copy(refreshing = true) }
        viewModelScope.launch {
            runCatching {
                container.contacts.refresh()
                container.relayPool.awaitReady(READY_TIMEOUT_MS)
                container.feed.start(container.appScope)
                container.feed.refreshOnce()
            }.onFailure { failure ->
                _state.update {
                    it.copy(message = failure.userMessage(getApplication<Application>(), R.string.friends_refresh_failed))
                }
            }
            _state.update { it.copy(refreshing = false) }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        private const val READY_TIMEOUT_MS = 5_000L

        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = FriendsFeedViewModel(application) as T
        }
    }
}
