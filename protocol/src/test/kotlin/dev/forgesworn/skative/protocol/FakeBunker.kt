package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * A simulated NIP-46 bunker: a [LocalSigner] on the other side of an
 * [InMemoryRelay], answering the six methods Skative uses.
 *
 * Deliberately implemented against the NIP text rather than against
 * [Nip46Client], so a round trip through it is evidence the envelopes are
 * right and not merely self-consistent.
 */
class FakeBunker(
    private val relay: InMemoryRelay,
    scope: CoroutineScope,
    /** The transport key the bunker's responses are signed with. */
    val transportKey: LocalSigner = KeyGen.randomSigner(),
    /** The identity it signs user events as. Signet's separation of the two. */
    val identityKey: LocalSigner = KeyGen.randomSigner(),
    /** The pairing secret it will accept and echo back. */
    var expectedSecret: String? = null,
    /** When set, every request is refused with this error string. */
    var refuseWith: String? = null,
    /** When set, the first request gets an auth_url response before the real one. */
    var authUrl: String? = null,
    /**
     * When true the bunker sends its auth_url and then nothing: a real signer
     * waiting for the user to finish logging in somewhere else, which is the
     * only state in which a challenge is actually on screen to be tampered
     * with.
     */
    var silentAfterChallenge: Boolean = false,
    /**
     * When set, the template is rewritten before it is signed: a bunker that
     * returns a validly-signed event that is not the one it was asked for.
     */
    var tamperTemplate: ((UnsignedEvent) -> UnsignedEvent)? = null,
    /**
     * When set, a `sign_event` is answered only this long after it arrived:
     * My Signet holding a request until the rider taps Approve.
     */
    var holdSignMillis: Long = 0,
    /**
     * When set, `get_public_key` answers with this instead of [identityKey]:
     * a bunker claiming somebody else's identity (or talking nonsense),
     * while still signing with its own key.
     */
    var claimedPubkey: String? = null,
) {
    private val scope = scope
    private val client = RelayClient(relay.newTransport(), scope)
    private val handled = mutableListOf<Nip46.Request>()
    private var authUrlSent = false

    /** Every request the bunker saw, for asserting on what the client sent. */
    fun requests(): List<Nip46.Request> = synchronized(handled) { handled.toList() }

    suspend fun start() {
        client.connect()
        client.subscribe(
            Filter(kinds = listOf(Nip46.KIND), tags = mapOf("p" to listOf(transportKey.pubkeyHex))),
        ) { event -> onEvent(event) }
    }

    /** The `bunker://` URI a user would paste into Skative. */
    fun bunkerUri(relays: List<String>, secret: String? = expectedSecret): Nip46.BunkerUri =
        Nip46.BunkerUri(transportKey.pubkeyHex, relays, secret)

    /**
     * The bunker's side of the `nostrconnect://` flow: it scans the QR and
     * sends an unsolicited `connect` response carrying the secret back.
     */
    suspend fun answerNostrConnect(
        uri: Nip46.NostrConnectUri,
        /** When the answer is stamped: a replay from an old session predates the new QR. */
        createdAt: Long = System.currentTimeMillis() / 1000,
    ) {
        respond(uri.clientPubkey, Nip46.Response(Nip46.randomId(), result = uri.secret), createdAt)
    }

    private fun onEvent(event: NostrEvent) {
        val plaintext = runCatching {
            Nip44.decrypt(event.content, transportKey.conversationKey(event.pubkey))
        }.getOrNull() ?: return
        val request = Nip46.parseRequest(plaintext) ?: return
        synchronized(handled) { handled.add(request) }

        val refusal = refuseWith
        if (refusal != null) {
            respondBlocking(event.pubkey, Nip46.Response(request.id, error = refusal))
            return
        }
        val challenge = authUrl
        if (challenge != null && !authUrlSent) {
            authUrlSent = true
            respondBlocking(event.pubkey, Nip46.Response(request.id, result = Nip46.RESULT_AUTH_URL, error = challenge))
            if (silentAfterChallenge) return
        }

        val response = when (request.method) {
            Nip46.METHOD_CONNECT -> {
                val secret = expectedSecret
                when {
                    secret == null -> Nip46.Response(request.id, result = "ack")
                    request.params.getOrNull(1) == secret -> Nip46.Response(request.id, result = secret)
                    else -> Nip46.Response(request.id, error = "bad secret")
                }
            }

            Nip46.METHOD_GET_PUBLIC_KEY -> Nip46.Response(request.id, result = claimedPubkey ?: identityKey.pubkeyHex)

            Nip46.METHOD_PING -> Nip46.Response(request.id, result = "pong")

            Nip46.METHOD_SIGN_EVENT -> {
                val asked = UnsignedEvent.fromJson(Json.parseToJsonElement(request.params[0]).jsonObject)
                val template = tamperTemplate?.invoke(asked) ?: asked
                val signed = identityKey.signBlocking(template)
                Nip46.Response(request.id, result = signed.toCompactJson())
            }

            Nip46.METHOD_NIP44_ENCRYPT -> Nip46.Response(
                request.id,
                result = Nip44.encrypt(request.params[1], identityKey.conversationKey(request.params[0])),
            )

            Nip46.METHOD_NIP44_DECRYPT -> Nip46.Response(
                request.id,
                result = Nip44.decrypt(request.params[1], identityKey.conversationKey(request.params[0])),
            )

            else -> Nip46.Response(request.id, error = "unsupported method ${request.method}")
        }
        val hold = holdSignMillis
        if (request.method == Nip46.METHOD_SIGN_EVENT && hold > 0) {
            scope.launch {
                delay(hold)
                respondBlocking(event.pubkey, response)
            }
            return
        }
        respondBlocking(event.pubkey, response)
    }

    private fun respondBlocking(clientPubkey: String, response: Nip46.Response) {
        // The relay is in-memory and its send never suspends; a callback on the
        // pump cannot suspend, so the response is pushed straight at the relay.
        val content = Nip44.encrypt(response.encode(), transportKey.conversationKey(clientPubkey))
        val event = transportKey.signBlocking(
            UnsignedEvent(
                kind = Nip46.KIND,
                createdAt = System.currentTimeMillis() / 1000,
                tags = listOf(listOf("p", clientPubkey)),
                content = content,
            ),
        )
        relay.inject(event)
    }

    private suspend fun respond(
        clientPubkey: String,
        response: Nip46.Response,
        createdAt: Long = System.currentTimeMillis() / 1000,
    ) {
        val content = Nip44.encrypt(response.encode(), transportKey.conversationKey(clientPubkey))
        val event = transportKey.sign(
            UnsignedEvent(
                kind = Nip46.KIND,
                createdAt = createdAt,
                tags = listOf(listOf("p", clientPubkey)),
                content = content,
            ),
        )
        client.publish(event)
    }
}
