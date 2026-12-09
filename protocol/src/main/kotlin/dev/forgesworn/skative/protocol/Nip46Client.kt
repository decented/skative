package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** Where a NIP-46 session has got to. */
sealed interface Nip46State {
    data object Disconnected : Nip46State

    /** Subscribed and waiting: for the bunker's `connect` ack, or its response to ours. */
    data object Connecting : Nip46State

    /** The bunker answered. [userPubkey] is the identity it signs as. */
    data class Connected(val remoteSignerPubkey: String, val userPubkey: String) : Nip46State

    data class Failed(val reason: String) : Nip46State
}

/** A NIP-46 call that did not produce a result. */
open class Nip46Exception(message: String) : Exception(message)

/**
 * The request went out and the signer said nothing before the timeout.
 *
 * Its own type because it is the one failure that says something about the
 * signer rather than about the request: a refusal or a bad answer is this
 * request's problem, silence means My Signet is not there right now, and
 * whatever is queued behind it will wait the same thirty seconds for nothing.
 */
class Nip46Timeout(message: String) : Nip46Exception(message)

/**
 * The signer answered, and the answer was no (a Reject in My Signet, or an
 * error response). A refusal is an answer: it says My Signet is there and
 * listening, which silence does not.
 */
class Nip46Refused(message: String) : Nip46Exception(message)

/**
 * The client half of NIP-46, over a [RelayClient].
 *
 * Holds a **client keypair distinct from the user's identity**: NIP-46 events
 * are signed by this throwaway key, not the user's, so the relay traffic never
 * reveals whose signer is being asked. `remote-signer-pubkey` and `user-pubkey`
 * are also kept apart -- a bunker may sign as an identity other than its own
 * transport key, which is exactly the Signet case where one device holds
 * several identities.
 *
 * Both pairing directions are supported (decisions v0.2 section 5): pasting a
 * `bunker://` URI, and showing a `nostrconnect://` QR for Signet to scan.
 */
class Nip46Client(
    /** The throwaway key this client signs NIP-46 envelopes with. */
    val clientKey: LocalSigner = KeyGen.randomSigner(),
    /**
     * Every relay this session talks over -- the bunker (or the client, for
     * a pasted `bunker://`) may answer on any one of them, and a signer that
     * tries its candidates in order (as My Signet does) and succeeds on the
     * second is otherwise never heard. Subscribing and publishing go out to
     * all of them; a response is taken from whichever answers first, and a
     * duplicate on a second relay is a no-op (`CompletableDeferred.complete`
     * on an already-completed waiter, or a repeat `connect.second.complete`,
     * both simply do nothing the second time).
     */
    relayClients: List<RelayClient>,
    /** Relays the bunker is reachable on, for building the pairing URI. */
    val relays: List<String> = emptyList(),
    private val defaultTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    /**
     * Called with a short reason whenever an inbound kind-24133 event is
     * received but discarded: `"decrypt failed"`, `"malformed response"`,
     * `"wrong secret"`, `"unpaired signer"`, `"duplicate response"` or
     * `"unknown request id"`. Never called with a secret or with any
     * decrypted content -- only the reason. No-op by default; the app wires
     * this to its own logger.
     */
    private val onDrop: (String) -> Unit = {},
) {
    private val relayClients: List<RelayClient> = relayClients.also {
        require(it.isNotEmpty()) { "Nip46Client needs at least one relay client" }
    }
    private var subscriptions: List<Subscription> = emptyList()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Nip46.Response>>()

    // A small, bounded memory of request ids this session has already
    // finished (answered, refused or timed out). Every request goes out to
    // every relay, so a signer that is reachable on more than one of them
    // routinely answers twice; once the first answer has resolved the
    // waiter and it is removed from [pending], the second arrival used to
    // read as a stray "unknown request id" (or, mid-nostrconnect-pairing,
    // even "wrong secret") -- alarming log lines for an entirely expected
    // duplicate. Bounded so a long-lived session does not grow this
    // forever.
    private val recentlyCompletedLock = Any()
    private val recentlyCompleted = object : LinkedHashMap<String, Boolean>(RECENT_COMPLETED_CAPACITY, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
            size > RECENT_COMPLETED_CAPACITY
    }

    // When the current nostrconnect pairing was armed, in seconds. A reply
    // stamped before that cannot be somebody answering this QR -- the QR did
    // not exist yet -- so it is a replay from an earlier session (a retried
    // pairing builds a new client on the same transport key, and the relay
    // hands it the last minute of the old one's traffic), never a guess.
    @Volatile
    private var armedAtSeconds: Long = 0

    private fun markRecentlyCompleted(id: String) {
        synchronized(recentlyCompletedLock) { recentlyCompleted[id] = true }
    }

    private fun wasRecentlyCompleted(id: String): Boolean =
        synchronized(recentlyCompletedLock) { recentlyCompleted.containsKey(id) }

    // Secrets from earlier pairing attempts in this client, so a late answer
    // to one of them is logged as stale rather than as a wrong secret.
    private val earlierSecrets = ArrayDeque<String>()

    private fun rememberEarlierSecret(secret: String) {
        synchronized(earlierSecrets) {
            earlierSecrets.addLast(secret)
            while (earlierSecrets.size > RECENT_COMPLETED_CAPACITY) earlierSecrets.removeFirst()
        }
    }

    private fun wasEarlierSecret(result: String?): Boolean =
        result != null && synchronized(earlierSecrets) { result in earlierSecrets }
    private val _state = MutableStateFlow<Nip46State>(Nip46State.Disconnected)
    private val _authUrl = MutableStateFlow<String?>(null)

    /** Observable session state, for a pairing screen to render. */
    val state: StateFlow<Nip46State> = _state.asStateFlow()

    /** Set when the bunker asks the user to authorise in a browser first. */
    val authUrl: StateFlow<String?> = _authUrl.asStateFlow()

    /** The bunker's transport key: the author of its responses. */
    @Volatile
    var remoteSignerPubkey: String? = null
        private set

    /** The identity the bunker signs as, learned from `get_public_key`. */
    @Volatile
    var userPubkey: String? = null
        private set

    /**
     * Subscribes to responses addressed to [clientKey], on every relay.
     *
     * `since` is set to now minus a minute rather than to now: relays and
     * bunkers disagree about clocks by a few seconds, and a response stamped
     * marginally in the past would otherwise never be delivered.
     */
    suspend fun start(nowSeconds: Long = System.currentTimeMillis() / 1000) {
        if (subscriptions.isNotEmpty()) return
        _state.value = Nip46State.Connecting
        val filter = Filter(
            kinds = listOf(Nip46.KIND),
            tags = mapOf("p" to listOf(clientKey.pubkeyHex)),
            since = nowSeconds - CLOCK_SKEW_SECONDS,
        )
        // A relay that fails to connect must not stop the others from being
        // tried: the whole point is that the signer may answer on any one
        // of them, and one bad relay in the list used to sink the pairing.
        subscriptions = relayClients.mapNotNull { relayClient ->
            runCatching {
                relayClient.connect()
                relayClient.subscribe(filter) { event -> onEvent(event) }
            }.getOrNull()
        }
        // Every relay failed to connect: without this, state stayed
        // Connecting and the rider watched a QR for the full 180s pairing
        // timeout before "My Signet didn't answer" -- a network problem on
        // this end, not the signer failing to respond.
        if (subscriptions.isEmpty()) {
            _state.value = Nip46State.Failed(NO_RELAY_REACHABLE)
            throw Nip46Exception(NO_RELAY_REACHABLE)
        }
    }

    /**
     * Closes every relay client this session owns, as well as its own
     * subscriptions and pending waiters.
     *
     * Only safe to call on a session that will never be used again: a
     * successful pairing's [RelayClient]s live on inside the [RemoteSigner]
     * this client hands back, and closing them here would pull the rug out
     * from under every future request. The caller ([SignetConnector.close])
     * only reaches this for a superseded, cancelled or failed pairing.
     */
    suspend fun stop() {
        subscriptions.forEach { runCatching { it.close() } }
        subscriptions = emptyList()
        relayClients.forEach { runCatching { it.close() } }
        pending.values.forEach { it.cancel() }
        pending.clear()
        _state.value = Nip46State.Disconnected
    }

    /**
     * Pairs with a bunker whose `bunker://` URI the user pasted: sends
     * `connect`, then `get_public_key`.
     *
     * NIP-46 requires the second call: the URI's pubkey is the signer's
     * transport key and may not be the identity it signs as.
     */
    suspend fun connectToBunker(
        bunker: Nip46.BunkerUri,
        perms: List<String> = Nip46.DEFAULT_PERMS,
        timeoutMillis: Long = defaultTimeoutMillis,
    ): String {
        start()
        remoteSignerPubkey = bunker.remoteSignerPubkey
        val params = buildList {
            add(bunker.remoteSignerPubkey)
            add(bunker.secret ?: "")
            if (perms.isNotEmpty()) add(perms.joinToString(","))
        }
        val ack = request(Nip46.METHOD_CONNECT, params, timeoutMillis)
        if (bunker.secret != null && ack != bunker.secret && ack != "ack") {
            _state.value = Nip46State.Failed("connect did not return the pairing secret")
            throw Nip46Exception("connect did not return the pairing secret")
        }
        val pubkey = requestUserPubkey(timeoutMillis)
        userPubkey = pubkey
        _state.value = Nip46State.Connected(bunker.remoteSignerPubkey, pubkey)
        return pubkey
    }

    /** Builds the QR payload for the client-initiated direction. */
    fun nostrConnectUri(
        secret: String = Nip46.randomId(),
        perms: List<String> = Nip46.DEFAULT_PERMS,
        name: String = Nip46.CLIENT_NAME,
        relayUrls: List<String> = relays,
    ): Nip46.NostrConnectUri = Nip46.NostrConnectUri(
        clientPubkey = clientKey.pubkeyHex,
        relays = relayUrls,
        secret = secret,
        name = name,
        perms = perms,
    )

    /**
     * Arms the client-initiated flow and returns the URI to render as a QR.
     *
     * Arming happens *before* the QR exists on screen, deliberately: a bunker
     * on a fast relay can answer within milliseconds of the scan, and a client
     * that only started listening afterwards would drop the one response that
     * completes the pairing.
     */
    suspend fun beginNostrConnect(
        secret: String = Nip46.randomId(),
        perms: List<String> = Nip46.DEFAULT_PERMS,
        name: String = Nip46.CLIENT_NAME,
        relayUrls: List<String> = relays,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Nip46.NostrConnectUri {
        start(nowSeconds)
        pendingConnect?.let { rememberEarlierSecret(it.first) }
        armedAtSeconds = nowSeconds
        pendingConnect = secret to CompletableDeferred()
        return nostrConnectUri(secret, perms, name, relayUrls)
    }

    /**
     * Waits for the bunker to answer the QR from [beginNostrConnect].
     *
     * The bunker's own `connect` response carries the secret back; the
     * response's author is the only evidence of who the bunker is, so a
     * response whose result is not the secret is ignored rather than accepted
     * -- otherwise any relay watcher who saw the QR could answer first and
     * become the signer.
     */
    suspend fun awaitNostrConnect(timeoutMillis: Long = PAIRING_TIMEOUT_MS): String {
        val paired = pendingConnect?.second ?: throw Nip46Exception("beginNostrConnect has not been called")
        try {
            val signerPubkey = withTimeoutOrNull(timeoutMillis) { paired.await() }
                ?: run {
                    _state.value = Nip46State.Failed("no signer answered the pairing QR")
                    throw Nip46Exception("no signer answered the pairing QR")
                }
            remoteSignerPubkey = signerPubkey
            val pubkey = requestUserPubkey(defaultTimeoutMillis)
            userPubkey = pubkey
            _state.value = Nip46State.Connected(signerPubkey, pubkey)
            return pubkey
        } finally {
            pendingConnect?.let { rememberEarlierSecret(it.first) }
            pendingConnect = null
        }
    }

    @Volatile
    private var pendingConnect: Pair<String, CompletableDeferred<String>>? = null

    /**
     * `get_public_key`, refused unless the answer is a 64-hex pubkey: it
     * names the rider whose scrapbook opens, and a malformed one used to
     * reach the rider storage's own check and take the app down.
     */
    private suspend fun requestUserPubkey(timeoutMillis: Long): String {
        val answer = request(Nip46.METHOD_GET_PUBLIC_KEY, emptyList(), timeoutMillis)
        return Nip46.parseUserPubkey(answer) ?: run {
            _state.value = Nip46State.Failed(NOT_A_PUBKEY)
            throw Nip46Exception(NOT_A_PUBKEY)
        }
    }

    /**
     * Has the signer sign a fresh [Nip46.keyProofChallenge], proving it holds
     * the key it named in `get_public_key`. Until this passes, that pubkey is
     * only the signer's word: anyone can run a bunker that answers with
     * somebody else's. [signEvent] checks the answer's pubkey, id and
     * signature; any failure throws. The signed event is never published.
     */
    suspend fun proveUserKey(timeoutMillis: Long = APPROVAL_TIMEOUT_MS) {
        val expected = userPubkey ?: throw Nip46Exception("the session is not connected yet")
        val proof = signEvent(Nip46.keyProofChallenge(), timeoutMillis)
        if (!proof.pubkey.hexEquals(expected)) {
            throw Nip46Exception("the signer returned an event signed by a different key")
        }
    }

    // ---- Methods -------------------------------------------------------

    suspend fun getPublicKey(timeoutMillis: Long = defaultTimeoutMillis): String =
        request(Nip46.METHOD_GET_PUBLIC_KEY, emptyList(), timeoutMillis)

    suspend fun ping(timeoutMillis: Long = defaultTimeoutMillis): String =
        request(Nip46.METHOD_PING, emptyList(), timeoutMillis)

    suspend fun signEvent(unsigned: UnsignedEvent, timeoutMillis: Long = defaultTimeoutMillis): NostrEvent {
        val result = request(Nip46.METHOD_SIGN_EVENT, listOf(Nip46.signEventParam(unsigned)), timeoutMillis)
        val event = Nip46.parseSignedEvent(result)
            ?: throw Nip46Exception("the signer returned an event that does not verify")
        val expected = userPubkey
        if (expected != null && !event.pubkey.hexEquals(expected)) {
            throw Nip46Exception("the signer returned an event signed by a different key")
        }
        // Recompute the id over exactly what was asked for, under the key that
        // came back. Comparing kind and content only would let a signer alter
        // the tags -- the `d`, the `x` hash, the visibility -- and hand back a
        // perfectly valid signature over a claim the rider never made.
        if (event.id != unsigned.id(event.pubkey)) {
            throw Nip46Exception("the signer returned an event that is not the one requested")
        }
        if (!Events.verify(event)) {
            throw Nip46Exception("the signer returned an event that does not verify")
        }
        return event
    }

    suspend fun nip44Encrypt(peerPubkey: String, plaintext: String, timeoutMillis: Long = defaultTimeoutMillis): String =
        request(Nip46.METHOD_NIP44_ENCRYPT, listOf(peerPubkey, plaintext), timeoutMillis)

    suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String, timeoutMillis: Long = defaultTimeoutMillis): String =
        request(Nip46.METHOD_NIP44_DECRYPT, listOf(peerPubkey, ciphertext), timeoutMillis)

    /** Sends one request and waits for its response. Throws on error or timeout. */
    suspend fun request(method: String, params: List<String>, timeoutMillis: Long = defaultTimeoutMillis): String {
        val target = remoteSignerPubkey ?: throw Nip46Exception("no signer is paired")
        val request = Nip46.Request(Nip46.randomId(), method, params)
        val waiter = CompletableDeferred<Nip46.Response>()
        pending[request.id] = waiter
        try {
            val content = clientKey.nip44Encrypt(target, request.encode())
            val event = clientKey.sign(
                UnsignedEvent(
                    kind = Nip46.KIND,
                    createdAt = System.currentTimeMillis() / 1000,
                    tags = listOf(listOf("p", target)),
                    content = content,
                ),
            )
            // Published to every relay, not just one: the signer may be
            // listening on any of them, and a request sent to only the first
            // would go unanswered if that particular relay is the one it
            // cannot reach right now.
            //
            // Publishing and waiting for the answer race, rather than one
            // after the other: with several relays, a single half-open
            // socket that never sends an OK used to hold up *every* request
            // behind a full `awaitAll()` of publish acks before the
            // response waiter was even looked at -- a signer that answered
            // in 2s over a good relay only finished pairing once a bad
            // third relay's publish timed out at 180s, and every later call
            // paid the full request timeout the same way.
            //
            // A response arriving wins immediately, regardless of which
            // relays still have a publish outstanding; those are simply
            // cancelled once the race is decided -- a still-open publish is
            // not evidence of anything once the signer has already spoken.
            //
            // On the send side, a relay whose `publish` call itself throws
            // never sent the event at all -- distinct from
            // `PublishResult.TimedOut`, which means it *was* sent and no OK
            // came back (that relay may yet be the one the signer answers
            // on, so it must not count as a failure here). Only "every
            // relay's publish failed or was rejected" ends the request
            // early on the send side; collapsing that with a mere ack
            // timeout used to make an unsent request wait out the full
            // request timeout for an answer that could never arrive, then
            // report it exactly like a signer that silently ignored a
            // request it did receive.
            val outcome = CompletableDeferred<Nip46.Response>()
            val response = coroutineScope {
                val answerJob = launch {
                    try {
                        outcome.complete(waiter.await())
                    } catch (closed: CancellationException) {
                        // [stop] cancels the waiter of a session being thrown away (a
                        // log out, a new pairing). Without this the request kept waiting
                        // out its whole timeout on a session nothing could answer on --
                        // up to three minutes for a sign -- holding the send queue with
                        // it. A no-op when this job is cancelled because the race is
                        // already decided.
                        outcome.completeExceptionally(Nip46Exception("the session was closed before the signer answered"))
                        throw closed
                    }
                }
                val publishJob = launch {
                    val published = relayClients.map { rc -> async { runCatching { rc.publish(event, timeoutMillis) } } }
                        .awaitAll()
                    if (published.isNotEmpty() && published.all { it.isFailure }) {
                        outcome.completeExceptionally(Nip46Exception("could not send the request to any relay"))
                        return@launch
                    }
                    val results = published.mapNotNull { it.getOrNull() }
                    if (results.isNotEmpty() && results.all { it is PublishResult.Rejected }) {
                        val reason = (results.first() as PublishResult.Rejected).message
                        outcome.completeExceptionally(Nip46Exception("the relay rejected the request: $reason"))
                    }
                }
                // Both a real answer and a send failure complete `outcome`
                // (a send failure throws straight out of this scope, which
                // cancels `answerJob` for us); a normal return here -- an
                // answer, or the timeout -- still leaves whichever job did
                // not decide the race outstanding, so it is cancelled
                // explicitly rather than left for `coroutineScope` to join.
                val result = withTimeoutOrNull(timeoutMillis) { outcome.await() }
                answerJob.cancel()
                publishJob.cancel()
                result
            }
            val answer = response ?: throw Nip46Timeout("the signer did not answer '$method' within ${timeoutMillis}ms")
            answer.error?.let { throw Nip46Refused("the signer refused '$method': $it") }
            return answer.result ?: throw Nip46Exception("the signer returned no result for '$method'")
        } finally {
            // Noted as finished before it leaves `pending`, so a duplicate on
            // another relay never falls in the gap between the two.
            markRecentlyCompleted(request.id)
            pending.remove(request.id)
        }
    }

    /** A [Signer] over this session. Only valid once the session is connected. */
    fun asSigner(): RemoteSigner = RemoteSigner(
        this,
        userPubkey ?: throw Nip46Exception("the session is not connected yet"),
    )

    // ---- Inbound -------------------------------------------------------

    private fun onEvent(event: NostrEvent) {
        if (event.kind != Nip46.KIND) return
        // Decrypt against the event's author: in the nostrconnect direction the
        // bunker's key is not known until its first response arrives.
        val plaintext = runCatching {
            Nip44.decrypt(event.content, clientKey.conversationKey(event.pubkey))
        }.getOrNull()
        if (plaintext == null) {
            onDrop("decrypt failed")
            return
        }
        val response = Nip46.parseResponse(plaintext)
        if (response == null) {
            onDrop("malformed response")
            return
        }

        // Two questions decide what an inbound event is allowed to do, and both
        // have to be asked before anything reaches the screen.
        //
        // Does it answer something we asked? A kind 24133 addressed to this
        // client can be published by anybody; only an id this client generated
        // and is still waiting on means the message is part of a conversation
        // we started.
        //
        // Is it from the signer we are paired with? Null until the first
        // response of a nostrconnect pairing arrives, which is the one moment
        // an author we do not yet know is allowed to speak.
        val answersOurRequest = pending.containsKey(response.id)
        val expected = remoteSignerPubkey
        val fromPairedSigner = expected == null || event.pubkey.hexEquals(expected)

        if (response.isAuthChallenge) {
            // A URL on the pairing screen is an instruction to the rider to go
            // somewhere and log in, so it must not be something a stranger can
            // put there. Unauthenticated, this accepted an auth_url from any
            // key on the relay -- and let that key clear a genuine one.
            //
            // Leave the request pending: the real answer follows under the same
            // id once the user has done whatever the URL asks.
            if (answersOurRequest && fromPairedSigner) {
                _authUrl.value = response.error
            } else {
                onDrop("unpaired signer")
            }
            return
        }

        val waiting = pending[response.id]
        if (waiting != null) {
            // Only the paired signer may answer a request we sent it, and only
            // that answer may take the challenge back off the screen.
            if (fromPairedSigner) {
                _authUrl.value = null
                // Remembered before the waiter is released, not only once the
                // request's own coroutine has got round to finishing: the same
                // answer arriving on a second relay a moment later must find
                // either the waiter or this note, never neither (and, mid-
                // pairing, be misread as a wrong secret).
                markRecentlyCompleted(response.id)
                waiting.complete(response)
            } else {
                onDrop("unpaired signer")
            }
            return
        }

        // A second (or third) relay answering the same request we already
        // got a result for. Expected under multi-relay publish, not a stray
        // event -- must not read as "unknown request id", or, mid-pairing,
        // fall into the pendingConnect check below and get misread as a
        // wrong-secret attempt.
        if (wasRecentlyCompleted(response.id)) {
            onDrop("duplicate response")
            return
        }

        val connect = pendingConnect
        if (connect != null) {
            if (response.result == connect.first) {
                if (connect.second.isCompleted) {
                    onDrop("duplicate response")
                } else {
                    markRecentlyCompleted(response.id)
                    _authUrl.value = null
                    connect.second.complete(event.pubkey)
                }
            } else if (wasEarlierSecret(response.result)) {
                // A slow relay delivering the answer to a pairing attempt
                // the person has since retried -- not someone guessing.
                onDrop("stale pairing reply")
            } else if (event.createdAt < armedAtSeconds) {
                // Stamped before this QR existed: an old session's reply
                // coming round again, not an answer to it.
                onDrop("duplicate response")
            } else {
                onDrop("wrong secret")
            }
            return
        }

        onDrop("unknown request id")
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000
        const val PAIRING_TIMEOUT_MS: Long = 180_000

        /**
         * How long a `sign_event` is waited on. My Signet holds some requests
         * for the rider to approve -- a profile update (kind 0) always, even
         * for an app it trusts -- and a person going to another app, unlocking
         * it and tapping Approve takes longer than [DEFAULT_REQUEST_TIMEOUT_MS].
         * Giving up at thirty seconds left the request on My Signet's screen
         * while Skative asked again under a new id: every retry was one more
         * approval there, and approving any of them was an answer nobody was
         * waiting for (2026-10-03, six kind 0 approvals queued for one
         * profile). Within My Signet's own five-minute look-back.
         */
        const val APPROVAL_TIMEOUT_MS: Long = 180_000
        private const val CLOCK_SKEW_SECONDS: Long = 60

        /** How many finished request ids [wasRecentlyCompleted] remembers. */
        private const val RECENT_COMPLETED_CAPACITY: Int = 32

        /** [start]'s failure reason when every relay failed to connect. */
        const val NO_RELAY_REACHABLE: String = "could not reach any relay"

        /** Why a pairing failed when `get_public_key` answered with something that is not a pubkey. */
        const val NOT_A_PUBKEY: String = "the signer did not name a valid public key"
    }
}

/**
 * A [Signer] that forwards every call to a paired bunker.
 *
 * [pubkeyHex] is fixed at construction because the interface exposes it
 * synchronously and the app renders it; a session must therefore be connected
 * before a signer exists for it, which [Nip46Client.asSigner] enforces.
 */
class RemoteSigner internal constructor(
    private val client: Nip46Client,
    override val pubkeyHex: String,
) : Signer {

    /** Whether the underlying session is still connected. */
    val state: StateFlow<Nip46State> get() = client.state

    val connected: Boolean get() = client.state.value is Nip46State.Connected

    /** Waited on for [Nip46Client.APPROVAL_TIMEOUT_MS]: My Signet may be holding it for the rider. */
    override suspend fun sign(unsigned: UnsignedEvent): NostrEvent =
        client.signEvent(unsigned, Nip46Client.APPROVAL_TIMEOUT_MS)

    override suspend fun nip44Encrypt(peerPubkey: String, plaintext: String): String =
        client.nip44Encrypt(peerPubkey, plaintext)

    /** See [Nip46Client.proveUserKey]. Throws unless the signer holds [pubkeyHex]. */
    suspend fun proveKey() = client.proveUserKey()

    override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
        client.nip44Decrypt(peerPubkey, ciphertext)
}
