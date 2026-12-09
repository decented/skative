package dev.forgesworn.skative.ui.feed

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.protocol.FilmerVouch
import dev.forgesworn.skative.protocol.VouchMethod
import dev.forgesworn.skative.social.FriendTrains
import dev.forgesworn.skative.social.displayNameFor
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.ClipFlag
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class RemoteClipUiState(
    val claim: RemoteClaim? = null,
    val authorName: String = "",
    val vouches: List<VouchEntity> = emptyList(),
    val voucherNames: Map<String, String> = emptyMap(),
    /** Whether this device has actually fetched the clip: what "watched the clip" turns on. */
    val hasClip: Boolean = false,
    val muted: Boolean = false,
    val vouchOpen: Boolean = false,
    /**
     * A vouch has been signed and queued but the dialog has not closed yet
     * (review round 6, P3): [RemoteClipViewModel.vouch] used to leave both
     * buttons live until `onSuccess`, so "I saw this in person" followed
     * fast enough by "I watched this — it counts" queued two kind 31000s
     * with different `method`s for the same claim, and §2 resolution 4 gives
     * no way to take either back.
     */
    val vouchBusy: Boolean = false,
    /**
     * This device's own key, so the sheet can tell whether the claim's
     * `filmer` tag is naming the person reading it (§3).
     *
     * Null until the signer is known, which reads as "not the filmer" -- the
     * safe way round: an option nobody can honestly tap is worse than one that
     * appears a frame late.
     */
    val myPubkey: String? = null,
    /** The report filter's verdict on this clip (Hide kept: a sheet shows the warning), or null until known. */
    val flag: ClipFlag? = null,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Someone else's clip, as the player's sheet reads it (§20b).
 *
 * The screen this used to drive is gone: a rider watches a friend's clip in the
 * player now, and this is what a tap on its overlay slides up. The fetch and
 * the decrypt moved with the video, to
 * [dev.forgesworn.skative.data.RemoteClipCache], which is where the download
 * rules belong; what is left here is everything a rider can *say* about
 * somebody else's clip -- vouch for it, mute the author, report it.
 */
class RemoteClipViewModel(application: Application, private val address: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val clips = RemoteClipCache(
        cacheDir = File(container.storage.cacheDir, RemoteClipCache.DIRECTORY),
        blossom = container.blossom,
    )

    private val _state = MutableStateFlow(RemoteClipUiState())
    val state: StateFlow<RemoteClipUiState> = _state.asStateFlow()

    /**
     * The REQ watching this claim for vouches, held so it can be closed.
     *
     * A stranger's claim opened from the Everyone feed opens one subscription
     * per relay. Dropped on the floor, they lasted the life of the process --
     * and so did the seen-event set behind each of them, which is the part
     * that grows. A rider scrolling the open feed opens a lot of claims.
     */
    @Volatile
    private var vouchSubscription: dev.forgesworn.skative.net.PoolSubscription? = null

    init {
        viewModelScope.launch {
            container.signers.activePubkey.collect { pubkey ->
                _state.update { it.copy(myPubkey = pubkey?.takeIf { key -> key.isNotBlank() }) }
            }
        }
        viewModelScope.launch {
            container.feed.observeClaim(address)
                .combine(container.friends.observeFriends()) { claim, friends -> claim to friends }
                .collect { (claim, friends) ->
                _state.update { it.copy(claim = claim, authorName = claim?.let { row -> displayNameFor(row.authorPubkey, friends) }.orEmpty()) }
                refreshHasClip(claim)
            }
        }
        viewModelScope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            container.feed.observeClaim(address)
                .flatMapLatest { claim ->
                    if (claim == null) {
                        flowOf(null)
                    } else {
                        val item = ReportItems.filterItem(claim)
                        container.reportFilter.verdictFor(item).map { ClipFlag(item.itemKey, it, item.contentWarningU18) }
                    }
                }
                .collect { flag -> _state.update { it.copy(flag = flag) } }
        }
        viewModelScope.launch {
            container.feed.observeVouches(address)
                .combine(container.friends.observeFriends()) { vouches, friends -> vouches to friends }
                .collect { (vouches, friends) ->
                val names = vouches.associate { it.voucherPubkey.lowercase() to displayNameFor(it.voucherPubkey, friends) }
                _state.update { it.copy(vouches = vouches, voucherNames = names) }
            }
        }
        // A claim opened from the Everyone feed is not on this device: nothing
        // has ever stored a stranger's 30580. Fetching it here rather than at
        // the tap keeps "View claim" one screen either way, and the fetch is a
        // no-op for the friends' claims that are already mirrored.
        viewModelScope.launch {
            // A friend's train is not on any relay to be fetched, and its feed
            // address is this device's own invention: naming it in a filter
            // would tell the relay whose run it is and which blob holds it.
            if (FriendTrains.idOf(address) != null) return@launch
            if (container.database.remoteClaimDao().byAddress(address) == null) {
                runCatching {
                    container.relayPool.awaitReady(READY_TIMEOUT_MS)
                    container.feed.fetchPublicClaim(address)
                    vouchSubscription = container.feed.watchClaim(address, container.appScope)
                }
            }
        }
    }

    /** Whether the clip is already on this device, so "watched the clip" is honest. */
    private fun refreshHasClip(claim: RemoteClaim?) {
        _state.update { it.copy(hasClip = claim != null && clips.cached(claim) != null) }
    }

    /**
     * Hides the author, everywhere (§14).
     *
     * On a friend's clip as much as a stranger's: the two old screens differed
     * on this for no reason anybody wrote down, and a rider who wants somebody
     * out of their feed should not have to work out which screen they are on.
     */
    fun mute() {
        val claim = _state.value.claim ?: return
        viewModelScope.launch {
            runCatching {
                container.mutes.mute(claim.authorPubkey)
                container.outbox.kick()
            }.onSuccess {
                _state.update { it.copy(muted = true, message = "Muted. They are out of your feeds.") }
            }.onFailure { failure -> _state.update { it.copy(error = failure.userMessage(getApplication<Application>(), R.string.mute_failed)) } }
        }
    }

    fun openVouch(open: Boolean) = _state.update { it.copy(vouchOpen = open) }

    /**
     * The filmer's own confirmation (§3): the same witnessed-in-person vouch
     * every other witness gives, with §15's `role` = `filmer` on it.
     *
     * Gated on [canConfirmFilmed] here as well as in the dialog, for the
     * reason the tier gate moved into `Publisher.vouch` in round 6: a rule
     * enforced only in a screen is a rule the next screen forgets, and this
     * one is a statement about somebody else's clip made under the rider's
     * own key.
     */
    fun confirmFilmed(clean: Boolean) {
        if (!canConfirmFilmed(_state.value)) return
        vouch(VouchMethod.WITNESSED_IN_PERSON, clean, FilmerVouch.FILMER)
    }

    fun vouch(method: VouchMethod, clean: Boolean, role: String? = null) {
        val current = _state.value
        // A second tap while the first vouch is still signing must do
        // nothing, not queue a second one (review round 6, P3). Checked
        // synchronously against [_state.value], not inside the launched
        // coroutine, so two calls made back to back -- before either
        // coroutine has had a chance to run -- cannot both pass the gate.
        if (!canStartVouch(current)) return
        val claim = current.claim ?: return
        _state.update { it.copy(vouchBusy = true) }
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
                        vouchOpen = false,
                        vouchBusy = false,
                        message = "Vouch queued. It goes out with your next signal.",
                    )
                }
            }.onFailure { failure ->
                _state.update { it.copy(vouchOpen = false, vouchBusy = false, error = failure.userMessage(getApplication<Application>(), R.string.vouch_failed)) }
            }
        }
    }

    fun say(message: String) = _state.update { it.copy(message = message) }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    override fun onCleared() {
        val subscription = vouchSubscription
        vouchSubscription = null
        // On the container's scope rather than this one: closing a REQ is a
        // network round trip, and `viewModelScope` is already cancelled by the
        // time this runs.
        if (subscription != null) {
            container.appScope.launch { runCatching { subscription.close() } }
        }
        super.onCleared()
    }

    companion object {
        private const val READY_TIMEOUT_MS = 5_000L

        fun factory(application: Application, address: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    RemoteClipViewModel(application, address) as T
            }
    }
}

/**
 * The pure half of the double-vouch gate (review round 6, P3): whether
 * [RemoteClipViewModel.vouch] is allowed to start at all -- a claim to vouch
 * for, and no vouch already in flight for it.
 */
internal fun canStartVouch(state: RemoteClipUiState): Boolean =
    state.claim != null && state.claim.isTrain.not() && state.claim.isPart.not() && !state.vouchBusy

/**
 * Whether "I filmed this" is on offer (§3): the claim names a filmer, and it
 * is the person reading it.
 *
 * Pure, for [canStartVouch]'s reason -- the rule is the whole of what matters
 * here, and it is one nobody but the named filmer may pass. Hex is compared
 * case-insensitively, as everywhere else in the protocol: the tag is a key
 * whose case its author chose.
 */
internal fun canConfirmFilmed(state: RemoteClipUiState): Boolean {
    val filmer = state.claim?.filmerPubkey ?: return false
    val me = state.myPubkey ?: return false
    return filmer.equals(me, ignoreCase = true)
}
