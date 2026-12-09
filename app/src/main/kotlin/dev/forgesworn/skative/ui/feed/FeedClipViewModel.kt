package dev.forgesworn.skative.ui.feed

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.data.db.ProfileEntity
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.ClipFlag
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FeedClipUiState(
    val row: PublicFeedEntity? = null,
    val profile: ProfileEntity? = null,
    val muted: Boolean = false,
    /** The report filter's verdict on this clip (Hide kept: a sheet shows the warning), or null until known. */
    val flag: ClipFlag? = null,
    val message: String? = null,
)

/** One clip out of the Everyone feed, and the three things a rider can do about it (§14). */
class FeedClipViewModel(
    application: Application,
    private val eventId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(FeedClipUiState())
    val state: StateFlow<FeedClipUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val row = container.database.publicFeedDao().byId(eventId)
            val profile = row?.let { container.database.profileDao().byPubkey(it.authorPubkey) }
            val hidden = row?.let { container.mutes.isMuted(it.authorPubkey) } ?: false
            _state.update { it.copy(row = row, profile = profile, muted = hidden) }
            if (row != null) {
                val item = ReportItems.filterItem(row)
                viewModelScope.launch {
                    container.reportFilter.verdictFor(item)
                        .map { ClipFlag(item.itemKey, it, item.contentWarningU18) }
                        .collect { flag -> _state.update { it.copy(flag = flag) } }
                }
            }
            container.mutes.observeMuted().collect { blocked ->
                _state.update { it.copy(muted = !container.mutes.publicFeedAllowed() ||
                    row?.authorPubkey?.lowercase() in blocked) }
            }
        }
    }

    /**
     * The `nostr:` URI to hand to whatever else is installed, with the relays
     * this device actually talks to as hints -- a bare id names the event and
     * tells the other client nothing about where to find it.
     *
     * A Skative claim or spot is handed over as an `naddr` rather than an
     * `nevent`: those kinds are replaceable, so their event id is only the
     * current draft while the address is the thing itself. Everything else --
     * a kind 22 video, say -- is an ordinary event and gets an `nevent`.
     */
    fun nostrUri(): String? {
        val row = _state.value.row ?: return null
        val relays = container.relayPool.relays.value
        val address = row.claimAddress?.takeIf { row.kind == SkativeKinds.CLAIM || row.kind == SkativeKinds.SPOT }
        return address?.let { naddrUri(it, relays) } ?: neventUri(row.id, row.authorPubkey, row.kind, relays)
    }

    fun mute() {
        val row = _state.value.row ?: return
        viewModelScope.launch {
            runCatching {
                container.mutes.mute(row.authorPubkey)
                container.outbox.kick()
            }.onSuccess {
                _state.update { it.copy(muted = true) }
            }.onFailure { failure -> _state.update { it.copy(message = failure.userMessage(getApplication<Application>(), R.string.mute_failed)) } }
        }
    }

    fun say(message: String) = _state.update { it.copy(message = message) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Whether this device is already hiding the author, for a screen opened from a link. */
    private suspend fun refreshMuted() {
        val row = _state.value.row ?: return
        val muted = container.mutes.isMuted(row.authorPubkey)
        _state.update { it.copy(muted = muted) }
    }

    companion object {
        fun factory(application: Application, eventId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FeedClipViewModel(application, eventId) as T
            }
    }
}
