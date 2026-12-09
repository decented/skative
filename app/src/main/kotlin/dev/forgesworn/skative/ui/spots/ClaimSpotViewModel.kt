package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.data.ClaimInstructions
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.OwnershipStatus
import dev.forgesworn.skative.protocol.SkativeVerifiers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ClaimSpotUiState(
    val loading: Boolean = true,
    val spotName: String = "",
    /** The file to host and the URL to host it at, when the spot has a website. */
    val instructions: ClaimInstructions? = null,
    /** Signing with My Signet, which is what §12 asks a business to claim with. */
    val usingSignet: Boolean = false,
    val pubkey: String = "",
    val verifying: Boolean = false,
    val verified: Boolean = false,
    val message: String? = null,
    /** Whether a real Skative verifier key has been pinned into this build. */
    val verifierConfigured: Boolean = SkativeVerifiers.isConfigured,
    val verifierContact: String = SkativeVerifiers.contact,
)

/**
 * Claiming a spot (decisions-v0.2 §12).
 *
 * Three things have to be true before the button does anything, and the screen
 * says which one is missing rather than failing at the end:
 *
 * - the rider is signing with My Signet, because a business identity should
 *   not live in one phone's keystore;
 * - the spot already has a website on record, because the domain is not the
 *   claimant's to choose -- that rule is the whole security of the method and
 *   it lives in `SpotsRepository.websiteBefore`;
 * - the file is actually at the URL, which is what Verify goes and looks for.
 *
 * A business with no website gets the verifier fallback instead, and is told
 * plainly that it is not wired up yet rather than shown a button that cannot
 * work.
 */
class ClaimSpotViewModel(application: Application, private val spotId: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val _state = MutableStateFlow(ClaimSpotUiState())
    val state: StateFlow<ClaimSpotUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    /** Re-read after a trip to the identity screen, which may have attached a Signet. */
    fun refresh() {
        viewModelScope.launch {
            val spot = container.spots.spot(spotId)
            val instructions = runCatching { container.spots.claimInstructions(spotId) }.getOrNull()
            val alreadyOwner = runCatching { container.spots.owners(spotId) }.getOrDefault(emptyList())
                .any { it.pubkey.equals(container.signers.activePubkey.value, ignoreCase = true) }
            _state.update {
                it.copy(
                    loading = false,
                    spotName = spot?.name.orEmpty(),
                    instructions = instructions,
                    usingSignet = container.signers.loggedIn,
                    pubkey = container.signers.activePubkey.value.orEmpty().lowercase(),
                    verified = alreadyOwner,
                )
            }
        }
    }

    fun verify() {
        if (_state.value.verifying) return
        _state.update { it.copy(verifying = true, message = null) }
        viewModelScope.launch {
            val result = runCatching { container.spots.claimOwnership(spotId) }
            _state.update { state ->
                result.fold(
                    onSuccess = { outcome ->
                        state.copy(
                            verifying = false,
                            verified = outcome.status == OwnershipStatus.VERIFIED,
                            message = outcome.reason,
                        )
                    },
                    onFailure = { failure ->
                        state.copy(
                            verifying = false,
                            message = failure.message ?: "That check could not be made. Try again on a better connection.",
                        )
                    },
                )
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        fun factory(application: Application, spotId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ClaimSpotViewModel(application, spotId) as T
            }
    }
}
