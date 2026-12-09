package dev.forgesworn.skative.protocol

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip46ClientTest {

    private val relays = listOf("wss://relay.trotters.cc")

    /** A relay socket that cannot be reached at all: every method fails. */
    private class UnreachableTransport : RelayTransport {
        override val incoming: Flow<String> = emptyFlow()
        override suspend fun connect(): Unit = throw IOException("no route to host")
        override suspend fun send(text: String): Unit = throw IOException("no route to host")
        override suspend fun close() = Unit
    }

    /** Wraps a transport so a test can see whether it was closed, and can make `send` fail selectively. */
    private class TrackingTransport(
        private val delegate: RelayTransport,
        private val failSend: (String) -> Boolean = { false },
    ) : RelayTransport by delegate {
        var closed: Boolean = false
        override suspend fun send(text: String) {
            if (failSend(text)) throw IOException("send failed")
            delegate.send(text)
        }
        override suspend fun close() {
            closed = true
            delegate.close()
        }
    }

    @Test
    fun `bunker pairing learns the user pubkey and reports connected`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope, expectedSecret = "s3cr3t-value")
        bunker.start()

        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val userPubkey = client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)

        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertEquals(
            Nip46State.Connected(bunker.transportKey.pubkeyHex, bunker.identityKey.pubkeyHex),
            client.state.value,
        )
        assertEquals(
            listOf(Nip46.METHOD_CONNECT, Nip46.METHOD_GET_PUBLIC_KEY),
            bunker.requests().map { it.method },
        )
        // The connect request carries the signer pubkey, the secret and the perms.
        val connect = bunker.requests().first()
        assertEquals(bunker.transportKey.pubkeyHex, connect.params[0])
        assertEquals("s3cr3t-value", connect.params[1])
        assertTrue(connect.params[2].contains("sign_event:30580"))
    }

    @Test
    fun `a bunker that does not echo the secret is refused`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope, expectedSecret = "the-real-secret")
        bunker.start()

        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        assertFailsWith<Nip46Exception> {
            client.connectToBunker(
                Nip46.BunkerUri(bunker.transportKey.pubkeyHex, relays, "a-different-secret"),
                timeoutMillis = 5_000,
            )
        }
    }

    @Test
    fun `nostrconnect pairing accepts the connect response carrying the secret`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val uri = client.beginNostrConnect(secret = "pairing-secret-1")
        assertTrue(uri.toUri().startsWith("nostrconnect://${client.clientKey.pubkeyHex}?"))

        // The bunker scans the QR and answers it.
        bunker.answerNostrConnect(uri)

        val userPubkey = client.awaitNostrConnect(timeoutMillis = 5_000)
        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertEquals(bunker.transportKey.pubkeyHex, client.remoteSignerPubkey)
    }

    @Test
    fun `a nostrconnect response with the wrong secret does not pair`() = runTest {
        val relay = InMemoryRelay()
        val impostor = FakeBunker(relay, backgroundScope)
        impostor.start()

        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val uri = client.beginNostrConnect(secret = "the-real-secret")
        impostor.answerNostrConnect(uri.copy(secret = "guessed-wrong"))

        assertFailsWith<Nip46Exception> { client.awaitNostrConnect(timeoutMillis = 500) }
    }

    @Test
    fun `a late answer to an earlier pairing attempt logs as stale, not as a wrong secret`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val first = client.beginNostrConnect(secret = "first-attempt")
        client.beginNostrConnect(secret = "second-attempt")
        bunker.answerNostrConnect(first)

        assertEquals(Nip46State.Connecting, client.state.value)
        assertTrue(drops.contains("stale pairing reply"), "expected a 'stale pairing reply' drop, got: $drops")
        assertTrue(!drops.contains("wrong secret"), "a stale reply must not read as a wrong secret: $drops")
    }

    @Test
    fun `a second correct pairing answer logs as a duplicate`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val uri = client.beginNostrConnect(secret = "the-real-secret")
        bunker.answerNostrConnect(uri)
        bunker.answerNostrConnect(uri)

        assertEquals(bunker.identityKey.pubkeyHex, client.awaitNostrConnect(timeoutMillis = 5_000))
        assertTrue(drops.contains("duplicate response"), "expected a 'duplicate response' drop, got: $drops")
        assertTrue(!drops.contains("wrong secret"), "got: $drops")
    }

    @Test
    fun `an old session's reply replayed to a retried pairing logs as a duplicate, not a wrong secret`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val now = System.currentTimeMillis() / 1000
        val uri = client.beginNostrConnect(secret = "this-attempt", nowSeconds = now)
        // The first attempt's answer, stamped before this QR was shown and
        // handed over again by the relay's last-minute replay. This client
        // never heard of that secret, but nobody can guess at a QR that did
        // not exist yet.
        bunker.answerNostrConnect(uri.copy(secret = "last-attempt"), createdAt = now - 20)

        assertEquals(Nip46State.Connecting, client.state.value)
        assertTrue(drops.contains("duplicate response"), "expected a 'duplicate response' drop, got: $drops")
        assertTrue(!drops.contains("wrong secret"), "got: $drops")
    }

    @Test
    fun `a wrong-secret response is refused, leaves the pairing waiting, and logs the drop`() = runTest {
        val relay = InMemoryRelay()
        val impostor = FakeBunker(relay, backgroundScope)
        impostor.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val uri = client.beginNostrConnect(secret = "the-real-secret")
        impostor.answerNostrConnect(uri.copy(secret = "guessed-wrong"))

        // Still pending -- a second, correct answer must be able to complete
        // it -- and the timeout is what finally reports failure, not the
        // wrong-secret event itself, which is silently (but audibly, via
        // onDrop) refused rather than treated as a failed pairing.
        assertEquals(Nip46State.Connecting, client.state.value)
        assertTrue(drops.contains("wrong secret"), "expected a 'wrong secret' drop, got: $drops")
        assertTrue(client.state.value !is Nip46State.Connected)

        impostor.answerNostrConnect(uri)
        val userPubkey = client.awaitNostrConnect(timeoutMillis = 5_000)
        assertEquals(impostor.identityKey.pubkeyHex, userPubkey)
    }

    @Test
    fun `a decrypt failure is logged and does not disturb a pending pairing`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val uri = client.beginNostrConnect(secret = "pairing-secret-2")

        // Garbage content under a real signature: not decryptable as NIP-44
        // from any key, which is what a corrupted relay frame looks like.
        val junk = KeyGen.randomSigner().signBlocking(
            UnsignedEvent(
                kind = Nip46.KIND,
                createdAt = System.currentTimeMillis() / 1000,
                tags = listOf(listOf("p", client.nostrConnectUri().clientPubkey)),
                content = "not nip44 at all",
            ),
        )
        relay.inject(junk)

        bunker.answerNostrConnect(uri)
        val userPubkey = client.awaitNostrConnect(timeoutMillis = 5_000)

        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertTrue(drops.contains("decrypt failed"), "expected a 'decrypt failed' drop, got: $drops")
    }

    @Test
    fun `a signer that answers on the second relay only still completes the pairing`() = runTest {
        val relayA = InMemoryRelay()
        val relayB = InMemoryRelay()
        // The bunker only ever connects to the second relay -- standing in
        // for My Signet walking its own relay candidates in order and
        // succeeding on one that is not the first.
        val bunker = FakeBunker(relayB, backgroundScope)
        bunker.start()

        val client = Nip46Client(
            relayClients = listOf(
                RelayClient(relayA.newTransport(), backgroundScope),
                RelayClient(relayB.newTransport(), backgroundScope),
            ),
            relays = listOf("wss://relay-a.example", "wss://relay-b.example"),
        )
        val uri = client.beginNostrConnect(secret = "second-relay-secret")
        assertTrue(uri.relays.containsAll(listOf("wss://relay-a.example", "wss://relay-b.example")))

        bunker.answerNostrConnect(uri)

        val userPubkey = client.awaitNostrConnect(timeoutMillis = 5_000)
        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertEquals(bunker.transportKey.pubkeyHex, client.remoteSignerPubkey)
    }

    @Test
    fun `sign_event returns an event signed by the bunker key`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        val signer = client.asSigner()
        assertEquals(bunker.identityKey.pubkeyHex, signer.pubkeyHex)

        val unsigned = UnsignedEvent(
            kind = 30580,
            createdAt = 1_700_000_000,
            tags = listOf(listOf("d", "claim-1"), listOf("sport", "skate")),
            content = "first kickflip",
        )
        val event = signer.sign(unsigned)

        assertTrue(event.verify())
        assertEquals(bunker.identityKey.pubkeyHex, event.pubkey)
        assertEquals(unsigned.id(bunker.identityKey.pubkeyHex), event.id)
        assertEquals(unsigned.tags, event.tags)
    }

    @Test
    fun `a signer holding the key it names passes the key proof`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        client.asSigner().proveKey()

        val asked = bunker.requests().last()
        assertEquals(Nip46.METHOD_SIGN_EVENT, asked.method)
        assertTrue(asked.params[0].contains("\"kind\":${Nip46.KEY_PROOF_KIND}"))
    }

    @Test
    fun `a bunker claiming somebody else's pubkey fails the key proof`() = runTest {
        val relay = InMemoryRelay()
        val victim = KeyGen.randomSigner()
        val bunker = FakeBunker(relay, backgroundScope, claimedPubkey = victim.pubkeyHex)
        bunker.start()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        // The claim alone goes through: get_public_key is only the signer's word.
        assertEquals(victim.pubkeyHex, client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000))

        assertFailsWith<Nip46Exception> { client.asSigner().proveKey() }
    }

    @Test
    fun `a get_public_key answer that is not a pubkey fails the pairing`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope, claimedPubkey = "not-a-key")
        bunker.start()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)

        val failure = assertFailsWith<Nip46Exception> {
            client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)
        }
        assertEquals(Nip46Client.NOT_A_PUBKEY, failure.message)
        assertEquals(Nip46State.Failed(Nip46Client.NOT_A_PUBKEY), client.state.value)
        assertNull(client.userPubkey)
    }

    @Test
    fun `an upper-case pubkey from get_public_key is taken in lower case`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.claimedPubkey = bunker.identityKey.pubkeyHex.uppercase()
        bunker.start()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)

        assertEquals(bunker.identityKey.pubkeyHex, client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000))
    }

    /**
     * 2026-10-03: My Signet holds a profile update for the rider to approve.
     * A signer that gave up at thirty seconds asked again under a new id, so
     * the approval the rider gave answered a request nobody was waiting for.
     */
    @Test
    fun `a sign My Signet holds for a minute before the rider approves still completes`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val signer = connected(relay, bunker, backgroundScope).asSigner()
        bunker.holdSignMillis = 60_000
        val startedAt = currentTime

        val event = signer.sign(UnsignedEvent(kind = 0, createdAt = 1_700_000_000, content = "{\"name\":\"Throwaway\"}"))

        assertTrue(event.verify())
        assertEquals(bunker.identityKey.pubkeyHex, event.pubkey)
        assertTrue(currentTime - startedAt >= 60_000, "answered after the hold, not before it")
        assertEquals(1, bunker.requests().count { it.method == Nip46.METHOD_SIGN_EVENT }, "asked once, not again")
    }

    /**
     * A log out or a new pairing stops the session its sign is waiting on.
     * The sign has to end there and then, not after its whole three minutes
     * on a session nothing can answer on.
     */
    @Test
    fun `stopping a session ends the sign waiting on it at once, not after its timeout`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)
        bunker.holdSignMillis = 3_600_000
        val startedAt = currentTime

        val outcome = async {
            runCatching { client.asSigner().sign(UnsignedEvent(kind = 0, createdAt = 1_700_000_000, content = "{}")) }
        }
        delay(5_000)
        assertFalse(outcome.isCompleted, "the sign is out")
        client.stop()

        val failure = outcome.await().exceptionOrNull()
        assertTrue(failure is Nip46Exception && failure !is Nip46Timeout, "closed, not timed out: $failure")
        assertTrue(currentTime - startedAt < Nip46Client.APPROVAL_TIMEOUT_MS, "ended by the stop, not by the wait running out")
    }

    @Test
    fun `a bunker that returns an event other than the one asked for is refused`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        // A properly signed, properly verifying event -- for a claim the rider
        // never made. Only the id, recomputed over what was actually asked
        // for, catches this.
        bunker.tamperTemplate = { template ->
            template.copy(tags = template.tags.map { if (it[0] == "d") listOf("d", "not-my-claim") else it })
        }
        val unsigned = UnsignedEvent(
            kind = 30580,
            createdAt = 1_700_000_000,
            tags = listOf(listOf("d", "claim-1"), listOf("sport", "skate")),
            content = "first kickflip",
        )

        val failure = assertFailsWith<Nip46Exception> { client.signEvent(unsigned, timeoutMillis = 5_000) }
        assertTrue(failure.message!!.contains("not the one requested"))
    }

    @Test
    fun `a signer that never answers is a timeout, told apart from a refusal`() = runTest {
        val relay = InMemoryRelay()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val nobody = Nip46.BunkerUri(remoteSignerPubkey = KeyGen.randomSigner().pubkeyHex, relays = relays, secret = null)

        val failure = assertFailsWith<Nip46Exception> { client.connectToBunker(nobody, timeoutMillis = 500) }

        assertTrue(failure is Nip46Timeout, "silence says the signer is not there: ${failure.message}")
    }

    @Test
    fun `a refusal is not a timeout`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)
        bunker.refuseWith = "no"

        val failure = assertFailsWith<Nip46Exception> {
            client.signEvent(UnsignedEvent(kind = 1, createdAt = 1_700_000_000), timeoutMillis = 5_000)
        }

        assertTrue(failure !is Nip46Timeout)
    }

    @Test
    fun `a bunker that moves the timestamp is refused`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        bunker.tamperTemplate = { template -> template.copy(createdAt = template.createdAt + 86_400) }

        assertFailsWith<Nip46Exception> {
            client.signEvent(
                UnsignedEvent(kind = 30580, createdAt = 1_700_000_000, tags = listOf(listOf("d", "c"))),
                timeoutMillis = 5_000,
            )
        }
    }

    @Test
    fun `nip44 through the bunker interoperates with a local signer`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val signer = connected(relay, bunker, backgroundScope).asSigner()

        val friend = KeyGen.randomSigner()
        val ciphertext = signer.nip44Encrypt(friend.pubkeyHex, "meet at the ledge")
        assertEquals("meet at the ledge", friend.nip44Decrypt(signer.pubkeyHex, ciphertext))

        val back = friend.nip44Encrypt(signer.pubkeyHex, "on my way")
        assertEquals("on my way", signer.nip44Decrypt(friend.pubkeyHex, back))
    }

    @Test
    fun `ping answers pong`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        assertEquals("pong", connected(relay, bunker, backgroundScope).ping(timeoutMillis = 5_000))
    }

    @Test
    fun `a refusal surfaces as an exception, not a silent failure`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        bunker.refuseWith = "user rejected"
        val failure = assertFailsWith<Nip46Exception> {
            client.signEvent(UnsignedEvent(kind = 1, content = "no"), timeoutMillis = 5_000)
        }
        assertTrue(failure.message!!.contains("user rejected"))
    }

    @Test
    fun `a silent bunker times out per request`() = runTest {
        val relay = InMemoryRelay()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        client.start()
        // Nobody is listening on this pubkey.
        val nowhere = Nip46.BunkerUri(KeyGen.randomSigner().pubkeyHex, relays)
        assertFailsWith<Nip46Exception> { client.connectToBunker(nowhere, timeoutMillis = 300) }
    }

    @Test
    fun `an auth_url response keeps the request pending and is surfaced`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope, authUrl = "https://signer.example/auth?x=1")
        bunker.start()

        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val userPubkey = client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)

        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertNotNull(bunker.requests().firstOrNull())
    }

    @Test
    fun `requests are refused before a signer is paired`() = runTest {
        val relay = InMemoryRelay()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        client.start()
        assertFailsWith<Nip46Exception> { client.ping(timeoutMillis = 500) }
        assertFailsWith<Nip46Exception> { client.asSigner() }
        assertFailsWith<Nip46Exception> { client.awaitNostrConnect(timeoutMillis = 100) }
    }

    @Test
    fun `an auth_url from a key we are not paired with never reaches the screen`() = runTest {
        // Kind 24133 addressed to this client can be published by anyone on the
        // relay. An auth_url is an instruction to the rider to go and log in
        // somewhere, so a stranger being able to put one on the pairing screen
        // is a phishing link with the app's own framing round it.
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        injectAuthChallenge(relay, client, KeyGen.randomSigner(), "https://phish.example/login")

        assertNull(withTimeoutOrNull(500) { client.authUrl.first { it != null } })
    }

    @Test
    fun `a stranger cannot clear a challenge the paired signer put up`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = connected(relay, bunker, backgroundScope)

        bunker.authUrl = "https://signer.example/auth?x=1"
        bunker.silentAfterChallenge = true
        val asking = backgroundScope.launch { runCatching { client.ping(timeoutMillis = 5_000) } }

        assertEquals(
            "https://signer.example/auth?x=1",
            withTimeoutOrNull(2_000) { client.authUrl.first { it != null } },
        )

        // A third key answering the same request must neither complete it nor
        // take the rider's genuine challenge off the screen.
        injectAuthChallenge(relay, client, KeyGen.randomSigner(), null)
        withTimeoutOrNull(300) { client.authUrl.first { it == null } }
        assertEquals("https://signer.example/auth?x=1", client.authUrl.value)
        asking.cancel()
    }

    /**
     * Publishes a 24133 to [client] from [author]: an auth challenge when
     * [url] is given, otherwise an ordinary result, which is what a stranger
     * would send to clear one.
     */
    private fun injectAuthChallenge(
        relay: InMemoryRelay,
        client: Nip46Client,
        author: LocalSigner,
        url: String?,
    ) {
        val clientPubkey = client.nostrConnectUri().clientPubkey
        val response = if (url != null) {
            Nip46.Response(Nip46.randomId(), result = Nip46.RESULT_AUTH_URL, error = url)
        } else {
            Nip46.Response(Nip46.randomId(), result = "pong")
        }
        val content = Nip44.encrypt(response.encode(), author.conversationKey(clientPubkey))
        relay.inject(
            author.signBlocking(
                UnsignedEvent(
                    kind = Nip46.KIND,
                    createdAt = System.currentTimeMillis() / 1000,
                    tags = listOf(listOf("p", clientPubkey)),
                    content = content,
                ),
            ),
        )
    }

    private suspend fun connected(
        relay: InMemoryRelay,
        bunker: FakeBunker,
        scope: kotlinx.coroutines.CoroutineScope,
    ): Nip46Client {
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), scope)), relays = relays)
        client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)
        return client
    }

    @Test
    fun `every relay failing to connect fails immediately rather than waiting out the pairing timeout`() = runTest {
        val client = Nip46Client(
            relayClients = listOf(RelayClient(UnreachableTransport(), backgroundScope)),
            relays = relays,
        )
        val failure = assertFailsWith<Nip46Exception> { client.start() }
        assertTrue(
            failure.message!!.contains("could not reach any relay"),
            "expected the network-unreachable reason, got: ${failure.message}",
        )
        assertEquals(Nip46State.Failed(failure.message!!), client.state.value)
    }

    @Test
    fun `a bunker pairing over relays that all fail to connect fails immediately`() = runTest {
        val client = Nip46Client(
            relayClients = listOf(RelayClient(UnreachableTransport(), backgroundScope)),
            relays = relays,
        )
        val failure = assertFailsWith<Nip46Exception> {
            client.connectToBunker(Nip46.BunkerUri(KeyGen.randomSigner().pubkeyHex, relays), timeoutMillis = 5_000)
        }
        assertTrue(failure.message!!.contains("could not reach any relay"))
    }

    @Test
    fun `a request that cannot be sent on any relay fails immediately, not after the request timeout`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        // Pairs normally first -- the connect and get_public_key requests go
        // out fine -- then the socket starts refusing to send, standing in
        // for a connection that died after pairing completed.
        var sendsFail = false
        val transport = TrackingTransport(relay.newTransport(), failSend = { sendsFail && it.startsWith("[\"EVENT\"") })
        val client = Nip46Client(relayClients = listOf(RelayClient(transport, backgroundScope)), relays = relays)
        client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)

        sendsFail = true
        val failure = assertFailsWith<Nip46Exception> { client.ping(timeoutMillis = 30_000) }
        assertTrue(
            failure.message!!.contains("could not send the request"),
            "expected an unsent-request failure, not a timeout message; got: ${failure.message}",
        )
    }

    @Test
    fun `stop closes every relay client it owns`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val transport = TrackingTransport(relay.newTransport())
        val client = Nip46Client(relayClients = listOf(RelayClient(transport, backgroundScope)), relays = relays)
        client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)

        assertFalse(transport.closed, "must not be closed while the session is in use")
        client.stop()
        assertTrue(transport.closed, "stop() must close the relay client, or a superseded/cancelled/failed pairing leaks its socket")
    }

    @Test
    fun `a duplicate delivery of the same response is handled once`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()
        val client = Nip46Client(relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)), relays = relays)
        val userPubkey = client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)
        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)

        // The exact same response event, delivered a second time -- standing
        // in for the identical answer also landing on a second relay per the
        // class kdoc ("a duplicate on a second relay is a no-op"). Must not
        // throw, must not disturb the session that is already connected.
        relay.inject(relay.events().last())

        assertEquals(Nip46State.Connected(bunker.transportKey.pubkeyHex, bunker.identityKey.pubkeyHex), client.state.value)
        assertEquals(bunker.identityKey.pubkeyHex, client.userPubkey)
    }

    @Test
    fun `a relay that never acks a publish does not delay a response that already arrived on another`() = runTest {
        val relayA = InMemoryRelay()
        val relayB = InMemoryRelay()
        // Never sends an OK for anything published to it -- the half-open
        // socket: the event still gets through (InMemoryRelay fans out
        // regardless of dropOks), but RelayClient.publish would otherwise
        // sit waiting for an ack that is never coming.
        val relayC = InMemoryRelay(dropOks = true)
        val bunker = FakeBunker(relayB, backgroundScope)
        bunker.start()

        val client = Nip46Client(
            relayClients = listOf(
                RelayClient(relayA.newTransport(), backgroundScope),
                RelayClient(relayB.newTransport(), backgroundScope),
                RelayClient(relayC.newTransport(), backgroundScope),
            ),
            relays = listOf("wss://relay-a.example", "wss://relay-b.example", "wss://relay-c.example"),
        )

        val before = currentTime
        val userPubkey = client.connectToBunker(
            bunker.bunkerUri(listOf("wss://relay-a.example", "wss://relay-b.example", "wss://relay-c.example")),
            timeoutMillis = 30_000,
        )

        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        // Two requests (connect, get_public_key) each waiting out relay C's
        // 30s publish ack before even looking at the answer would put this
        // well past 30s of virtual time; the signer in fact answers almost
        // immediately over relay B.
        assertTrue(
            currentTime - before < 5_000,
            "expected the hung relay's publish wait to be abandoned once the answer arrived, took ${currentTime - before}ms",
        )
    }

    @Test
    fun `every relay failing or rejecting the send fails immediately, not after the request timeout`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        var sendsFail = false
        val transports = List(3) {
            TrackingTransport(relay.newTransport(), failSend = { sendsFail && it.startsWith("[\"EVENT\"") })
        }
        val client = Nip46Client(relayClients = transports.map { RelayClient(it, backgroundScope) }, relays = relays)
        client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)

        sendsFail = true
        val before = currentTime
        val failure = assertFailsWith<Nip46Exception> { client.ping(timeoutMillis = 30_000) }
        assertTrue(
            failure.message!!.contains("could not send the request"),
            "expected an unsent-request failure, not a timeout message; got: ${failure.message}",
        )
        assertTrue(
            currentTime - before < 1_000,
            "expected an immediate failure rather than waiting out the request timeout, took ${currentTime - before}ms",
        )
    }

    @Test
    fun `a duplicate response for an already-finished request logs as a duplicate, not an unknown id`() = runTest {
        val relay = InMemoryRelay()
        val bunker = FakeBunker(relay, backgroundScope)
        bunker.start()

        val drops = mutableListOf<String>()
        val client = Nip46Client(
            relayClients = listOf(RelayClient(relay.newTransport(), backgroundScope)),
            relays = relays,
            onDrop = { reason -> drops.add(reason) },
        )
        val userPubkey = client.connectToBunker(bunker.bunkerUri(relays), timeoutMillis = 5_000)
        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)

        // The exact same response event the bunker already sent, delivered a
        // second time -- e.g. the same signer also reachable on a second
        // relay. The request it answers has already completed and been
        // removed from `pending`, so this must read as an expected
        // duplicate, not a stray "unknown request id".
        relay.inject(relay.events().last())
        // Delivery runs on the relay client's own pump coroutine; a plain
        // `advanceUntilIdle()` here does not give it a turn (nothing is
        // suspended on it), so the wait is driven by actually yielding
        // until the drop lands, bounded so a real regression still fails
        // the test rather than hanging it.
        withTimeoutOrNull(1_000) { while (drops.isEmpty()) yield() }

        assertTrue(
            drops.contains("duplicate response"),
            "expected a 'duplicate response' drop, got: $drops",
        )
        assertFalse(drops.contains("unknown request id"))
    }

    @Test
    fun `the same nostrconnect answer arriving on two relays at once still pairs exactly once`() = runTest {
        val relayA = InMemoryRelay()
        val relayB = InMemoryRelay()
        val bunker = FakeBunker(relayA, backgroundScope)
        bunker.start()

        val client = Nip46Client(
            relayClients = listOf(
                RelayClient(relayA.newTransport(), backgroundScope),
                RelayClient(relayB.newTransport(), backgroundScope),
            ),
            relays = listOf("wss://relay-a.example", "wss://relay-b.example"),
        )
        val uri = client.beginNostrConnect(secret = "dup-secret")

        bunker.answerNostrConnect(uri)
        // The identical connect-echo, also seen on the other relay -- e.g. a
        // signer that is itself connected to both and broadcasts to both.
        relayB.inject(relayA.events().last())

        val userPubkey = client.awaitNostrConnect(timeoutMillis = 5_000)
        assertEquals(bunker.identityKey.pubkeyHex, userPubkey)
        assertEquals(bunker.transportKey.pubkeyHex, client.remoteSignerPubkey)
    }
}
