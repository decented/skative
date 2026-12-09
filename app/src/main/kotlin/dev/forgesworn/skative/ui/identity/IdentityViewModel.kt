package dev.forgesworn.skative.ui.identity

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.PairingState
import dev.forgesworn.skative.identity.SignInWithSignet
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.protocol.Nip46
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What the "I ride for…" flow has decided so far (decisions-v0.2 §17).
 *
 * Two quite different endings, and which one a rider gets is not a choice
 * they make: a brand whose listing has a **verified owner** can be asked
 * directly, gift-wrapped; a brand that has not claimed its listing has no key
 * to ask, so the only honest thing to offer is the line to paste into their
 * own `/.well-known/skative.json`.
 */
data class RideForUi(
    val brandId: String,
    val brandName: String,
    /** The brand's verified owner, when the listing has been claimed (§12). */
    val ownerPubkey: String? = null,
    val website: String? = null,
    /** The `sponsored` entry the brand would add to its own file. */
    val snippet: String = "",
    /** True once the request and the rider's own claim have been queued. */
    val sent: Boolean = false,
) {
    val canAsk: Boolean get() = ownerPubkey != null
}

data class IdentityUiState(
    /** Empty when logged out. */
    val npub: String = "",
    val pubkeyHex: String = "",
    /** Whether My Signet is answering right now, as opposed to merely remembered. */
    val signetReachable: Boolean = false,
    /** A request to My Signet went unanswered: most likely it is waiting for the rider to approve. */
    val signetAwaitingReply: Boolean = false,
    val displayName: String = "",
    val nip05: String = "",
    val savedName: String? = null,
    val profilePending: Boolean = false,
    /**
     * Why a published profile edit has not gone out yet, when it can say:
     * a relay it must hear from first, or the phone's clock.
     */
    val profileWaitReason: String? = null,
    /** The NIP-05 last saved or loaded, so [profileDirty] can tell a real edit from a fresh load. */
    val savedNip05: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /** The `nostrconnect://` URI to render while the pairing QR is up. */
    val pairingUri: String? = null,
    /** True while a pairing is under way but its URI has not arrived yet. */
    val pairingWaiting: Boolean = false,
    val pairingAuthUrl: String? = null,
    /**
     * True when the last pairing attempt ended because My Signet never
     * answered -- distinct from any other failure, so the screen can offer a
     * one-tap retry instead of a generic error.
     */
    val pairingTimedOut: Boolean = false,
    /** What the last failure offers to do next, if anything; see [pairingRetryFor]. */
    val pairingRetry: PairingRetry? = null,
    /**
     * The link a Sign in with Signet is waiting on, for the screen to open
     * My Signet with (once). Never rendered: no QR for this flow.
     */
    val pairingSignInUrl: String? = null,
    /** Which relay of how many a sign-in is on, until it has a link; null otherwise. */
    val pairingRelayProgress: dev.forgesworn.skative.identity.RelayProgress? = null,
    /** Every relay the failed sign-in tried, with why each failed; empty for any other failure. */
    val pairingRelayAttempts: List<dev.forgesworn.skative.identity.RelayAttempt> = emptyList(),
    /** The error text [pairingRelayAttempts] belongs to; see [failedRelayAttempts]. */
    val pairingRelayAttemptsError: String? = null,
    val bunkerUriDraft: String = "",
    /** §17's "I ride for…": open when the rider has tapped it. */
    val ridingForOpen: Boolean = false,
    val brandQuery: String = "",
    /** Every brand listing on the device, for the picker. */
    val brandListings: List<dev.forgesworn.skative.core.Spot> = emptyList(),
    /** The brand the rider has picked, and what can be done about it. */
    val ridingFor: RideForUi? = null,
) {
    /**
     * The relays to list under [error], only while [error] is the failure
     * they came with. Another error replacing it (a save that failed, say)
     * must not show a sign-in's relays under it.
     */
    val failedRelayAttempts: List<dev.forgesworn.skative.identity.RelayAttempt>
        get() = if (error != null && error == pairingRelayAttemptsError) pairingRelayAttempts else emptyList()

    /** What the picker offers: brands matching the query, capped. */
    val brandSuggestions: List<dev.forgesworn.skative.core.Spot>
        get() {
            val needle = brandQuery.trim()
            return brandListings
                .filter { needle.isEmpty() || it.name.contains(needle, ignoreCase = true) }
                .take(BRAND_SUGGESTIONS)
        }

    /** Logged in with My Signet (§45). There is no other way to be. */
    val connected: Boolean get() = pubkeyHex.isNotEmpty()

    /**
     * Whether Save/Publish have anything unsaved to act on (small
     * opportunities, review round 6): declared but never read, so both
     * buttons stayed enabled -- or, for Save, had no `enabled` at all -- with
     * nothing typed.
     */
    val profileDirty: Boolean
        get() = displayName.trim() != (savedName ?: "") || nip05.trim() != (savedNip05 ?: "")

    private companion object {
        /** As many rows as a picker should put on a screen that is mostly a QR code. */
        const val BRAND_SUGGESTIONS = 12
    }
}

/**
 * The identity screen's state: whether this phone is logged in with My Signet,
 * and as whom (§45).
 *
 * Logging in does **not** re-key anything already on disk. Claims signed
 * under an older build's local key keep their author -- silently rewriting a
 * scrapbook's authorship would invalidate every vouch anyone had already
 * given it.
 */
class IdentityViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val identity = container.identity
    private val signers = container.signers

    private val _state = MutableStateFlow(IdentityUiState())
    val state: StateFlow<IdentityUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            signers.activePubkey
                .flatMapLatest { pubkey ->
                    if (pubkey == null) flowOf(null)
                    else container.database.outboxDao().observeProfileWaitReason(pubkey.lowercase())
                }
                .collect { reason -> _state.update { it.copy(profileWaitReason = reason) } }
        }
        viewModelScope.launch {
            identity.pendingProfileChanges.collect { changes ->
                _state.update { it.copy(profilePending = changes.isNotEmpty()) }
            }
        }
        val profile = identity.profile.value
        _state.update {
            it.copy(
                displayName = profile.displayName.orEmpty(),
                savedName = profile.displayName,
                nip05 = profile.nip05.orEmpty(),
                savedNip05 = profile.nip05,
            )
        }
        viewModelScope.launch {
            combine(
                signers.activePubkey,
                signers.signetReachable,
                identity.profile,
                signers.signetAwaitingReply,
            ) { pubkey, reachable, profile, awaiting ->
                { ui: IdentityUiState -> ui.withLoginProfile(pubkey, reachable, profile, awaiting) }
            }.collect { apply -> _state.update(apply) }
        }
        // Mirrors the app-scoped pairing coordinator rather than owning the
        // wait itself: the coordinator keeps running (and, on success, keeps
        // the signer switch) after this view model is cleared, so re-opening
        // this screen just resumes watching whatever it is still doing --
        // waiting, connected, or failed -- instead of starting over.
        viewModelScope.launch {
            container.signetPairing.state.collect { pairing ->
                _state.update { it.withPairingState(pairing) }
            }
        }
        viewModelScope.launch {
            container.signetPairing.authUrl.collect { url -> _state.update { it.copy(pairingAuthUrl = url) } }
        }
        takePendingSignerLink()
    }

    /**
     * Takes a `bunker://` / `nostrconnect://` link tapped in another app.
     *
     * It goes into the paste field and no further. A link is an instruction
     * from outside this phone, and letting one connect a signer on arrival
     * would mean anything that can open a URL could re-point who signs for
     * this rider. Consumed exactly once, so coming back to this screen later
     * does not re-fill a field the rider cleared.
     */
    private fun takePendingSignerLink() {
        val uri = container.pendingSignerUri.getAndUpdate { null } ?: return
        _state.update {
            it.copy(
                bunkerUriDraft = uri,
                message = "A signer link arrived. Check it, then connect.",
            )
        }
    }

    fun onDisplayNameChanged(value: String) = _state.update { it.copy(displayName = value) }

    fun onNip05Changed(value: String) = _state.update { it.copy(nip05 = value) }

    fun onBunkerUriChanged(value: String) = _state.update { it.copy(bunkerUriDraft = value) }

    fun saveProfile() {
        val snapshot = _state.value
        val owner = signers.activePubkey.value
        if (snapshot.pubkeyHex != owner.orEmpty()) return
        val saved = runCatching { identity.saveProfileEdits(snapshot.displayName, snapshot.nip05, expectedOwner = owner) }
        if (saved.isFailure) {
            _state.update { it.copy(error = saved.exceptionOrNull()?.message, message = null) }
            return
        }
        _state.update {
            it.copy(
                savedName = identity.profile.value.displayName,
                savedNip05 = identity.profile.value.nip05,
                message = "Saved on this device.",
            )
        }
    }

    /**
     * Queues the kind 0 so other clients can render a name.
     *
     * Queued, not signed here: My Signet signs it, and when it isn't answering
     * the profile waits in the outbox and goes with everything else once it
     * does, rather than failing at the tap.
     */
    fun publishProfile() {
        // Refused before the save, so a logged-out Publish leaves the profile
        // as it was rather than saved here and never sent.
        if (!signers.loggedIn) {
            _state.update { it.copy(error = NotLoggedIn().message, message = null) }
            return
        }
        val owner = signers.requirePubkey()
        val draft = _state.value
        if (draft.pubkeyHex != owner) return
        val changes = kotlinx.serialization.json.JsonObject(identity.pendingProfileChanges.value +
            dev.forgesworn.skative.identity.editedProfileFields(draft.savedName, draft.savedNip05, draft.displayName, draft.nip05))
        if (changes.isEmpty()) return
        saveProfile()
        _state.update { it.copy(busy = true, error = null, message = null) }
        viewModelScope.launch {
            val outcome = runCatching {
                container.publisher.publishProfile(changes.toString(), expectedOwner = owner)
                identity.profileEditsQueued(owner, changes)
                container.outbox.kick()
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = outcome.getOrNull()?.let {
                        if (signers.signetReachable.value) {
                            "Publishing your profile."
                        } else {
                            "Your profile will go out when My Signet answers."
                        }
                    },
                    error = outcome.exceptionOrNull()?.message,
                )
            }
        }
    }

    /**
     * Shows a `nostrconnect://` QR and waits for a signer to answer it.
     *
     * The wait itself runs on [dev.forgesworn.skative.data.AppContainer.signetPairing],
     * not here: this only starts it and then mirrors its state (see the
     * collector in `init`), so a signer that answers after the rider has
     * left this screen still gets attached.
     *
     * The relay list is resolved by the coordinator itself, from a lambda,
     * rather than read here first and handed over: reading it is itself a
     * suspend call (DataStore), and resolving it here -- then calling
     * `beginQrPairing` only once that finished -- used to give Cancel
     * nothing to cancel yet if the rider tapped it while that read was still
     * in flight, so the pairing started anyway right after. Handing the read
     * to the coordinator means it reserves its attempt (and so becomes
     * cancellable) synchronously, before the read even begins.
     */
    fun beginSignetPairing() {
        _state.update { it.copy(busy = true, error = null, message = null) }
        container.signetPairing.beginQrPairing {
            runCatching { container.networkSettings.relays.first() }.getOrDefault(RelayPool.DEFAULT_RELAYS)
        }
    }

    /**
     * Sign in with Signet: the primary login. One approval in My Signet
     * returns the persona, its name and a bunker to sign with. Runs on the
     * same app-scoped coordinator as [beginSignetPairing], with the relay
     * list resolved there for the same reason.
     */
    fun beginSignIn() {
        _state.update { it.copy(busy = true, error = null, message = null) }
        container.signetPairing.beginSignIn {
            runCatching { container.networkSettings.relays.first() }.getOrDefault(RelayPool.DEFAULT_RELAYS)
        }
    }

    /** Whether the screen should open My Signet with this sign-in link now; true once per attempt. */
    fun claimSignInLaunch(url: String): Boolean = container.signetPairing.claimSignInLaunch(url)

    /** Does what a failure's [PairingRetry] offers. */
    fun retryPairing(retry: PairingRetry) = when (retry) {
        PairingRetry.SIGN_IN -> beginSignIn()
        PairingRetry.QR_AGAIN, PairingRetry.QR_INSTEAD -> beginSignetPairing()
    }

    /** Whether a reconnect is out asking My Signet, so Reconnect can show it is working. */
    val signetReconnecting: kotlinx.coroutines.flow.StateFlow<Boolean> = container.signetPairing.reconnecting

    /** Tries the remembered pairing again, now: the rider asked. */
    fun reconnectSignet() {
        container.signetReconnect.nudge(force = true)
    }

    /** An explicit cancel: supersedes whatever the coordinator is doing. */
    fun cancelPairing() {
        container.signetPairing.cancel()
    }

    /** Pairs with a `bunker://` URI the rider pasted. */
    fun connectBunker() {
        val uri = _state.value.bunkerUriDraft.trim()
        if (uri.isEmpty()) return
        _state.update { it.copy(busy = true, error = null, message = null, bunkerUriDraft = "") }
        container.signetPairing.connectBunker(uri)
    }

    /** Logs out: forgets the pairing. Everything on the phone stays. */
    fun disconnect() {
        container.signetPairing.cancel()
        SkativeContainer.logOut(container)
        _state.update { it.copy(message = "Logged out. Your clips stay on this phone.") }
    }

    // ---- "I ride for…" (decisions-v0.2 §17) -----------------------------

    /**
     * Opens the brand picker.
     *
     * The listings are read from the directory rather than the network: a
     * brand a rider wants to name is one they can see, and a picker that had
     * to wait for a relay would be a picker nobody could use on a train.
     */
    fun openRidingFor() {
        _state.update { it.copy(ridingForOpen = true, ridingFor = null, brandQuery = "") }
        viewModelScope.launch {
            runCatching { container.spots.observeBrands().first() }
                .getOrDefault(emptyList())
                .let { brands -> _state.update { it.copy(brandListings = brands) } }
        }
    }

    fun onBrandQuery(value: String) = _state.update { it.copy(brandQuery = value) }

    fun closeRidingFor() = _state.update { it.copy(ridingForOpen = false, ridingFor = null, brandQuery = "") }

    /**
     * Picks a brand, and works out which of §17's two endings applies.
     *
     * Nothing is published by picking. The rider is shown exactly what will
     * go out -- a private request to the brand, or a line for the brand to
     * paste on its own site -- and either way a public "I ride for" of their
     * own, which is a statement about them that they should have to press a
     * button for.
     */
    fun pickBrand(brandId: String) {
        viewModelScope.launch {
            val brand = runCatching { container.spots.spot(brandId) }.getOrNull()
            val owner = runCatching { container.spots.owners(brandId) }.getOrDefault(emptyList())
                .firstOrNull()?.pubkey
            val me = container.signers.activePubkey.value.orEmpty().lowercase()
            _state.update {
                it.copy(
                    ridingFor = RideForUi(
                        brandId = brandId,
                        brandName = brand?.name ?: brandId,
                        ownerPubkey = owner,
                        website = brand?.website,
                        snippet = dev.forgesworn.skative.data.Sponsorships.wellKnownSnippet(me),
                    ),
                )
            }
        }
    }

    /**
     * Sends the ask, and publishes the rider's own side of it.
     *
     * Two events with quite different standing, and the copy on the screen
     * says so. The 30586 is gift-wrapped to the brand's owner and is the only
     * one that can lead to anything appearing on a profile. The 31000
     * self-claim is public and is published so *other* clients can look for
     * the matching proof -- Skative will not show it, on this phone or on
     * anybody else's, until the brand has said the same thing.
     *
     * A brand with no verified owner gets only the self-claim: there is no key
     * to wrap a request to.
     */
    fun sendRidingFor(note: String = "") {
        val target = _state.value.ridingFor ?: return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = runCatching {
                target.ownerPubkey?.let { owner ->
                    container.publisher.requestSponsorship(
                        requestId = java.util.UUID.randomUUID().toString(),
                        brandId = target.brandId,
                        brandOwnerPubkey = owner,
                        note = note,
                    )
                }
                container.publisher.publishRidesFor(target.brandId, note)
                container.outbox.kick()
            }
            _state.update {
                it.copy(
                    busy = false,
                    ridingFor = target.copy(sent = outcome.isSuccess),
                    message = when {
                        outcome.isFailure ->
                            outcome.exceptionOrNull()?.message ?: "That could not be queued."
                        target.canAsk ->
                            "Asked ${target.brandName}. Nothing shows on your profile until they say so."
                        else ->
                            "Your own claim is queued. Nothing shows on your profile until " +
                                "${target.brandName} says the same thing."
                    },
                )
            }
        }
    }

    fun dismissMessage() = _state.update { it.withMessageDismissed() }

    override fun onCleared() {
        // Deliberately does NOT cancel or close the pairing: it lives on
        // `container.signetPairing`, an app-scoped coordinator, precisely so
        // that a signer answering after this screen is gone still gets
        // attached (SignerProvider.useSignet). Only `cancelPairing()` -- an
        // explicit rider action -- or a new pairing supersedes it.
        super.onCleared()
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = IdentityViewModel(application) as T
        }
    }
}

/**
 * What the Identity screen shows for the app-scoped coordinator's [pairing]
 * state. Pulled out of the view model so the transitions can be tested.
 *
 * [IdentityUiState.pairingRetry] and [IdentityUiState.pairingTimedOut]
 * belong to the failure on screen: every state that is not that failure
 * clears them, or an unrelated message shown later would still carry the
 * old "Try again" and tapping it would start a login nobody asked for.
 */
internal fun IdentityUiState.withPairingState(pairing: PairingState): IdentityUiState =
    when (pairing) {
        is PairingState.Idle -> copy(
            pairingUri = null,
            pairingSignInUrl = null,
            pairingRelayProgress = null,
            pairingRelayAttempts = emptyList(),
            pairingWaiting = false,
            busy = false,
            pairingTimedOut = false,
            pairingRetry = null,
        )
        is PairingState.Waiting -> copy(
            pairingUri = pairing.uri,
            pairingSignInUrl = pairing.signInUrl,
            pairingRelayProgress = pairing.relayProgress,
            pairingRelayAttempts = emptyList(),
            pairingWaiting = true,
            busy = false,
            pairingTimedOut = false,
            pairingRetry = null,
            // A previous attempt's error must not still be showing
            // under this attempt's fresh QR: a re-pair used to
            // leave a stale "didn't answer" message on screen
            // right next to a brand new, unanswered code.
            error = null,
        )
        is PairingState.Connected -> copy(
            pairingUri = null,
            pairingSignInUrl = null,
            pairingRelayProgress = null,
            pairingRelayAttempts = emptyList(),
            pairingWaiting = false,
            busy = false,
            pairingTimedOut = false,
            pairingRetry = null,
            message = "Logged in with My Signet.",
        )
        is PairingState.Failed -> {
            val timedOut = pairing.reason.contains("did not answer", ignoreCase = true) ||
                pairing.reason.contains("no signer answered", ignoreCase = true)
            // Every relay failed to connect, or nothing could even
            // be sent -- a network problem on this end, not My
            // Signet failing to answer, so it gets its own copy
            // and its own retry rather than "didn't answer".
            val unreachable = pairing.reason.contains("could not reach any relay", ignoreCase = true) ||
                pairing.reason.contains("could not send the request", ignoreCase = true)
            copy(
                pairingUri = null,
                pairingSignInUrl = null,
                pairingRelayProgress = null,
                pairingRelayAttempts = pairing.relayAttempts,
                pairingRelayAttemptsError = pairingFailureCopy(pairing.reason),
                pairingWaiting = false,
                busy = false,
                pairingTimedOut = timedOut || unreachable,
                pairingRetry = pairingRetryFor(pairing),
                error = pairingFailureCopy(pairing.reason),
            )
        }
    }

/**
 * The retry belongs to the failure message it was offered with, so it goes
 * when that message does: otherwise a decline, then Cancel, then any other
 * snackbar would show "Try again" and tapping it would start a sign-in.
 */
internal fun IdentityUiState.withMessageDismissed(): IdentityUiState =
    copy(message = null, error = null, pairingTimedOut = false, pairingRetry = null, pairingRelayAttempts = emptyList())

/** An owner change discards stale drafts; same-owner profile refreshes preserve an explicit unsaved edit. */
internal fun IdentityUiState.withLoginProfile(
    pubkey: String?,
    reachable: Boolean,
    profile: dev.forgesworn.skative.identity.Profile,
    awaitingReply: Boolean = false,
): IdentityUiState {
    val reset = pubkeyHex != pubkey.orEmpty() || !profileDirty
    return copy(
        npub = pubkey?.let(Nip19::encodeNpub).orEmpty(),
        pubkeyHex = pubkey.orEmpty(),
        signetReachable = reachable,
        signetAwaitingReply = awaitingReply,
        displayName = if (reset) profile.displayName.orEmpty() else displayName,
        nip05 = if (reset) profile.nip05.orEmpty() else nip05,
        savedName = if (reset) profile.displayName else savedName,
        savedNip05 = if (reset) profile.nip05 else savedNip05,
    )
}

/** What the Identity screen says about My Signet, and which buttons go with it. */
internal enum class SignetLine { SIGNING, WAITING_FOR_APPROVAL, NOT_ANSWERING }

/**
 * A request sent and unanswered means My Signet is holding it for the rider's
 * Approve; only no connection at all (or a reconnect still asking) is "not
 * answering".
 */
internal fun signetLine(reachable: Boolean, awaitingReply: Boolean, reconnecting: Boolean): SignetLine = when {
    reachable -> SignetLine.SIGNING
    awaitingReply && !reconnecting -> SignetLine.WAITING_FOR_APPROVAL
    else -> SignetLine.NOT_ANSWERING
}

/**
 * The extra line under "isn't answering". My Signet stays silent, rather than
 * saying so, when asked to sign for an identity it no longer holds, so a
 * Reconnect that can never work looks the same as one that is only slow.
 */
internal fun signetLineHint(line: SignetLine): String? =
    if (line == SignetLine.NOT_ANSWERING) "If you removed this identity from My Signet, log out and log in again." else null

/** The one-tap next step a failed login offers, and what its button says. */
enum class PairingRetry(val label: String) {
    /** Start Sign in with Signet again. */
    SIGN_IN("Try again"),

    /** Show a fresh pairing QR, after a QR pairing failed. */
    QR_AGAIN("Try again"),

    /** Pair with a QR code, because Sign in with Signet cannot work for this profile. */
    QR_INSTEAD("Pair with a QR code"),
}

/**
 * What a failed login offers next, if anything. A Sign in with Signet that
 * was declined, went unanswered, hit the network or came back as another
 * profile can simply be tried again; one whose profile has no bunker cannot,
 * so it offers the QR pairing instead. A QR pairing keeps its existing
 * retry: on a timeout or a network failure only.
 */
internal fun pairingRetryFor(failed: PairingState.Failed): PairingRetry? {
    val reason = failed.reason
    if (reason == SignInWithSignet.NO_BUNKER) return PairingRetry.QR_INSTEAD
    val unanswered = reason.contains("did not answer", ignoreCase = true) ||
        reason.contains("no signer answered", ignoreCase = true)
    val unreachable = reason.contains("could not reach any relay", ignoreCase = true) ||
        reason.contains("could not send the request", ignoreCase = true)
    return when {
        failed.signIn && (
            unanswered || unreachable ||
                reason == SignInWithSignet.DECLINED || reason == SignInWithSignet.WRONG_PROFILE ||
                reason == SignInWithSignet.RELAY_REFUSED || reason == SignInWithSignet.ALL_RELAYS_FAILED
            ) -> PairingRetry.SIGN_IN
        !failed.signIn && (unanswered || unreachable) -> PairingRetry.QR_AGAIN
        else -> null
    }
}

/**
 * What a failed pairing says to the rider, by which step it stopped at.
 *
 * A QR pairing is two exchanges: My Signet's `connect` answer, then Skative
 * asking which identity it signs as (`get_public_key`). Both used to read
 * "didn't answer", so a field report could not say which one stalled -- and
 * the second can fail after My Signet has already said "connected".
 */
internal fun pairingFailureCopy(reason: String): String = when {
    // Sign in with Signet's own endings, matched exactly and first: the
    // no-answer reason also contains "did not answer", and its copy would
    // tell the rider to check a connection the sign-in never had.
    reason == SignInWithSignet.DECLINED -> "You declined in My Signet."
    reason == SignInWithSignet.NO_BUNKER ->
        "This profile can't sign for Skative from My Signet yet. Ask your guardian, or pair with a QR code instead."
    reason == SignInWithSignet.WRONG_PROFILE ->
        "My Signet answered as a different profile, so you're not logged in. Try again."
    reason == SignInWithSignet.NO_ANSWER -> "My Signet didn't answer. Approve the sign-in there, then try again."
    reason == SignInWithSignet.RELAY_REFUSED ->
        "The relay wouldn't pass on My Signet's answer. Try again, or pair with a QR code instead."
    reason == SignInWithSignet.ALL_RELAYS_FAILED ->
        "No relay would carry the sign-in. Try again, or pair with a QR code instead."
    // Every relay failed to connect, or nothing could even be sent -- a
    // network problem on this end, not My Signet failing to answer.
    reason.contains("could not reach any relay", ignoreCase = true) ||
        reason.contains("could not send the request", ignoreCase = true) ->
        "Couldn't reach the network to talk to My Signet. Check your connection and try again."
    reason.contains("'${Nip46.METHOD_GET_PUBLIC_KEY}'") ->
        "My Signet connected, but didn't answer when Skative asked which profile to use. Try again."
    reason.contains("no signer answered", ignoreCase = true) ->
        "Skative never heard My Signet's connection come through. Check it says connected, then try again."
    reason.contains("did not answer", ignoreCase = true) ->
        "My Signet didn't answer. Check it says connected, then try again."
    else -> reason
}
