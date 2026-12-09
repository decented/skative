package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.Nip46Refused
import dev.forgesworn.skative.protocol.Nip46Timeout
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.RemoteSigner
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** Whether this phone is logged in, and as whom (decisions v0.2 §45). */
sealed interface LoginState {
    /** No identity on the phone. The app is the read-only directory. */
    data object LoggedOut : LoginState

    /** Logged in with My Signet as [pubkey], remembered across restarts. */
    data class LoggedIn(val pubkey: String) : LoginState
}

/** Something needed an identity and the phone is logged out. */
class NotLoggedIn : IllegalStateException("Log in with My Signet first.")

/**
 * Logged in, but no live session to My Signet to sign with right now.
 *
 * Not a reason to log anybody out: the pairing is remembered, and the session
 * comes back when My Signet answers again.
 */
class SignetNotConnected : IllegalStateException("My Signet isn't answering right now.")

/**
 * Who the app is logged in as, and what signs for them right now.
 *
 * Two facts, kept apart on purpose. [login] is the remembered pairing: it is
 * set by a completed Signet pairing, survives restarts, and only a log out
 * clears it. [signetReachable] is whether the NIP-46 session is live *right
 * now*; My Signet being quiet makes it false and never logs anybody out.
 *
 * There is no key on the phone to fall back to (§45). Anything that needs to
 * sign asks for [requireSigner] and gets [NotLoggedIn] or [SignetNotConnected]
 * when it can't.
 */
class SignerProvider(
    private val identity: IdentityStore,
    /**
     * How long a request can go unanswered before My Signet reads as not
     * answering ([signetReachable] false, [signetAwaitingReply] true). The
     * request itself is not given up then: a sign My Signet is holding for
     * the rider is waited on for [Nip46Client.APPROVAL_TIMEOUT_MS].
     */
    private val answerWithinMillis: Long = Nip46Client.DEFAULT_REQUEST_TIMEOUT_MS,
) {

    private val _login = MutableStateFlow(stateFor(identity.loggedInPubkey()))

    /** Logged out, or logged in as a Signet pubkey. */
    val login: StateFlow<LoginState> = _login.asStateFlow()

    private val _activePubkey = MutableStateFlow(identity.loggedInPubkey())

    /**
     * The pubkey everything is published as, or null when logged out.
     *
     * Kept as its own state rather than mapped off [login], so that a caller
     * reading it in the same breath as a `useSignet` sees the new identity --
     * a `stateIn` would still be carrying the old one for a scheduling tick.
     */
    val activePubkey: StateFlow<String?> = _activePubkey.asStateFlow()

    /** Distinguishes two sign-ins with the same keys. Reattaching a live session keeps this value. */
    private val loginGeneration = MutableStateFlow(0L)
    internal val signInGeneration = loginGeneration.asStateFlow()

    /** Whether the phone is logged in, whatever Signet is doing right now. */
    val loggedIn: Boolean get() = _activePubkey.value != null

    private val _signer = MutableStateFlow<Signer?>(null)

    /**
     * The live session's signer, or null when there is none: logged out, or
     * logged in with the session not (yet) back. Prefer [requireSigner], which
     * says which of the two it was.
     */
    val signer: StateFlow<Signer?> = _signer.asStateFlow()

    private val _signetReachable = MutableStateFlow(false)

    /**
     * True while a NIP-46 session to My Signet is attached and answering.
     *
     * False at boot until the remembered pairing reconnects
     * ([SignetPairingCoordinator.reconnect]), and after a log out. Nip46Client
     * only leaves `Connected` when its session is stopped, which never happens
     * to an attached one, so the session's own answers move it too: a request
     * My Signet leaves unanswered ([Nip46Timeout]) makes it false, and the
     * next one it answers -- or a reconnect -- makes it true again. Without
     * that, a Signet that went quiet mid-run read as reachable, and the send
     * queue ran every job it held into the same thirty-second timeout.
     */
    val signetReachable: StateFlow<Boolean> = _signetReachable.asStateFlow()

    private val _signetAwaitingReply = MutableStateFlow(false)

    /**
     * True when the last request sent to My Signet went unanswered (so
     * [signetReachable] is false) on a session that has not been replaced
     * since. My Signet holds a request until the rider taps Approve, so this
     * is the usual sign of a rider who has not approved yet, not of a dead
     * connection: the Identity screen says "waiting for you" instead of "isn't
     * answering". False at boot, after a reconnect, after any answer, and
     * after a log out -- a session that never got as far as sending anything
     * is simply not answering.
     */
    val signetAwaitingReply: StateFlow<Boolean> = _signetAwaitingReply.asStateFlow()

    /** The pubkey everything is published as. Throws [NotLoggedIn] when logged out. */
    fun requirePubkey(): String = _activePubkey.value ?: throw NotLoggedIn()

    /**
     * The signer to hand to `sign`, `nip44Encrypt`, [dev.forgesworn.skative.protocol.Nip59].
     *
     * Throws [NotLoggedIn] when logged out, and [SignetNotConnected] when
     * logged in without a live session.
     */
    fun requireSigner(): Signer {
        if (_activePubkey.value == null) throw NotLoggedIn()
        return _signer.value ?: throw SignetNotConnected()
    }

    /**
     * The NIP-46 transport key this device pairs with, and reads a guardian's
     * status record with (§14). Stable across launches --
     * [IdentityStore.transportSigner] says why, and what it costs.
     */
    val transportSigner: dev.forgesworn.skative.protocol.LocalSigner get() = identity.transportSigner()

    /** The pubkey My Signet addresses this device's `signet:dependant-status` to. */
    val transportPubkey: String get() = transportSigner.pubkeyHex

    /**
     * Logs in: attaches a live NIP-46 session and remembers the pairing for
     * next launch.
     *
     * [endpointPubkey] is the bunker's own transport key, which is what pins
     * the author of a guardian's `signet:dependant-status` (§14). Optional
     * because a pairing that never learned it is still a working pairing.
     *
     * [personaName] is the persona's name from a Sign in with Signet answer,
     * kept with the pairing for the skate-handle step; null for a QR pairing.
     */
    fun useSignet(remote: Signer, bunkerUri: String, endpointPubkey: String? = null, personaName: String? = null) {
        identity.rememberSignet(bunkerUri, remote.pubkeyHex, endpointPubkey, personaName)
        _signer.value = SessionSigner(remote)
        _signetReachable.value = isConnected(remote)
        _signetAwaitingReply.value = false
        _activePubkey.value = remote.pubkeyHex
        _login.value = LoginState.LoggedIn(remote.pubkeyHex)
        loginGeneration.value++
    }

    /**
     * Re-attaches a session to the remembered pairing, after a restart.
     *
     * Refused (false) when the phone is not logged in as [remote]'s pubkey: a
     * signer that answers as somebody else is not this login coming back, and
     * switching identity is a pairing the rider starts, never a background
     * reconnect.
     */
    fun attachSession(remote: Signer): Boolean {
        val pubkey = _activePubkey.value ?: return false
        if (!pubkey.equals(remote.pubkeyHex, ignoreCase = true)) return false
        _signer.value = SessionSigner(remote)
        _signetReachable.value = isConnected(remote)
        _signetAwaitingReply.value = false
        return true
    }

    /**
     * Whether the attached session has a `sign_event` out that has not been
     * answered, counted from the moment it is asked: My Signet may be holding
     * it for the rider, and nothing here can tell that from a slow answer.
     *
     * A reconnect must leave such a session alone. It replaces the session,
     * and with it the only thing listening for that request's answer; the
     * job then asks again under a new id, which is one more approval on My
     * Signet's screen and an approval of the old one that lands nowhere
     * (2026-10-03: six kind 0 approvals for one profile, the banner coming
     * and going with every reconnect).
     *
     * Counted from the start, not from the [answerWithinMillis] mark: the
     * session can read as not reachable well before a sign has been out that
     * long, when another call on it (a feed decrypt) times out first, and a
     * resume then would replace a session whose sign is only ten seconds in.
     */
    val signetHoldingRequest: Boolean
        get() = (_signer.value as? SessionSigner)?.let { it.signsInFlight.get() > 0 } ?: false

    /** Signs out across every session, attached or not; zero when nothing is waiting on My Signet. */
    internal val signsInFlightTotal: Int get() = signsInFlightAll.get()
    private val signsInFlightAll = AtomicInteger(0)

    /**
     * Called once when a sign that had gone past [answerWithinMillis] (a held
     * one) ends unanswered on the attached session, and that session is not
     * reachable. The coordinator sets it to a reconnect: the 60 s poll only
     * runs jobs, and a job does not run while My Signet is unreachable, so
     * without this nothing would try the pairing again until the app was
     * resumed.
     */
    @Volatile
    var onHeldSignTimeout: (() -> Unit)? = null

    /** The paired bunker's transport pubkey, when one is remembered. */
    fun signetEndpointPubkey(): String? = identity.signetConnection.value?.endpointPubkey

    /**
     * The remembered pairing, as a flow.
     *
     * Exposed because re-pairing to a different bunker can leave [activePubkey]
     * where it was, and anything that caches a fact about *this* guardian
     * ([dev.forgesworn.skative.data.SignetStatusSync]) has to see that change
     * to forget what the last one said.
     */
    val signetConnection: StateFlow<SignetConnection?> get() = identity.signetConnection

    /**
     * Logs out: forgets the pairing and drops the session. The phone's data --
     * clips, the bag, spots -- stays exactly where it is.
     */
    fun disconnect() {
        identity.forgetSignet()
        _signer.value = null
        _signetReachable.value = false
        _signetAwaitingReply.value = false
        _activePubkey.value = null
        _login.value = LoginState.LoggedOut
    }

    /**
     * The attached session, watched: every call it makes says whether My
     * Signet is there.
     *
     * Only the session that is still attached moves [signetReachable]; a call
     * finishing on one a reconnect has since replaced says nothing about the
     * new one.
     */
    private inner class SessionSigner(private val remote: Signer) : Signer {
        override val pubkeyHex: String get() = remote.pubkeyHex

        /** Signs out on this session, from the moment each is asked until it ends. */
        val signsInFlight = AtomicInteger(0)

        /** Signs past [answerWithinMillis] and still waited on: the rider has been told to approve. */
        private val signsWaiting = AtomicInteger(0)

        /** Guards the waiting cue, so a late answer to one call never undoes what another's window just said. */
        private val cueLock = Any()

        override suspend fun sign(unsigned: UnsignedEvent): NostrEvent =
            watched(isSign = true) { remote.sign(unsigned) }

        override suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String =
            watched { remote.nip44Encrypt(peerPubkey, plaintext) }

        override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
            watched { remote.nip44Decrypt(peerPubkey, ciphertext) }

        /**
         * An answer, or a failure that is not silence, from some call. It
         * clears "waiting for you" -- unless a sign is still past its mark:
         * a decrypt My Signet answers on its own says nothing about the
         * kind 0 it is holding, and the banner and the line must stay until
         * that one is settled. (The held sign's own end counts it out first.)
         */
        private fun settle(reachable: Boolean) {
            synchronized(cueLock) {
                if (_signer.value !== this) return
                if (signsWaiting.get() > 0) return
                if (reachable) _signetReachable.value = true
                _signetAwaitingReply.value = false
            }
        }

        private suspend fun <T> watched(isSign: Boolean = false, call: suspend () -> T): T {
            var heldPastMark = false
            val result = try {
                coroutineScope {
                    var finished = false
                    var late = false
                    // Past the answer window the rider hears that My Signet is
                    // waiting on them, while the request carries on: the answer to
                    // it is still the one that finishes this call. Only a sign is
                    // ever "held for approval".
                    val window = if (!isSign) null else launch {
                        delay(answerWithinMillis)
                        // Under the cue lock, so a window that closes just as the
                        // answer lands either counts and is uncounted, or never
                        // counts -- and never writes "waiting" after the answer
                        // said otherwise.
                        synchronized(cueLock) {
                            if (finished) return@launch
                            late = true
                            heldPastMark = true
                            signsWaiting.incrementAndGet()
                            if (_signer.value === this@SessionSigner) {
                                _signetAwaitingReply.value = true
                                _signetReachable.value = false
                            }
                        }
                    }
                    // Counted before the request goes out, and uncounted in the
                    // finally however the call ends -- answered, refused, timed
                    // out, or cancelled by a logout or a new pairing.
                    if (isSign) {
                        signsInFlight.incrementAndGet()
                        signsInFlightAll.incrementAndGet()
                    }
                    try {
                        call()
                    } finally {
                        window?.cancel()
                        synchronized(cueLock) {
                            finished = true
                            if (late) signsWaiting.decrementAndGet()
                        }
                        if (isSign) {
                            signsInFlight.decrementAndGet()
                            signsInFlightAll.decrementAndGet()
                        }
                    }
                }
            } catch (silence: Nip46Timeout) {
                var nudge = false
                if (_signer.value === this) {
                    // Waiting first, so no one watching both ever sees "not reachable and
                    // not waiting" between the two writes.
                    _signetAwaitingReply.value = true
                    _signetReachable.value = false
                    // A held sign that ran out its wait with My Signet still quiet: nothing
                    // else will try the pairing again, so one reconnect is asked for, now
                    // that this sign no longer counts as holding the session.
                    nudge = isSign && heldPastMark && !_signetReachable.value
                }
                if (nudge) onHeldSignTimeout?.invoke()
                throw silence
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (refused: Nip46Refused) {
                // A refusal is an answer: My Signet is there, and no longer holding the
                // request. Reachable as well as not-waiting, or the Identity line would
                // read "isn't answering" (and a reconnect would start) until the next
                // answer cleared it.
                settle(reachable = true)
                throw refused
            } catch (failed: Exception) {
                // Any other failure is this request's problem and says nothing about whether
                // My Signet is there, but it is no longer waiting on the rider either.
                settle(reachable = false)
                throw failed
            }
            settle(reachable = true)
            return result
        }
    }

    private fun isConnected(remote: Signer): Boolean = (remote as? RemoteSigner)?.connected ?: true

    private fun stateFor(pubkey: String?): LoginState =
        if (pubkey == null) LoginState.LoggedOut else LoginState.LoggedIn(pubkey)
}
