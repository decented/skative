package dev.forgesworn.skative.ui.vouch

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.ClaimQrPayload
import dev.forgesworn.skative.protocol.VouchMethod
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WitnessClaimUiState(
    val payload: ClaimQrPayload? = null,
    /** The name the rider already knows the claimant by, if they are a friend. */
    val claimantName: String? = null,
    val busy: Boolean = false,
    val done: Boolean = false,
    val message: String? = null,
    val error: String? = null,
) {
    val title: String get() = payload?.label ?: "their trick"

    /** Whose word this would be about. Their own name is only a hint. */
    val who: String get() = claimantName ?: payload?.name ?: "this rider"
}

/**
 * Vouching for something seen in person, off a scanned claim code.
 *
 * The claim may never have been published -- that is the case this exists for
 * (decisions v0.2 section 2, resolution 3). So there is nothing to look up:
 * everything the vouch needs is in the code, and the vouch is delivered
 * gift-wrapped to the claimant, because a vouch is never more visible than the
 * claim it references (section 4) and a Private claim is not visible at all.
 *
 * Only "I saw this in person" is offered. There is no clip here to watch.
 */
class WitnessClaimViewModel(application: Application, encodedPayload: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(WitnessClaimUiState())
    val state: StateFlow<WitnessClaimUiState> = _state.asStateFlow()

    init {
        val payload = ClaimQrPayload.parse(encodedPayload)
        val claimant = payload?.claimantPubkey
        if (payload == null || claimant == null) {
            _state.update { it.copy(error = "That isn't a Skative claim code.") }
        } else if (claimant.equals(container.signers.activePubkey.value, ignoreCase = true)) {
            _state.update { it.copy(error = "That is your own claim. Someone else has to witness it.") }
        } else {
            _state.update { it.copy(payload = payload) }
            viewModelScope.launch {
                val friend = container.friends.friend(claimant)
                _state.update { it.copy(claimantName = friend?.displayName) }
            }
        }
    }

    fun submit(clean: Boolean) {
        val payload = _state.value.payload ?: return
        // The state only ever holds a payload whose address parsed, so this is
        // belt and braces -- but a vouch credited to nobody is not a vouch.
        val claimant = payload.claimantPubkey ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                container.publisher.vouch(
                    claimAddress = payload.claimAddress,
                    claimantPubkey = claimant,
                    claimContentHash = payload.contentHash,
                    method = VouchMethod.WITNESSED_IN_PERSON,
                    clean = clean,
                    // Always wrapped, and [PublishGate.wrapVouch] is what says
                    // so now: the claim behind an in-person code is one this
                    // device has no row for at all, and it may be Private -- a
                    // public vouch would announce a clip its owner has never
                    // shared with anyone.
                )
                container.outbox.kick()
            }.onSuccess {
                _state.update {
                    it.copy(busy = false, done = true, message = "Vouched. It goes out with your next signal.")
                }
            }.onFailure { failure ->
                _state.update { it.copy(busy = false, error = failure.userMessage(getApplication<Application>(), R.string.vouch_failed)) }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        fun factory(application: Application, encodedPayload: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    WitnessClaimViewModel(application, encodedPayload) as T
            }
    }
}
