package dev.forgesworn.skative.ui.vouch

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.FilmerVouch
import dev.forgesworn.skative.protocol.VouchMethod
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WitnessPickerUiState(
    val friendName: String = "",
    val claims: List<RemoteClaim> = emptyList(),
    val selected: RemoteClaim? = null,
    /**
     * A vouch is signing and queuing (review round 6, P3): both vouch
     * buttons on [VouchDialog] stay `enabled = !busy` while this is true, so
     * a second tap before `onSuccess` cannot sign a second kind 31000 for the
     * same claim with a different `method`.
     */
    val busy: Boolean = false,
    /**
     * This device's own key, so the picker can tell whether the claim it has
     * open names the person holding the phone as its filmer (§3).
     * [dev.forgesworn.skative.ui.feed.RemoteClipUiState.myPubkey]'s shape.
     */
    val myPubkey: String? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Vouching for someone else's claim.
 *
 * A vouch is never more visible than the claim it references (decisions v0.2
 * section 4), so the tier of the claim decides how the vouch travels: a Public
 * claim gets a plain kind 31000, a Friends claim gets one gift-wrapped to the
 * claimant and nobody else.
 */
class VouchViewModel(application: Application, private val pubkey: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(WitnessPickerUiState())
    val state: StateFlow<WitnessPickerUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            container.signers.activePubkey.collect { mine ->
                _state.update { it.copy(myPubkey = mine?.takeIf { key -> key.isNotBlank() }) }
            }
        }
        viewModelScope.launch {
            container.friends.friend(pubkey)?.let { friend ->
                _state.update { it.copy(friendName = friend.displayName) }
            }
        }
        viewModelScope.launch {
            container.feed.observeByAuthor(pubkey).collect { claims ->
                // Today first: a witness vouch is nearly always about something
                // that happened in the last hour, at the spot you are standing in.
                val today = SessionGrouper.localDate(System.currentTimeMillis())
                _state.update {
                    it.copy(
                        claims = claims.sortedWith(
                            compareByDescending<RemoteClaim> { claim -> claim.performed == today }
                                .thenByDescending { claim -> claim.createdAt },
                        ),
                    )
                }
            }
        }
    }

    fun select(claim: RemoteClaim?) = _state.update { it.copy(selected = claim) }

    /**
     * The filmer's own confirmation (§3), from the witness picker: the same
     * vouch, with §15's `role` = `filmer` on it.
     * [dev.forgesworn.skative.ui.feed.RemoteClipViewModel.confirmFilmed]'s
     * shape, and gated the same way.
     */
    fun confirmFilmed(clean: Boolean) {
        if (!canConfirmFilmed(_state.value)) return
        submit(VouchMethod.WITNESSED_IN_PERSON, clean, FilmerVouch.FILMER)
    }

    fun submit(method: VouchMethod, clean: Boolean, role: String? = null) {
        val current = _state.value
        // A second tap while the first vouch is still signing must do
        // nothing, not queue a second one (review round 6, P3). Checked
        // synchronously against [_state.value], the same way
        // `RemoteClipViewModel.vouch` is.
        if (!canStartVouch(current)) return
        val claim = current.selected ?: return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            runCatching {
                container.publisher.vouch(
                    claimAddress = claim.address,
                    claimantPubkey = claim.authorPubkey,
                    claimContentHash = claim.contentHash,
                    method = method,
                    clean = clean,
                    role = role,
                )
                container.outbox.kick()
            }.onSuccess {
                _state.update {
                    it.copy(
                        selected = null,
                        busy = false,
                        message = "Vouch queued. It goes out with your next signal.",
                    )
                }
            }.onFailure { failure ->
                _state.update { it.copy(busy = false, error = failure.userMessage(getApplication<Application>(), R.string.vouch_failed)) }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        fun factory(application: Application, pubkey: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    VouchViewModel(application, pubkey) as T
            }
    }
}

/**
 * The pure half of the double-vouch gate (review round 6, P3): whether
 * [VouchViewModel.submit] is allowed to start at all -- a claim picked, and
 * no vouch already in flight for it. [dev.forgesworn.skative.ui.feed.canStartVouch]'s
 * shape, for the witness picker's own state.
 */
internal fun canStartVouch(state: WitnessPickerUiState): Boolean = state.selected != null && !state.busy

/**
 * Whether "I filmed this" is on offer for the claim the picker has open (§3).
 * [dev.forgesworn.skative.ui.feed.canConfirmFilmed]'s rule, for this screen's
 * own state: the claim names a filmer, and it is the person reading it.
 */
internal fun canConfirmFilmed(state: WitnessPickerUiState): Boolean {
    val filmer = state.selected?.filmerPubkey ?: return false
    val me = state.myPubkey ?: return false
    return filmer.equals(me, ignoreCase = true)
}
