package dev.forgesworn.skative.identity

import dev.forgesworn.skative.diagnostics.LogScrub
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip46
import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.Nip46Exception
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.ReconnectingRelayTransport
import dev.forgesworn.skative.protocol.RelayClient
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.RemoteSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One NIP-46 pairing attempt, in both directions (decisions v0.2 section 5).
 *
 * A pairing needs its own [RelayClient]s rather than the app's pool: NIP-46
 * traffic is signed by a throwaway key on relays the *bunker* names, which for
 * a `bunker://` paste are whatever the URI says and have nothing to do with
 * the relays Skative publishes to. Every relay the URI names is opened, not
 * just the first -- a signer that tries its own relay candidates in order
 * and succeeds on the second is otherwise never heard.
 *
 * The connector is single-use. A failed pairing leaves a subscription and a
 * client key behind that must not be reused for the next attempt, so the
 * caller builds a new one.
 */
class SignetConnector(
    private val scope: CoroutineScope,
    /**
     * The client key every envelope is signed with, and the pubkey a guardian
     * addresses this device's `signet:dependant-status` to (§14). Passed in
     * rather than minted per client so that it survives a restart -- see
     * [dev.forgesworn.skative.identity.IdentityStore.transportSigner].
     */
    private val transportKey: LocalSigner,
    private val transportFactory: (String) -> RelayTransport,
    /**
     * Called with a reason whenever an inbound pairing response is decrypted
     * but discarded -- see [Nip46Client]'s own `onDrop` for the exact set of
     * reasons. Never carries a secret. No-op by default.
     */
    private val onDrop: (String) -> Unit = {},
) {

    private var client: Nip46Client? = null

    /**
     * Arms the client-initiated flow and returns the URI to show as a QR.
     *
     * Opens a relay socket for **every** relay the URI advertises, not just
     * the first: a signer that walks its relay candidates in order (as My
     * Signet does) and succeeds on the second one is otherwise never heard,
     * and the pairing screen spins forever even though the signer already
     * said "connected".
     */
    suspend fun beginQrPairing(relays: List<String>): String {
        if (relays.isEmpty()) throw Nip46Exception("no relay to pair over")
        val nip46 = Nip46Client(
            clientKey = transportKey,
            relayClients = relays.map(::relayClient),
            relays = relays,
            onDrop = onDrop,
        )
        client = nip46
        return nip46.beginNostrConnect(relayUrls = relays).toUri()
    }

    /** Waits for a signer to answer the QR. Returns the signer and its user pubkey. */
    suspend fun awaitQrPairing(): RemoteSigner {
        val nip46 = client ?: throw Nip46Exception("no pairing in progress")
        nip46.awaitNostrConnect()
        return nip46.asSigner()
    }

    /**
     * Pairs with a pasted `bunker://` URI, over every relay that URI names.
     *
     * The connect step waits as long as the QR flow (180s): a human has to
     * see and approve the request on their signer, same as scanning a QR.
     */
    suspend fun connectBunker(uri: String): RemoteSigner {
        val parsed = Nip46.parseBunkerUri(uri.trim())
            ?: throw Nip46Exception("That is not a bunker:// URI. It should start with bunker:// and name a relay.")
        val nip46 = Nip46Client(
            clientKey = transportKey,
            relayClients = parsed.relays.map(::relayClient),
            relays = parsed.relays,
            onDrop = onDrop,
        )
        client = nip46
        nip46.connectToBunker(parsed, timeoutMillis = Nip46Client.PAIRING_TIMEOUT_MS)
        return nip46.asSigner()
    }

    /** The sign-in subscription's client and socket, while one is open. */
    @Volatile private var signInClient: RelayClient? = null
    @Volatile private var signInTransport: ReconnectingRelayTransport? = null
    @Volatile private var signInInbox: Channel<NostrEvent>? = null

    /**
     * Listens on [relay] for Sign in with Signet answers matching [filter],
     * and returns where they arrive.
     *
     * On the same kind of reconnecting socket as a pairing, for the same
     * reason: the rider is in My Signet when the answer lands, Android 17 has
     * killed this app's sockets by then, and only the REQ sent again on a new
     * socket hears it. [wake] reaches this socket too.
     *
     * The channel is closed with a [Nip46Exception] of
     * [SignInWithSignet.RELAY_REFUSED] if the relay CLOSES the subscription.
     *
     * Opened before the link to My Signet is, since an answer can beat the
     * screen. A relay that cannot be reached fails with
     * [Nip46Client.NO_RELAY_REACHABLE], as a pairing does.
     */
    suspend fun openSignInInbox(relay: String, filter: Filter): ReceiveChannel<NostrEvent> {
        val inbox = Channel<NostrEvent>(Channel.UNLIMITED)
        val (client, transport) = openRelay(relay)
        signInClient = client
        signInTransport = transport
        signInInbox = inbox
        // Completes true on EOSE, false on CLOSED: the relay's first word.
        val settled = CompletableDeferred<Boolean>()
        try {
            // OkHttp's socket has no read timeout (a WebSocket read has no
            // deadline), and that covers the TLS handshake and the upgrade
            // reply too, so a relay that takes the TCP connection and then
            // says nothing would hold this for ever and the caller would
            // never move on to the next relay. withTimeoutOrNull, not
            // withTimeout: its TimeoutCancellationException is a
            // cancellation, which the coordinator rightly treats as the
            // attempt being stopped. Giving up cancels the connect, and the
            // reconnecting transport closes the half-open socket as it goes.
            // The IOException lands in the catch below, which logs it with
            // the relay's URL and fails this relay like any other that
            // cannot be reached.
            if (withTimeoutOrNull(CONNECT_LIMIT_MS) { client.connect() } == null) {
                throw RelayConnectTimeout("relay did not finish connecting in ${CONNECT_LIMIT_MS / 1_000} s")
            }
            client.subscribe(
                filter,
                onEose = { settled.complete(true) },
                // A CLOSED is the relay refusing this read; RelayClient has
                // already dropped the handler, so nothing would ever arrive
                // and the wait would run its full length. A dead socket is
                // not a refusal: it sends no frame, and the transport sends
                // the REQ again on its replacement, so only a CLOSED the
                // relay actually answers with lands here. Closing with a
                // cause (rather than plain close) is what tells the waiting
                // coordinator this was a refusal, not a cancelled wait.
                onClosed = { message ->
                    log("sign-in relay ${RelayPool.relayHost(relay)} CLOSED the subscription: $message")
                    inbox.close(Nip46Exception(SignInWithSignet.RELAY_REFUSED))
                    settled.complete(false)
                },
            ) { wrap -> inbox.trySend(wrap) }
            // Give the relay a moment to say no before the link to My Signet
            // goes out: a refusal that arrives first lets the caller try the
            // next relay; one that arrives later cannot, because My Signet
            // has been told this relay. A relay that never sends EOSE is not
            // held against: the wait is short and ends in "go ahead".
            if (withTimeoutOrNull(SETTLE_MS) { settled.await() } == false) {
                throw SignInRelayException(RelayFailureKind.CLOSED, SignInWithSignet.RELAY_REFUSED)
            }
        } catch (cancellation: CancellationException) {
            // Superseded mid-connect: the connector may already have been
            // closed before this socket existed, so nothing else would.
            withContext(NonCancellable) { closeSignInInbox() }
            throw cancellation
        } catch (refused: Nip46Exception) {
            log("sign-in relay ${RelayPool.relayHost(relay)} refused: ${refused.javaClass.simpleName}")
            closeSignInInbox()
            throw refused
        } catch (failure: Exception) {
            // The class and the message say which failure this was. The
            // message passes through LogScrub in [log]: an OkHttp one can
            // carry this phone's own address.
            log(
                "sign-in relay ${RelayPool.relayHost(relay)} could not be opened: " +
                    "${failure.javaClass.simpleName}: ${failure.message}",
            )
            closeSignInInbox()
            throw SignInRelayException(relayFailureKind(failure), Nip46Client.NO_RELAY_REACHABLE)
        }
        return inbox
    }

    private fun log(message: String) {
        runCatching { android.util.Log.i("SignetPairing", LogScrub.scrub(message)) }
    }

    /**
     * Stops listening for sign-in answers. Called as soon as the wait ends,
     * however it ends: a successful sign-in never [close]s this connector
     * (its session lives on in the RemoteSigner), so a subscription left
     * open here would keep a socket reconnecting in the background for the
     * life of the process.
     */
    suspend fun closeSignInInbox() {
        val client = signInClient
        signInClient = null
        signInTransport?.let { transports.remove(it) }
        signInTransport = null
        signInInbox?.close()
        signInInbox = null
        runCatching { client?.close() }
    }

    /**
     * A relay client whose socket is replaced when it dies. Android 17
     * destroys a backgrounded app's sockets within seconds, and logging in
     * means going to My Signet and back: without a new socket (and the REQ
     * sent again) the answer My Signet leaves on the relay is never heard.
     * See [ReconnectingRelayTransport].
     */
    private fun relayClient(url: String): RelayClient = openRelay(url).first

    private fun openRelay(url: String): Pair<RelayClient, ReconnectingRelayTransport> {
        val transport = ReconnectingRelayTransport({ transportFactory(url) }, scope)
        transports += transport
        return RelayClient(transport, scope) to transport
    }

    /** Sockets this connector opened, so [wake] can reach them. */
    private val transports = java.util.concurrent.CopyOnWriteArrayList<ReconnectingRelayTransport>()

    /** Retries any dead relay socket now and starts its backoff over (the app came to the front). */
    fun wake() {
        transports.forEach { it.wake() }
    }

    /** The URL a bunker asked the user to visit before it will answer, if any. */
    fun authUrl(): String? = client?.authUrl?.value

    /**
     * The bunker's **transport** pubkey: the author of its responses, and
     * therefore the author of the `signet:dependant-status` record this device
     * is entitled to obey (§14).
     *
     * Not the same as the signer's own pubkey, which is the identity it signs
     * as. Only known once a pairing has actually answered.
     */
    fun endpointPubkey(): String? = client?.remoteSignerPubkey

    suspend fun close() {
        closeSignInInbox()
        runCatching { client?.stop() }
        client = null
        transports.clear()
    }

    private companion object {
        /** How long a sign-in waits for a relay's first word (EOSE or CLOSED) before going ahead. */
        const val SETTLE_MS: Long = 3_000

        /** How long a sign-in waits for a relay's socket to be open (TLS and upgrade included) before it counts as failed. */
        const val CONNECT_LIMIT_MS: Long = 12_000
    }
}
