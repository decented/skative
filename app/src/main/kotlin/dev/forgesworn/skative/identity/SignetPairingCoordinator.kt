package dev.forgesworn.skative.identity

import dev.forgesworn.skative.diagnostics.LogScrub
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Nip46
import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.Nip46Exception
import dev.forgesworn.skative.protocol.Nip46Timeout
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.RemoteSigner
import dev.forgesworn.skative.protocol.hexEquals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a Signet pairing attempt has got to, independent of any screen. */
sealed interface PairingState {
    /** Nothing in progress. */
    data object Idle : PairingState

    /**
     * Waiting for a signer to answer. [uri] is null for the brief moment
     * between starting and the QR/link existing (a `bunker://` paste has no
     * URI of its own to show).
     *
     * [signInUrl] is set instead of [uri] by a Sign in with Signet: the link
     * to open My Signet with, once the answer is being listened for. It is
     * never shown as a QR -- it grants nothing, but it is single-use and
     * same-phone -- and is opened at most once per attempt (see
     * [SignetPairingCoordinator.claimSignInLaunch]).
     *
     * [relayProgress] is set while a sign-in is still moving through its
     * relays, before there is a link, so the screen can say which attempt
     * it is on rather than look frozen for the 40 s a bad run can take.
     */
    data class Waiting(
        val uri: String? = null,
        val signInUrl: String? = null,
        val relayProgress: RelayProgress? = null,
    ) : PairingState

    /** The signer answered and [SignerProvider.useSignet] has been called. */
    data object Connected : PairingState

    /**
     * [signIn] says the attempt was a Sign in with Signet, so Try again starts that again.
     * [relayAttempts] is every relay a sign-in tried, in order, when it
     * failed because none would carry it; empty for any other ending.
     */
    data class Failed(
        val reason: String,
        val signIn: Boolean = false,
        val relayAttempts: List<RelayAttempt> = emptyList(),
    ) : PairingState
}

/**
 * Drives one Signet pairing to completion on [scope] -- the app's own scope,
 * not a screen's. My Signet can say "connected" seconds after the rider has
 * already left the Identity screen (or backgrounded the app to switch to
 * it); a pairing that only finished if some `ViewModel` was still alive to
 * await it left the app stuck saying "connecting" forever even though the
 * signer had already answered.
 *
 * A new pairing, or [cancel], supersedes whatever this was doing before: the
 * previous job is cancelled and its connector closed first, so only one
 * pairing is ever waiting at a time.
 *
 * [generation] is the guard that makes that supersession actually stick.
 * `begin*`/[cancel] are called from the screen's (Main) thread, while an
 * attempt's own coroutine runs on [scope] (`Dispatchers.Default`), so
 * [job] and [connector] are shared mutable state between the two -- and
 * `Job.cancel()` alone is not enough: it cannot interrupt an attempt that is
 * already past its last suspension point and running the plain, non-suspending
 * call to [SignerProvider.useSignet]. Every place that would write [_state],
 * [_authUrl] or call `useSignet` therefore checks [generation] under [lock]
 * first, in the same synchronized block as the write/call itself -- so a
 * `cancel()` (or a new `begin*`) that gets the lock first is guaranteed to be
 * seen, and one that loses the race cannot half-apply.
 */
class SignetPairingCoordinator(
    private val scope: CoroutineScope,
    signers: SignerProvider,
    private val transportFactory: (String) -> RelayTransport,
    /** Wired to the app's own logger; see [SignetConnector]'s `onDrop`. */
    private val onDrop: (String) -> Unit = {},
    private val currentProvider: () -> SignerProvider = { signers },
    private val onPaired: ((RemoteSigner, String, String?, String?) -> Unit)? = null,
) {
    private val signers: SignerProvider get() = currentProvider()

    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private val _authUrl = MutableStateFlow<String?>(null)

    /** The URL a signer asked the user to visit before it will answer, if any. */
    val authUrl: StateFlow<String?> = _authUrl.asStateFlow()

    private val _reconnecting = MutableStateFlow(false)

    /**
     * Whether a [reconnect] is out asking My Signet right now. [state] stays
     * out of it on purpose (a background reconnect is not a pairing), but a
     * Reconnect the rider tapped has to show that it is doing something: it
     * used to send its request and change nothing on screen, which read as
     * a dead button whenever My Signet was not serving.
     */
    val reconnecting: StateFlow<Boolean> = _reconnecting.asStateFlow()

    /** Guards [generation], [job] and [connector] together -- see the class kdoc. */
    private val lock = Any()

    /**
     * Bumped by every [beginQrPairing], [beginSignIn], [connectBunker] and
     * [cancel], under [lock]. An attempt whose generation has since moved on
     * is stale and must not touch [_state], [_authUrl] or [signers] again,
     * however far it has already run.
     */
    private var generation = 0L
    private var connector: SignetConnector? = null
    private var job: Job? = null

    /** The generation whose sign-in link has been opened already. Guarded by [lock]. */
    private var launchedGeneration = -1L

    /** Shows a `nostrconnect://` QR and waits (on [scope]) for a signer to answer it. */
    fun beginQrPairing(relays: List<String>) = beginQrPairing { relays }

    /**
     * Same as [beginQrPairing], but [relaysProvider] resolves the relay list
     * itself -- a suspend function rather than a plain list, so that a caller
     * whose own relay lookup suspends (a DataStore read) can still have
     * [cancel] take effect against it. [supersede] below bumps [generation]
     * synchronously, on the caller's own thread, before [relaysProvider] is
     * even invoked -- so a Cancel tapped while that read is still in flight
     * is not lost the way it used to be when the read (and the call to this
     * method) happened entirely outside the coordinator.
     */
    fun beginQrPairing(relaysProvider: suspend () -> List<String>) {
        val myGen = supersede()
        _state.value = PairingState.Waiting()
        _authUrl.value = null
        val newJob = scope.launch {
            try {
                val relays = relaysProvider()
                val fresh = SignetConnector(scope, signers.transportSigner, transportFactory, onDrop)
                if (!adopt(myGen, fresh)) {
                    closeConnector(fresh)
                    return@launch
                }
                val started = runCatchingNonCancel { fresh.beginQrPairing(relays) }
                started.onFailure { failure ->
                    setStateIfCurrent(myGen, PairingState.Failed(failure.message ?: "could not start pairing"))
                    closeConnector(fresh)
                }
                started.onSuccess { uri ->
                    setStateIfCurrent(myGen, PairingState.Waiting(uri))
                    val paired = runCatchingNonCancel { proven(fresh.awaitQrPairing()) }
                    setAuthUrlIfCurrent(myGen, fresh)
                    paired.onSuccess { remote -> finishPairing(myGen, fresh, remote, uri) }
                    paired.onFailure { failure ->
                        setStateIfCurrent(myGen, PairingState.Failed(failure.message ?: "pairing failed"))
                        closeConnector(fresh)
                    }
                }
            } catch (cancellation: CancellationException) {
                // Never swallowed: this is what lets `job.cancel()` in
                // `supersede()` actually stop this coroutine at its next
                // suspension point, instead of resuming past it to overwrite
                // state a newer attempt (or an explicit cancel) already owns.
                throw cancellation
            }
        }
        registerJob(myGen, newJob)
    }

    /** Pairs with a `bunker://` URI the rider pasted, waiting (on [scope]) for it to answer. */
    fun connectBunker(uri: String) {
        val myGen = supersede()
        _state.value = PairingState.Waiting()
        _authUrl.value = null
        val newJob = scope.launch {
            try {
                val fresh = SignetConnector(scope, signers.transportSigner, transportFactory, onDrop)
                if (!adopt(myGen, fresh)) {
                    closeConnector(fresh)
                    return@launch
                }
                val outcome = runCatchingNonCancel { proven(fresh.connectBunker(uri)) }
                setAuthUrlIfCurrent(myGen, fresh)
                outcome.onSuccess { remote -> finishPairing(myGen, fresh, remote, uri) }
                outcome.onFailure { failure ->
                    setStateIfCurrent(myGen, PairingState.Failed(failure.message ?: "pairing failed"))
                    closeConnector(fresh)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            }
        }
        registerJob(myGen, newJob)
    }

    /**
     * Logs in with Sign in with Signet (plan 2026-10-02): one approval in My
     * Signet returns the persona's pubkey, proven by a signed challenge, its
     * name, and a `bunker://` URI to sign with.
     *
     * The attempt listens on one of [relaysProvider]'s relays (the same list
     * a QR pairing uses, resolved here for the same reason [beginQrPairing]
     * resolves it here), tried in [signInRelayOrder] until one opens and does
     * not refuse, *before* [PairingState.Waiting] carries the link: an answer
     * can beat the screen. Once the link is out the relay is fixed, since My
     * Signet has been told it. Then it waits up to
     * [Nip46Client.PAIRING_TIMEOUT_MS] for an answer that passes every check
     * in [judge]; the first one wins and the subscription closes.
     *
     * An approval is connected over the existing `bunker://` path at once --
     * the secret lives five minutes in My Signet -- and only becomes the
     * login if the bunker's `get_public_key` is the pubkey that signed the
     * challenge (signet-login makes the same check). It then finishes
     * through [finishPairing] exactly as a QR pairing does, so reconnects and
     * everything after behave the same. Supersede and cancel work as for
     * [beginQrPairing].
     */
    fun beginSignIn(relaysProvider: suspend () -> List<String>) {
        val myGen = supersede()
        _state.value = PairingState.Waiting()
        _authUrl.value = null
        val newJob = scope.launch {
            try {
                val candidates = signInRelayOrder(relaysProvider())
                if (candidates.isEmpty()) {
                    setStateIfCurrent(myGen, PairingState.Failed(SignInWithSignet.NO_RELAY, signIn = true))
                    return@launch
                }
                // Each relay in turn until one opens. Once the link has gone
                // out (below) My Signet has been told that relay, so from
                // there the attempt never moves to another.
                var openConnector: SignetConnector? = null
                var openRequest: SignInRequest? = null
                var openInbox: ReceiveChannel<NostrEvent>? = null
                var lastFailure = Nip46Client.NO_RELAY_REACHABLE
                val tried = mutableListOf<RelayAttempt>()
                for ((index, relay) in candidates.withIndex()) {
                    if (!isCurrent(myGen)) return@launch
                    setStateIfCurrent(
                        myGen,
                        PairingState.Waiting(relayProgress = RelayProgress(index + 1, candidates.size)),
                    )
                    signInLog("sign-in attempt ${index + 1} of ${candidates.size}: ${RelayPool.relayHost(relay)}")
                    val connector = SignetConnector(scope, signers.transportSigner, transportFactory, onDrop)
                    if (!adopt(myGen, connector)) {
                        closeConnector(connector)
                        return@launch
                    }
                    val attempt = SignInWithSignet.newRequest(relay)
                    val opened = runCatchingNonCancel { connector.openSignInInbox(relay, attempt.filter()) }
                    val channel = opened.getOrNull()
                    if (channel != null) {
                        openConnector = connector
                        openRequest = attempt
                        openInbox = channel
                        break
                    }
                    val failure = opened.exceptionOrNull()
                    lastFailure = failure?.message ?: Nip46Client.NO_RELAY_REACHABLE
                    val kind = failure?.let(::relayFailureKind) ?: RelayFailureKind.OTHER
                    tried += RelayAttempt(RelayPool.relayHost(relay), kind)
                    signInLog("sign-in relay ${RelayPool.relayHost(relay)} failed ($kind): $lastFailure")
                    if (index == candidates.lastIndex) {
                        // With several relays the last one's reason would
                        // contradict the list ("check your connection" over
                        // two relays that answered), so the headline is
                        // neutral and the list says what each one did.
                        val headline = if (tried.size > 1) SignInWithSignet.ALL_RELAYS_FAILED else lastFailure
                        failSignIn(myGen, connector, headline, tried)
                        return@launch
                    }
                    closeConnector(connector)
                }
                val fresh = openConnector ?: return@launch
                val request = openRequest ?: return@launch
                val inbox = openInbox ?: return@launch
                setStateIfCurrent(myGen, PairingState.Waiting(signInUrl = request.url()))
                val waited = runCatchingNonCancel {
                    withTimeoutOrNull(Nip46Client.PAIRING_TIMEOUT_MS) { firstAnswer(inbox, request) }
                }
                fresh.closeSignInInbox()
                // The inbox closes with a cause only when the relay refused
                // the subscription: end there, not as "did not answer".
                val verdict = waited.getOrElse { failure ->
                    failSignIn(myGen, fresh, failure.message ?: SignInWithSignet.RELAY_REFUSED)
                    return@launch
                }
                when (verdict) {
                    null -> failSignIn(myGen, fresh, SignInWithSignet.NO_ANSWER)
                    SignInVerdict.Declined -> failSignIn(myGen, fresh, SignInWithSignet.DECLINED)
                    is SignInVerdict.Approved -> connectSignIn(myGen, fresh, verdict)
                    // firstAnswer never returns a drop.
                    is SignInVerdict.Dropped -> failSignIn(myGen, fresh, SignInWithSignet.NO_ANSWER)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            }
        }
        registerJob(myGen, newJob)
    }

    /**
     * [remote], once it has signed a fresh challenge as the pubkey it named
     * (see [RemoteSigner.proveKey]). A QR or pasted `bunker://` pairing has
     * nothing else behind that pubkey but the signer's word, and the pubkey
     * picks whose scrapbook opens: without this, anyone could run a signer
     * that answers with a logged-out rider's key and browse their clips.
     * Sign in with Signet does not come through here: its approval already
     * carries a challenge signed by the persona.
     *
     * A signer that never answers keeps its timeout, so the rider is told My
     * Signet did not answer; a refusal or a bad signature ends the pairing
     * with [KEY_NOT_PROVEN].
     */
    private suspend fun proven(remote: RemoteSigner): RemoteSigner {
        try {
            remote.proveKey()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (timeout: Nip46Timeout) {
            throw timeout
        } catch (failure: Exception) {
            onDrop("signer failed the proof of key: ${failure.javaClass.simpleName}")
            throw Nip46Exception(KEY_NOT_PROVEN)
        }
        return remote
    }

    /**
     * The first answer on [inbox] that is an approval or a denial of
     * [request]. Everything else -- another session's answer, a forgery, a
     * stale replay -- is logged by reason and skipped. Null if the inbox
     * closes first.
     */
    private suspend fun firstAnswer(inbox: ReceiveChannel<NostrEvent>, request: SignInRequest): SignInVerdict? {
        for (wrap in inbox) {
            when (val verdict = request.judge(wrap, log = { onDrop("sign-in: $it") })) {
                is SignInVerdict.Dropped -> onDrop("sign-in answer dropped: ${verdict.reason}")
                else -> return verdict
            }
        }
        return null
    }

    /** Connects the approval's bunker and logs in, if it signs as the persona that approved. */
    private suspend fun connectSignIn(myGen: Long, fresh: SignetConnector, approved: SignInVerdict.Approved) {
        val bunkerUri = approved.bunkerUri
        if (bunkerUri == null) {
            failSignIn(myGen, fresh, SignInWithSignet.NO_BUNKER)
            return
        }
        val outcome = runCatchingNonCancel { fresh.connectBunker(bunkerUri) }
        setAuthUrlIfCurrent(myGen, fresh)
        outcome.onFailure { failure -> failSignIn(myGen, fresh, failure.message ?: "pairing failed") }
        outcome.onSuccess { remote ->
            if (!remote.pubkeyHex.hexEquals(approved.pubkey)) {
                // Never logged in: the challenge was signed by one profile
                // and the bunker signs as another.
                onDrop("sign-in bunker answered as a different profile")
                failSignIn(myGen, fresh, SignInWithSignet.WRONG_PROFILE)
                return
            }
            finishPairing(myGen, fresh, remote, bunkerUri, personaName = approved.displayName)
        }
    }

    private fun failSignIn(
        myGen: Long,
        fresh: SignetConnector,
        reason: String,
        relayAttempts: List<RelayAttempt> = emptyList(),
    ) {
        setStateIfCurrent(myGen, PairingState.Failed(reason, signIn = true, relayAttempts = relayAttempts))
        closeConnector(fresh)
    }

    /**
     * Whether the screen asking should open My Signet with [url] now. True
     * once per sign-in attempt, for the link that attempt is waiting on: a
     * screen composed again while the rider is still deciding (the Identity
     * screen re-entered, the login sheet re-shown) must not throw them back
     * into My Signet.
     */
    fun claimSignInLaunch(url: String): Boolean = synchronized(lock) {
        val waiting = _state.value as? PairingState.Waiting ?: return@synchronized false
        if (waiting.signInUrl != url || launchedGeneration == generation) return@synchronized false
        launchedGeneration = generation
        true
    }

    init {
        // A sign My Signet held for the rider until it ran out its wait, with
        // My Signet still quiet: nothing else would try the pairing again (the
        // send queue's poll only runs jobs, and none runs while My Signet is
        // unreachable), so one reconnect is asked for, by the path a resume
        // takes. Once per timeout: a reconnect that works lets the job ask
        // again, and that ask is what can time out next.
        signers.onHeldSignTimeout = { reconnect() }
    }

    /**
     * Brings the remembered pairing's session back, in the background, after
     * a restart (§45).
     *
     * The phone is already logged in -- the pairing is the login -- so this
     * only decides [SignerProvider.signetReachable]. It goes over the same
     * `connectBunker` path a pasted URI does, addressed to the remembered
     * endpoint on the pairing's own relays and without the one-time secret,
     * which was spent the first time. A failure is logged and leaves the
     * rider logged in with Signet unreachable; it never logs anybody out.
     *
     * Never writes [state]: this is not a pairing the rider started, and the
     * pairing screen must not start saying "waiting" on its own. A pairing
     * the rider does start supersedes it, like any other.
     */
    fun reconnect() {
        if (!signers.loggedIn || signers.signetReachable.value) return
        if (_state.value is PairingState.Waiting) return
        // Not while My Signet is holding a request for the rider: a new
        // session would orphan it, and the job would ask again under a new
        // id. Its sockets are woken instead, in case they died in the
        // background; the request runs to its answer or its own timeout.
        if (signers.signetHoldingRequest) {
            wake()
            return
        }
        val remembered = signers.signetConnection.value ?: return
        val uri = reconnectUri(remembered)
        if (uri == null) {
            onDrop("no endpoint or relay remembered to reconnect to")
            return
        }
        // Set under the same lock as the generation bump: a cancel() that
        // lands just after must see it and clear it, not be overwritten.
        val myGen = supersede(reconnecting = true)
        val newJob = scope.launch {
            try {
                val fresh = SignetConnector(scope, signers.transportSigner, transportFactory, onDrop)
                if (!adopt(myGen, fresh)) {
                    closeConnector(fresh)
                    return@launch
                }
                val outcome = runCatchingNonCancel { fresh.connectBunker(uri) }
                synchronized(lock) { if (generation == myGen) _reconnecting.value = false }
                outcome.onSuccess { remote -> finishReconnect(myGen, fresh, remote) }
                outcome.onFailure { failure ->
                    // Class name only: an SDK exception's message can quote
                    // the decrypted response.
                    onDrop("reconnect failed: ${failure.javaClass.simpleName}")
                    closeConnector(fresh)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            }
        }
        registerJob(myGen, newJob)
    }

    /** Attaches a reconnected session, unless superseded or answering as somebody else. */
    private fun finishReconnect(myGen: Long, connector: SignetConnector, remote: RemoteSigner) {
        val accepted = synchronized(lock) {
            generation == myGen && signers.attachSession(remote)
        }
        if (!accepted) {
            onDrop("reconnected session was superseded or signs as a different identity")
            closeConnector(connector)
        }
    }

    /**
     * The app came back to the front: the live session's relay sockets, if
     * any died in the background, are retried now rather than at the end of
     * their backoff.
     */
    fun wake() {
        synchronized(lock) { connector }?.wake()
    }

    /** Cancels whatever this is doing and goes back to idle. An explicit rider action. */
    fun cancel() {
        supersede()
        _state.value = PairingState.Idle
        _authUrl.value = null
    }

    /**
     * A new pairing, or an explicit cancel, supersedes the old one: bumps
     * [generation] and tears down the previous job/connector, all
     * synchronously and under [lock] -- so by the time this returns, no
     * later check of [generation] can see the old attempt as current, even
     * if its coroutine has not been scheduled to notice the cancellation yet.
     */
    private fun supersede(reconnecting: Boolean = false): Long {
        val (myGen, oldJob, oldConnector) = synchronized(lock) {
            generation += 1
            _reconnecting.value = reconnecting
            val snapshot = Triple(generation, job, connector)
            job = null
            connector = null
            snapshot
        }
        oldJob?.cancel()
        if (oldConnector != null) closeConnector(oldConnector)
        return myGen
    }

    /** Registers [newJob] as the running attempt for [myGen], unless it has already been superseded. */
    private fun registerJob(myGen: Long, newJob: Job) {
        val stale = synchronized(lock) {
            if (generation == myGen) {
                job = newJob
                false
            } else {
                true
            }
        }
        if (stale) newJob.cancel()
    }

    /** Records [fresh] as the connector this attempt owns, unless it has already been superseded. */
    private fun adopt(myGen: Long, fresh: SignetConnector): Boolean = synchronized(lock) {
        if (generation != myGen) return@synchronized false
        connector = fresh
        true
    }

    private fun isCurrent(myGen: Long): Boolean = synchronized(lock) { generation == myGen }

    private fun signInLog(message: String) {
        runCatching { android.util.Log.i("SignetPairing", LogScrub.scrub(message)) }
    }

    private fun setStateIfCurrent(myGen: Long, newState: PairingState) {
        synchronized(lock) {
            if (generation != myGen) return
            _state.value = newState
        }
    }

    private fun setAuthUrlIfCurrent(myGen: Long, connector: SignetConnector) {
        synchronized(lock) {
            if (generation != myGen) return
            _authUrl.value = connector.authUrl()
        }
    }

    /**
     * The signer answered: attaches it, unless this attempt has since been
     * superseded or cancelled. The generation check and the call to
     * [SignerProvider.useSignet] happen in the same synchronized block as
     * each other -- deliberately: `useSignet` is a plain, non-suspending
     * call, so once this block starts it cannot be interleaved with a
     * `cancel()`/new pairing's own [supersede], which takes the same [lock].
     * That is what closes the race where a superseded pairing that "just
     * returned" could flip [SignerProvider] to SIGNET after a Disconnect or
     * a new pairing had already moved on.
     */
    private fun finishPairing(
        myGen: Long,
        connector: SignetConnector,
        remote: RemoteSigner,
        bunkerUri: String,
        personaName: String? = null,
    ) {
        val accepted = synchronized(lock) {
            if (generation != myGen) return@synchronized false
            val endpoint = connector.endpointPubkey()
            try {
                if (onPaired != null) onPaired.invoke(remote, bunkerUri, endpoint, personaName)
                else signers.useSignet(remote, bunkerUri, endpoint, personaName)
            } catch (failure: Exception) {
                // Thrown on the app's own scope, this used to take the whole
                // app down (a pubkey the rider storage would not take). A
                // pairing that cannot be attached is a failed pairing.
                onDrop("pairing could not be attached: ${failure.javaClass.simpleName}")
                _state.value = PairingState.Failed(failure.message ?: "pairing failed")
                return@synchronized false
            }
            _state.value = PairingState.Connected
            true
        }
        // Not accepted: this pairing did complete at the protocol level, but
        // nothing will ever use its RemoteSigner now, so its relay clients
        // are just leaked sockets unless closed here.
        if (!accepted) closeConnector(connector)
    }

    private fun closeConnector(connector: SignetConnector) {
        scope.launch { runCatching { connector.close() } }
    }

    companion object {
        /** Why a QR or `bunker://` pairing ended when the signer could not prove its key; shown as is. */
        const val KEY_NOT_PROVEN: String =
            "The signer couldn't prove it holds that profile's key, so Skative didn't log in. Try pairing again."
    }
}

/**
 * The `bunker://` URI a remembered pairing reconnects over: its endpoint key,
 * on the relays it was paired on, with no secret. Null when either is missing
 * (a `nostrconnect://` pairing remembered by a build that never stored its
 * endpoint).
 */
internal fun reconnectUri(connection: SignetConnection): String? {
    val stored = connection.bunkerUri
    val relays = Nip46.parseBunkerUri(stored)?.relays
        ?: Nip46.parseNostrConnectUri(stored)?.relays
        ?: return null
    val endpoint = connection.endpointPubkey ?: return null
    if (relays.isEmpty()) return null
    return Nip46.BunkerUri(remoteSignerPubkey = endpoint, relays = relays, secret = null).toUri()
}

/**
 * Like [runCatching], but for suspending work: a plain `runCatching` around a
 * suspend call also catches [CancellationException], which stops a
 * cancelled coroutine from ever seeing the cancellation again -- the job
 * that raced a `cancel()`/supersede then resumes as if nothing had happened
 * and can go on to write state (or, worse, call `useSignet`) on behalf of an
 * attempt that no longer exists.
 */
private suspend inline fun <T> runCatchingNonCancel(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (failure: Exception) {
    Result.failure(failure)
}

/**
 * The relays a sign-in tries, in order: the app's defaults first, in their
 * own order (trotters, damus, nos.lol), then any other relay in the order
 * given. The stored relay list is sorted alphabetically, which put whatever
 * sorts first at the head -- reachable or not -- so the order is decided
 * here instead of by the list.
 *
 * Relays are compared, and returned, as [RelayPool.normaliseRelayUrl] makes
 * them, so a default written with a trailing slash or capitals is still a
 * default, and `wss://nos.lol/` and `wss://nos.lol` are one relay.
 */
internal fun signInRelayOrder(relays: List<String>): List<String> {
    val defaults = RelayPool.DEFAULT_RELAYS.map(RelayPool::normaliseRelayUrl)
    val (known, others) = relays.map(RelayPool::normaliseRelayUrl).distinct().partition { it in defaults }
    return known.sortedBy { defaults.indexOf(it) } + others
}
