package dev.forgesworn.skative.identity

import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.protocol.ClientMessage
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip44
import dev.forgesworn.skative.protocol.Nip46
import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.RelayClient
import dev.forgesworn.skative.protocol.RelayMessage
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.encode
import dev.forgesworn.skative.protocol.parseClientMessage
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * [SignetPairingCoordinator] is what makes a pairing survive the Identity
 * screen closing: it runs on the app's own scope, not a `ViewModel`'s, so a
 * signer that answers after the rider has already left still gets attached.
 *
 * Real time, real threads (`runBlocking`, not `runTest`) -- same reason as
 * [dev.forgesworn.skative.net.RelayPoolTest]: the coordinator's own wait has
 * a 180s timeout race running underneath it, and a virtual clock advanced to
 * drain that race is indistinguishable from one advanced because the chain
 * never completed at all.
 */
class SignetPairingCoordinatorTest {

    /**
     * A minimal stand-in for My Signet: answers the unsolicited nostrconnect
     * `connect` (echoing the secret) and the `get_public_key` that follows.
     * Deliberately not the full [dev.forgesworn.skative.protocol.Nip46Client]
     * machinery -- this only needs to prove the coordinator, not the wire
     * format again.
     *
     * Polls for the `get_public_key` request rather than keeping a live
     * subscription open: [FakeRelayServer], unlike the protocol module's own
     * `InMemoryRelay`, does not fan a real client's `publish` out live to
     * another client's already-open subscription (it is built for
     * [dev.forgesworn.skative.net.RelayPoolTest], where only test-injected
     * events need live delivery). A fresh `query` still sees it, because
     * `publish` does store the event for backlog matching -- so polling with
     * `query` is the correct way to stand in for a live listener here.
     */
    private class FakeSigner(
        private val server: FakeRelayServer,
        private val scope: CoroutineScope,
        val transportKey: LocalSigner = KeyGen.randomSigner(),
        val identityKey: LocalSigner = KeyGen.randomSigner(),
        /** What `get_public_key` answers, when not [identityKey]: a signer claiming somebody else. */
        val claimedPubkey: String? = null,
    ) {
        private val client = RelayClient(server.newTransport(), scope)

        suspend fun start() {
            client.connect()
        }

        fun answerNostrConnect(uri: Nip46.NostrConnectUri) {
            inject(uri.clientPubkey, Nip46.Response(Nip46.randomId(), result = uri.secret))
            scope.launch { answerGetPublicKeyWhenAsked() }
        }

        /** Answers a `bunker://` session the client opens: its `connect`, then `get_public_key`. */
        fun answerBunker() {
            scope.launch { answerGetPublicKeyWhenAsked() }
        }

        /** Requests already answered, so a re-poll does not answer one twice. */
        private val answered = mutableSetOf<String>()

        private suspend fun answerGetPublicKeyWhenAsked() {
            // Filtered by *this signer's own* transport key, not the client's
            // (which is shared -- see IdentityStore.transportSigner): a
            // get_public_key request is p-tagged with the remote signer's
            // key it was addressed to, so two independent FakeSigners never
            // see each other's requests even though every attempt signs with
            // the same client key.
            val filter = Filter(kinds = listOf(Nip46.KIND), tags = mapOf("p" to listOf(transportKey.pubkeyHex)))
            repeat(150) {
                for (event in client.query(listOf(filter), timeoutMillis = 500)) {
                    val plaintext = runCatching {
                        Nip44.decrypt(event.content, transportKey.conversationKey(event.pubkey))
                    }.getOrNull() ?: continue
                    val request = Nip46.parseRequest(plaintext) ?: continue
                    if (!answered.add(request.id)) continue
                    if (request.method == Nip46.METHOD_CONNECT) {
                        inject(event.pubkey, Nip46.Response(request.id, result = "ack"))
                    }
                    if (request.method == Nip46.METHOD_GET_PUBLIC_KEY) {
                        inject(event.pubkey, Nip46.Response(request.id, result = claimedPubkey ?: identityKey.pubkeyHex))
                    }
                    // The pairing's proof of key: signed with the key this
                    // signer really holds, whatever it claimed above.
                    if (request.method == Nip46.METHOD_SIGN_EVENT) {
                        val asked = UnsignedEvent.fromJson(
                            kotlinx.serialization.json.Json.parseToJsonElement(request.params[0])
                                as kotlinx.serialization.json.JsonObject,
                        )
                        // Only the proof: any other sign is the test's to answer.
                        if (asked.kind != Nip46.KEY_PROOF_KIND) continue
                        val signed = identityKey.signBlocking(asked)
                        inject(event.pubkey, Nip46.Response(request.id, result = signed.toCompactJson()))
                        return
                    }
                }
                delay(20)
            }
        }

        private fun inject(clientPubkey: String, response: Nip46.Response) {
            val content = Nip44.encrypt(response.encode(), transportKey.conversationKey(clientPubkey))
            val event = transportKey.signBlocking(
                UnsignedEvent(
                    kind = Nip46.KIND,
                    createdAt = System.currentTimeMillis() / 1000,
                    tags = listOf(listOf("p", clientPubkey)),
                    content = content,
                ),
            )
            server.inject(event)
        }
    }

    /** Wraps a transport so a test can tell whether the coordinator closed it. */
    private class TrackingTransport(private val delegate: RelayTransport) : RelayTransport by delegate {
        @Volatile var closed: Boolean = false

        override suspend fun close() {
            closed = true
            delegate.close()
        }
    }

    /** A relay nobody can reach -- every method fails the way a dead socket would. */
    private class UnreachableTransport : RelayTransport {
        override val incoming: Flow<String> = emptyFlow()
        override suspend fun connect(): Unit = throw IOException("no route to host")
        override suspend fun send(text: String): Unit = throw IOException("no route to host")
        override suspend fun close() = Unit
    }

    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun coordinatorWith(
        server: FakeRelayServer,
        appScope: CoroutineScope,
        transports: CopyOnWriteArrayList<TrackingTransport> = CopyOnWriteArrayList(),
    ): Pair<SignetPairingCoordinator, SignerProvider> {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { url ->
                TrackingTransport(server.newTransport()).also { transports.add(it) }
            },
        )
        return coordinator to signers
    }

    private suspend fun awaitUri(coordinator: SignetPairingCoordinator): String = withTimeout(2_000) {
        var waiting: PairingState.Waiting? = null
        while (waiting?.uri == null) {
            (coordinator.state.value as? PairingState.Waiting)?.let { waiting = it }
            delay(10)
        }
        waiting!!.uri!!
    }

    @Test
    fun `a signer that answers after the view model is cleared still attaches`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)
        val signer = FakeSigner(server, appScope)
        signer.start()

        // Stands in for IdentityViewModel's viewModelScope: mirrors the
        // coordinator's state and does nothing else. Recorded into a plain
        // list (not just "cancelled = true") so the test can prove the
        // mirror actually stopped moving once cancelled, rather than merely
        // calling cancel() on a scope nothing else checks.
        val screenScope = CoroutineScope(SupervisorJob())
        val mirrored = CopyOnWriteArrayList<PairingState>()
        screenScope.launch { coordinator.state.collect { mirrored.add(it) } }

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uri = awaitUri(coordinator)

        screenScope.cancel()
        // Let the cancellation actually land before the signer answers --
        // otherwise a slow-to-cancel scope could still observe the next
        // emission and this test would prove nothing about the cancel.
        withTimeout(2_000) { screenScope.coroutineContext[kotlinx.coroutines.Job]?.join() }
        val seenAtCancel = mirrored.toList()

        signer.answerNostrConnect(Nip46.parseNostrConnectUri(uri) ?: error("bad uri"))

        withTimeout(10_000) {
            while (coordinator.state.value !is PairingState.Connected) delay(20)
        }

        assertEquals(true, signers.loggedIn, "the signer switch must happen even though the screen is gone")
        assertEquals(signer.identityKey.pubkeyHex, signers.activePubkey.value)
        // The screen's own mirror must not have kept moving after it was
        // cancelled: this is what makes the test about screenScope actually
        // being cancelled, rather than a no-op call nothing depends on.
        assertEquals(seenAtCancel, mirrored.toList(), "the cancelled screen scope must not have observed the later Connected emission")
        assertTrue(seenAtCancel.none { it is PairingState.Connected })

        appScope.cancel()
    }

    /**
     * Device acceptance 2026-09-29, bug 1: on Android 17 the system destroys
     * a backgrounded app's TCP sockets a few seconds after the rider switches
     * to My Signet ("Destroyed live tcp sockets for uids"), so the socket
     * waiting for the answer was gone before My Signet sent it. The answer
     * sat on the relay and the pairing timed out with "no signer answered
     * the pairing QR". The pairing has to open a new socket and ask again.
     */
    @Test
    fun `a pairing whose socket died while the rider was in My Signet still completes`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uri = awaitUri(coordinator)
        val before = server.connections

        // The rider is in My Signet; the OS kills Skative's sockets.
        server.dropConnections()

        // My Signet answers while nothing of Skative's is listening.
        val signer = FakeSigner(server, appScope)
        signer.start()
        signer.answerNostrConnect(Nip46.parseNostrConnectUri(uri) ?: error("bad uri"))

        withTimeout(15_000) {
            while (coordinator.state.value !is PairingState.Connected) delay(20)
        }
        assertEquals(signer.identityKey.pubkeyHex, signers.activePubkey.value)
        assertTrue(server.connections > before + 1, "the pairing must have opened a new socket to hear the answer")

        appScope.cancel()
    }

    /**
     * Review 2026-12-08 H1: `get_public_key` is only the signer's word. A
     * signer answering a QR with a logged-out rider's pubkey used to open
     * that rider's scrapbook; it must now sign a challenge as that key first.
     */
    @Test
    fun `a QR signer claiming a pubkey it cannot sign for is refused`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)
        val victim = KeyGen.randomSigner()
        val impostor = FakeSigner(server, appScope, claimedPubkey = victim.pubkeyHex)
        impostor.start()

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uri = awaitUri(coordinator)
        impostor.answerNostrConnect(Nip46.parseNostrConnectUri(uri) ?: error("bad uri"))

        val failed = withTimeout(15_000) {
            var state = coordinator.state.value
            while (state !is PairingState.Failed) {
                assertTrue(state !is PairingState.Connected, "an unproven pubkey must never log in")
                delay(20)
                state = coordinator.state.value
            }
            state
        }
        assertEquals(SignetPairingCoordinator.KEY_NOT_PROVEN, failed.reason)
        assertEquals(false, signers.loggedIn)
        assertNull(signers.activePubkey.value)

        appScope.cancel()
    }

    @Test
    fun `a pasted bunker claiming a pubkey it cannot sign for is refused`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)
        val victim = KeyGen.randomSigner()
        val impostor = FakeSigner(server, appScope, claimedPubkey = victim.pubkeyHex)
        impostor.start()

        coordinator.connectBunker("bunker://${impostor.transportKey.pubkeyHex}?relay=wss%3A%2F%2Frelay.test")
        impostor.answerBunker()

        withTimeout(15_000) { while (coordinator.state.value !is PairingState.Failed) delay(20) }
        assertEquals(PairingState.Failed(SignetPairingCoordinator.KEY_NOT_PROVEN), coordinator.state.value)
        assertEquals(false, signers.loggedIn)

        appScope.cancel()
    }

    @Test
    fun `a pasted bunker that signs as the pubkey it names logs in`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.connectBunker("bunker://${signer.transportKey.pubkeyHex}?relay=wss%3A%2F%2Frelay.test")
        signer.answerBunker()

        withTimeout(15_000) { while (coordinator.state.value !is PairingState.Connected) delay(20) }
        assertEquals(signer.identityKey.pubkeyHex, signers.activePubkey.value)

        appScope.cancel()
    }

    @Test
    fun `cancel during Waiting goes to Idle and a later answer is ignored`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uri = awaitUri(coordinator)

        coordinator.cancel()
        assertEquals(PairingState.Idle, coordinator.state.value)

        // The signer answers anyway -- a phone that was mid-scan when the
        // rider backed out, say. It must change nothing.
        signer.answerNostrConnect(Nip46.parseNostrConnectUri(uri) ?: error("bad uri"))
        delay(500)

        assertEquals(PairingState.Idle, coordinator.state.value)
        assertEquals(false, signers.loggedIn)
        assertNull(signers.signetConnection.value)

        withTimeout(2_000) {
            while (transports.none { it.closed }) delay(10)
        }

        appScope.cancel()
    }

    @Test
    fun `cancel while the relay list is still resolving stops the pairing before it starts`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)

        // Stands in for IdentityViewModel.beginSignetPairing's DataStore
        // read: a suspend call that has not resolved yet when Cancel is
        // tapped. Before the fix, that read happened entirely outside the
        // coordinator, so Cancel had nothing to act on and the pairing
        // started anyway once the read finished.
        val relaysGate = CompletableDeferred<List<String>>()
        coordinator.beginQrPairing { relaysGate.await() }

        coordinator.cancel()
        assertEquals(PairingState.Idle, coordinator.state.value)

        relaysGate.complete(listOf("wss://relay.test"))
        delay(300)

        assertEquals(PairingState.Idle, coordinator.state.value, "cancel must win even though it beat the relay lookup")
        assertEquals(false, signers.loggedIn)
        assertTrue(transports.isEmpty(), "no relay socket should ever have been opened for a superseded attempt")

        appScope.cancel()
    }

    @Test
    fun `a second pairing supersedes the first -- only the second signer's answer counts`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signerA = FakeSigner(server, appScope)
        val signerB = FakeSigner(server, appScope)
        signerA.start()
        signerB.start()

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uriA = awaitUri(coordinator)

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uriB = awaitUri(coordinator)

        // A's transport is superseded and must be torn down even though A
        // never got an answer.
        withTimeout(2_000) { while (transports[0].closed.not()) delay(10) }

        signerA.answerNostrConnect(Nip46.parseNostrConnectUri(uriA) ?: error("bad uri"))
        delay(300)
        assertEquals(false, signers.loggedIn, "A's answer must be ignored -- it was superseded before it arrived")

        signerB.answerNostrConnect(Nip46.parseNostrConnectUri(uriB) ?: error("bad uri"))
        withTimeout(10_000) {
            while (coordinator.state.value !is PairingState.Connected) delay(20)
        }

        assertEquals(true, signers.loggedIn)
        assertEquals(signerB.identityKey.pubkeyHex, signers.activePubkey.value, "B's pubkey must win, not A's")

        appScope.cancel()
    }

    @Test
    fun `cancel racing a signer that has just answered never leaves the signer switched`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.beginQrPairing(listOf("wss://relay.test"))
        val uri = awaitUri(coordinator)

        // Kicked off back to back, with nothing awaited in between: the
        // signer's answer needs a relay round trip (connect ack, then
        // get_public_key) while cancel() is synchronous, so in practice
        // cancel always gets the coordinator's lock first -- but what this
        // test actually requires is that the outcome is never torn (logged
        // in while the screen thinks it is Idle), which the generation
        // check under the same lock as `useSignet` guarantees regardless of
        // who wins.
        signer.answerNostrConnect(Nip46.parseNostrConnectUri(uri) ?: error("bad uri"))
        coordinator.cancel()

        delay(1_000)

        val loggedIn = signers.loggedIn
        val state = coordinator.state.value
        val consistent = (loggedIn && state is PairingState.Connected) ||
            (!loggedIn && state is PairingState.Idle)
        assertTrue(consistent, "torn outcome: loggedIn=$loggedIn state=$state")
        // In practice cancel wins this race every time (see comment above).
        assertEquals(false, loggedIn, "a disconnect racing a just-returned pairing must not end up logged in")

        withTimeout(2_000) {
            while (transports.none { it.closed }) delay(10)
        }

        appScope.cancel()
    }

    @Test
    fun `every relay failing to connect fails fast with the network-unreachable reason`() = runBlocking {
        val appScope = scope()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { UnreachableTransport() },
        )

        coordinator.beginQrPairing(listOf("wss://unreachable.example"))

        val failed = withTimeout(3_000) {
            var result: PairingState.Failed? = null
            while (result == null) {
                (coordinator.state.value as? PairingState.Failed)?.let { result = it }
                delay(10)
            }
            result!!
        }

        assertTrue(
            failed.reason.contains("could not reach any relay", ignoreCase = true),
            "expected the network-unreachable reason, got: ${failed.reason}",
        )
        assertEquals(false, signers.loggedIn)

        appScope.cancel()
    }

    // ---- reconnecting a remembered pairing at boot (§45) ------------------

    private fun rememberedSigners(remotePubkey: String, endpointPubkey: String): SignerProvider {
        val kv = FakeKeyValueStore()
        IdentityStore(kv, FakeKeyVault()).rememberSignet(
            bunkerUri = "bunker://$endpointPubkey?relay=wss%3A%2F%2Frelay.test&secret=spent",
            remotePubkey = remotePubkey,
            endpointPubkey = endpointPubkey,
        )
        return SignerProvider(IdentityStore(kv, FakeKeyVault()))
    }

    /**
     * Device acceptance 2026-09-29, bug 3: Reconnect sent its request to a My
     * Signet that was not serving and changed nothing on screen. The attempt
     * has to be visible for as long as it is out, and stop being so when it
     * is given up.
     */
    @Test
    fun `a reconnect shows it is asking while My Signet stays quiet, and stops when cancelled`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val signers = rememberedSigners(KeyGen.randomSigner().pubkeyHex, KeyGen.randomSigner().pubkeyHex)
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
        )
        assertEquals(false, coordinator.reconnecting.value)

        coordinator.reconnect()
        assertEquals(true, coordinator.reconnecting.value, "a silent My Signet must not look like a dead button")
        delay(300)
        assertEquals(true, coordinator.reconnecting.value)

        coordinator.cancel()
        assertEquals(false, coordinator.reconnecting.value)
        appScope.cancel()
    }

    /**
     * 2026-10-03: a kind 0 My Signet held for the rider; every resume and
     * every Open My Signet tap reconnected, which threw away the session
     * waiting for its answer, and the job asked again under a new id. Six
     * approvals queued in My Signet for one profile, and the one the owner
     * approved was discarded as an unknown request id.
     */
    @Test
    fun `a reconnect leaves alone a session whose request My Signet is holding`() = runBlocking {
        val appScope = scope()
        val identityKey = KeyGen.randomSigner()
        val kv = FakeKeyValueStore()
        IdentityStore(kv, FakeKeyVault()).rememberSignet(
            bunkerUri = "bunker://${KeyGen.randomSigner().pubkeyHex}?relay=wss%3A%2F%2Frelay.test",
            remotePubkey = identityKey.pubkeyHex,
            endpointPubkey = KeyGen.randomSigner().pubkeyHex,
        )
        val signers = SignerProvider(IdentityStore(kv, FakeKeyVault()), answerWithinMillis = 50)
        val approved = CompletableDeferred<Unit>()
        val holding = object : dev.forgesworn.skative.protocol.Signer by identityKey {
            override suspend fun sign(unsigned: UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
                approved.await()
                return identityKey.sign(unsigned)
            }
        }
        assertTrue(signers.attachSession(holding))
        val drops = CopyOnWriteArrayList<String>()
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { UnreachableTransport() },
            onDrop = { drops.add(it) },
        )

        val signed = appScope.async { signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1)) }
        withTimeout(3_000) { while (signers.signetReachable.value) delay(10) }

        coordinator.reconnect()
        assertEquals(false, coordinator.reconnecting.value, "no new session while the old one waits on the rider")
        delay(200)
        assertTrue(drops.none { it.startsWith("reconnect") }, "nothing was tried: $drops")

        approved.complete(Unit)
        assertEquals(identityKey.pubkeyHex, withTimeout(3_000) { signed.await() }.pubkey)
        assertEquals(true, signers.signetReachable.value)

        appScope.cancel()
    }

    /** A coordinator over a remembered pairing, with a fake My Signet ready to answer a reconnect. */
    private class Rig(
        val appScope: CoroutineScope,
        val fake: FakeSigner,
        val signers: SignerProvider,
        val coordinator: SignetPairingCoordinator,
    ) {
        val drops = CopyOnWriteArrayList<String>()
    }

    private suspend fun rig(answerWithinMillis: Long): Rig {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val fake = FakeSigner(server, appScope)
        fake.start()
        val kv = FakeKeyValueStore()
        IdentityStore(kv, FakeKeyVault()).rememberSignet(
            bunkerUri = "bunker://${fake.transportKey.pubkeyHex}?relay=wss%3A%2F%2Frelay.test&secret=spent",
            remotePubkey = fake.identityKey.pubkeyHex,
            endpointPubkey = fake.transportKey.pubkeyHex,
        )
        val signers = SignerProvider(IdentityStore(kv, FakeKeyVault()), answerWithinMillis = answerWithinMillis)
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
        )
        return Rig(appScope, fake, signers, coordinator)
    }

    /** What Nip46Client does when My Signet never answers: [Nip46Timeout] after [afterMillis]. */
    private fun quietSigner(identityKey: LocalSigner, afterMillis: Long, release: CompletableDeferred<Unit>? = null) =
        object : dev.forgesworn.skative.protocol.Signer by identityKey {
            override suspend fun sign(unsigned: UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
                if (release != null) {
                    release.await()
                    return identityKey.sign(unsigned)
                }
                delay(afterMillis)
                throw dev.forgesworn.skative.protocol.Nip46Timeout("the signer did not answer 'sign_event'")
            }

            override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
                delay(100)
                throw dev.forgesworn.skative.protocol.Nip46Timeout("the signer did not answer 'nip44_decrypt'")
            }
        }

    /**
     * Another call on the session (a feed decrypt) times out and the session
     * reads as not reachable while a kind 0 sent just after it is a fraction
     * of the way into its own wait. A resume then must not replace the
     * session: the kind 0's answer would land on nothing.
     */
    @Test
    fun `a young sign is left alone when another call's timeout makes the session unreachable`() = runBlocking {
        val rig = rig(answerWithinMillis = 5_000)
        val release = CompletableDeferred<Unit>()
        val remote = quietSigner(rig.fake.identityKey, afterMillis = 0, release = release)
        val signers = rig.signers
        assertTrue(signers.attachSession(remote))
        val attached = signers.signer.value
        rig.fake.answerBunker() // a reconnect that was wrongly started would succeed and replace the session

        val decrypt = rig.appScope.async { runCatching { signers.requireSigner().nip44Decrypt("aa", "bb") } }
        delay(50)
        val signed = rig.appScope.async { signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1)) }
        withTimeout(3_000) { while (signers.signetReachable.value) delay(10) }
        assertTrue(decrypt.isCompleted)
        assertTrue(signers.signetHoldingRequest, "the sign is out, however young")

        rig.coordinator.reconnect()
        assertEquals(false, rig.coordinator.reconnecting.value, "no new session")
        delay(400)
        assertTrue(signers.signer.value === attached, "the session is the one the sign went out on")

        release.complete(Unit)
        assertEquals(rig.fake.identityKey.pubkeyHex, withTimeout(3_000) { signed.await() }.pubkey, "its late answer completes it")
        assertEquals(true, signers.signetReachable.value)
        assertEquals(0, signers.signsInFlightTotal)

        rig.appScope.cancel()
    }

    /**
     * A sign nobody answers: when its wait runs out the signer is still
     * unreachable and nothing else would try the pairing, so one reconnect is
     * nudged and, with My Signet answering again, replaces the session.
     */
    @Test
    fun `a held sign that runs out its wait nudges a reconnect that replaces the session`() = runBlocking {
        val rig = rig(answerWithinMillis = 100)
        val signers = rig.signers
        val remote = quietSigner(rig.fake.identityKey, afterMillis = 600)
        assertTrue(signers.attachSession(remote))
        val attached = signers.signer.value
        rig.fake.answerBunker()

        val signed = rig.appScope.async { runCatching { signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1)) } }
        withTimeout(3_000) { while (!signers.signetHoldingRequest || signers.signetReachable.value) delay(10) }
        rig.coordinator.reconnect()
        assertEquals(false, rig.coordinator.reconnecting.value, "held: left alone")
        assertTrue(signers.signer.value === attached)

        assertTrue(withTimeout(5_000) { signed.await() }.exceptionOrNull() is dev.forgesworn.skative.protocol.Nip46Timeout)
        withTimeout(10_000) { while (signers.signer.value === attached || !signers.signetReachable.value) delay(20) }
        assertEquals(0, signers.signsInFlightTotal)
        assertEquals(rig.fake.identityKey.pubkeyHex, signers.requireSigner().pubkeyHex)

        rig.appScope.cancel()
    }

    /**
     * Through the real client, so the cancel is the one the app makes: the
     * session is reconnected over a fake My Signet that never answers a sign,
     * and a log out or a new pairing closes it while the sign is held.
     */
    private suspend fun heldRealSign(rig: Rig): kotlinx.coroutines.Deferred<Result<dev.forgesworn.skative.protocol.NostrEvent>> {
        rig.fake.answerBunker()
        rig.coordinator.reconnect()
        withTimeout(10_000) { while (!rig.signers.signetReachable.value) delay(20) }
        val signed = rig.appScope.async { runCatching { rig.signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1)) } }
        withTimeout(5_000) { while (!rig.signers.signetAwaitingReply.value || rig.signers.signetReachable.value) delay(10) }
        assertTrue(rig.signers.signetHoldingRequest)
        assertEquals(1, rig.signers.signsInFlightTotal)
        return signed
    }

    @Test
    fun `logging out while a sign is held cancels its waiter and counts it out`() = runBlocking {
        val rig = rig(answerWithinMillis = 100)
        val signed = heldRealSign(rig)

        rig.coordinator.cancel()
        rig.signers.disconnect()

        val outcome = withTimeout(5_000) { signed.await() }
        assertTrue(outcome.exceptionOrNull() is dev.forgesworn.skative.protocol.Nip46Exception, "the waiter was ended, not left to time out: $outcome")
        withTimeout(2_000) { while (rig.signers.signsInFlightTotal != 0) delay(10) }
        assertEquals(false, rig.signers.signetHoldingRequest)
        assertEquals(false, rig.signers.loggedIn)

        rig.appScope.cancel()
    }

    @Test
    fun `a new pairing while a sign is held cancels its waiter and counts it out`() = runBlocking {
        val rig = rig(answerWithinMillis = 100)
        val signed = heldRealSign(rig)

        rig.coordinator.beginQrPairing(listOf("wss://relay.test"))

        val outcome = withTimeout(5_000) { signed.await() }
        assertTrue(outcome.exceptionOrNull() is dev.forgesworn.skative.protocol.Nip46Exception, "the waiter was ended, not left to time out: $outcome")
        withTimeout(2_000) { while (rig.signers.signsInFlightTotal != 0) delay(10) }
        assertEquals(false, rig.signers.signetHoldingRequest)

        rig.coordinator.cancel()
        rig.appScope.cancel()
    }

    @Test
    fun `a remembered pairing stays logged in when Signet does not answer the reconnect`() = runBlocking {
        val appScope = scope()
        val remote = KeyGen.randomSigner().pubkeyHex
        val signers = rememberedSigners(remote, KeyGen.randomSigner().pubkeyHex)
        val drops = CopyOnWriteArrayList<String>()
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { UnreachableTransport() },
            onDrop = { drops.add(it) },
        )

        coordinator.reconnect()
        withTimeout(3_000) { while (drops.none { it.startsWith("reconnect failed") }) delay(10) }

        assertEquals(LoginState.LoggedIn(remote), signers.login.value, "a quiet Signet never logs anybody out")
        assertEquals(false, signers.signetReachable.value)
        assertEquals(PairingState.Idle, coordinator.state.value, "a background reconnect is not a pairing screen's business")

        appScope.cancel()
    }

    @Test
    fun `a signer answering the reconnect as the remembered identity makes Signet reachable`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val signer = FakeSigner(server, appScope)
        signer.start()
        val signers = rememberedSigners(signer.identityKey.pubkeyHex, signer.transportKey.pubkeyHex)
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
        )

        signer.answerBunker()
        coordinator.reconnect()
        withTimeout(10_000) { while (!signers.signetReachable.value) delay(20) }

        assertEquals(signer.identityKey.pubkeyHex, signers.requireSigner().pubkeyHex)
        assertEquals(LoginState.LoggedIn(signer.identityKey.pubkeyHex), signers.login.value)
        assertEquals(PairingState.Idle, coordinator.state.value)

        appScope.cancel()
    }

    @Test
    fun `a reconnect answering as somebody else is refused and the login is untouched`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val signer = FakeSigner(server, appScope)
        signer.start()
        val remembered = KeyGen.randomSigner().pubkeyHex
        val signers = rememberedSigners(remembered, signer.transportKey.pubkeyHex)
        val drops = CopyOnWriteArrayList<String>()
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
            onDrop = { drops.add(it) },
        )

        signer.answerBunker()
        coordinator.reconnect()
        withTimeout(10_000) { while (drops.none { it.contains("different identity") }) delay(20) }

        assertEquals(LoginState.LoggedIn(remembered), signers.login.value)
        assertEquals(false, signers.signetReachable.value)

        appScope.cancel()
    }

    @Test
    fun `a remembered pairing reconnects to its endpoint on its relays, without the spent secret`() {
        val endpoint = "cd".repeat(32)
        val fromQr = SignetConnection(
            bunkerUri = "nostrconnect://${"ef".repeat(32)}?relay=wss%3A%2F%2Fa.test&relay=wss%3A%2F%2Fb.test&secret=s1",
            remotePubkey = "01".repeat(32),
            endpointPubkey = endpoint,
        )

        val parsed = Nip46.parseBunkerUri(reconnectUri(fromQr) ?: error("no reconnect uri"))

        assertEquals(endpoint, parsed?.remoteSignerPubkey)
        assertEquals(listOf("wss://a.test", "wss://b.test"), parsed?.relays)
        assertNull(parsed?.secret)
        assertNull(reconnectUri(fromQr.copy(endpointPubkey = null)), "nothing to address without the endpoint")
    }

    @Test
    fun `a boot reconnect that failed offline is tried again when the network comes back`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val signer = FakeSigner(server, appScope)
        signer.start()
        signer.answerBunker()
        val signers = rememberedSigners(signer.identityKey.pubkeyHex, signer.transportKey.pubkeyHex)
        val offline = java.util.concurrent.atomic.AtomicBoolean(true)
        val drops = CopyOnWriteArrayList<String>()
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { if (offline.get()) UnreachableTransport() else server.newTransport() },
            onDrop = { drops.add(it) },
        )
        val online = kotlinx.coroutines.flow.MutableStateFlow(false)
        val reconnector = SignetReconnector(appScope, reconnect = { coordinator.reconnect() }, minIntervalMillis = 200)

        // Boot, offline: the one attempt fails and the rider stays logged in, unreachable.
        reconnector.nudge()
        reconnector.watch(online)
        withTimeout(3_000) { while (drops.none { it.startsWith("reconnect failed") }) delay(10) }
        assertEquals(false, signers.signetReachable.value)

        // The network comes back, well inside the quiet window.
        offline.set(false)
        online.value = true
        withTimeout(10_000) { while (!signers.signetReachable.value) delay(20) }

        assertEquals(signer.identityKey.pubkeyHex, signers.requireSigner().pubkeyHex)
        appScope.cancel()
    }

    // ---- Sign in with Signet -------------------------------------------

    private suspend fun awaitSignInUrl(coordinator: SignetPairingCoordinator, notThis: String? = null): String =
        withTimeout(3_000) {
            var url: String? = null
            while (url == null || url == notThis) {
                url = (coordinator.state.value as? PairingState.Waiting)?.signInUrl
                delay(10)
            }
            url!!
        }

    private suspend fun awaitState(coordinator: SignetPairingCoordinator, millis: Long = 10_000, done: (PairingState) -> Boolean) =
        withTimeout(millis) {
            while (!done(coordinator.state.value)) delay(20)
            coordinator.state.value
        }

    /** The bunker URI My Signet hands over: [signer]'s transport key, the test relay, a one-time secret. */
    private fun bunkerFor(signer: FakeSigner) =
        "bunker://${signer.transportKey.pubkeyHex}?relay=wss%3A%2F%2Frelay.test&secret=one-time-secret"

    @Test
    fun `sign in with Signet logs in as the persona, with its name, over the bunker it handed over`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.beginSignIn { listOf("wss://relay.test", "wss://other.test") }
        val url = awaitSignInUrl(coordinator)
        assertEquals("wss://relay.test", queryParam(url, "relay"), "the first relay of the pairing list")
        assertEquals(null, (coordinator.state.value as PairingState.Waiting).uri, "no QR for a sign-in")

        val answer = SignInFixtures(url, persona = signer.identityKey)
        signer.answerBunker()
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(bunkerUri = bunkerFor(signer)))))

        awaitState(coordinator) { it is PairingState.Connected }
        assertEquals(signer.identityKey.pubkeyHex, signers.activePubkey.value)
        val connection = signers.signetConnection.value
        assertEquals("TestKid", connection?.personaName)
        // Remembered without its spent one-time secret.
        assertEquals(IdentityStore.withoutConnectSecret(bunkerFor(signer)), connection?.bunkerUri)
        assertTrue(connection?.bunkerUri?.contains("secret") == false)
        assertEquals(signer.transportKey.pubkeyHex, connection?.endpointPubkey)
        // The sign-in subscription is the first socket opened; it must not
        // outlive the wait, though the bunker session after it does.
        withTimeout(2_000) { while (!transports[0].closed) delay(10) }

        appScope.cancel()
    }

    @Test
    fun `a sign-in whose socket died while the rider was in My Signet still hears the answer`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val url = awaitSignInUrl(coordinator)
        val before = server.connections
        // The rider is in My Signet; the OS kills Skative's sockets.
        server.dropConnections()

        // My Signet answers while nothing of Skative's is listening.
        val signer = FakeSigner(server, appScope)
        signer.start()
        signer.answerBunker()
        val answer = SignInFixtures(url, persona = signer.identityKey)
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(bunkerUri = bunkerFor(signer)))))
        coordinator.wake()

        awaitState(coordinator, millis = 15_000) { it is PairingState.Connected }
        assertEquals(signer.identityKey.pubkeyHex, signers.activePubkey.value)
        assertTrue(server.connections > before + 1, "the sign-in must have opened a new socket to hear the answer")
        appScope.cancel()
    }

    @Test
    fun `a relay that refuses the sign-in subscription ends the attempt at once, not after the timeout`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        server.refuseReqs = "auth-required: this relay does not serve gift wraps"
        val appScope = scope()
        val (coordinator, _) = coordinatorWith(server, appScope)

        coordinator.beginSignIn { listOf("wss://relay.test") }

        val failed = awaitState(coordinator, millis = 3_000) { it is PairingState.Failed } as PairingState.Failed
        assertEquals(SignInWithSignet.RELAY_REFUSED, failed.reason)
        assertTrue(failed.signIn)
        appScope.cancel()
    }

    @Test
    fun `a bunker that signs as a different profile than the one that approved is not logged in`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)
        // The bunker answers get_public_key with its own identityKey, not the persona's.
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val answer = SignInFixtures(awaitSignInUrl(coordinator), persona = KeyGen.randomSigner())
        signer.answerBunker()
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(bunkerUri = bunkerFor(signer)))))

        val failed = awaitState(coordinator) { it is PairingState.Failed }
        assertEquals(PairingState.Failed(SignInWithSignet.WRONG_PROFILE, signIn = true), failed)
        assertEquals(false, signers.loggedIn)
        assertNull(signers.signetConnection.value)
        appScope.cancel()
    }

    @Test
    fun `an approval with no bunker ends the attempt with the QR fallback`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, signers) = coordinatorWith(server, appScope)

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val answer = SignInFixtures(awaitSignInUrl(coordinator), persona = KeyGen.randomSigner())
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(bunkerUri = null))))

        val failed = awaitState(coordinator) { it is PairingState.Failed }
        assertEquals(PairingState.Failed(SignInWithSignet.NO_BUNKER, signIn = true), failed)
        assertEquals(false, signers.loggedIn)
        appScope.cancel()
    }

    @Test
    fun `a denial ends the attempt as declined, and another session's denial is ignored`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val drops = CopyOnWriteArrayList<String>()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
            onDrop = { drops.add(it) },
        )

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val url = awaitSignInUrl(coordinator)
        val answer = SignInFixtures(url, persona = KeyGen.randomSigner())

        // Addressed to this session key, but answering some other challenge.
        val stranger = SignInWithSignet.newRequest("wss://relay.test").challenge
        server.inject(answer.denial(session = stranger))
        withTimeout(3_000) { while (drops.none { it.contains("another session") }) delay(10) }
        assertTrue(coordinator.state.value is PairingState.Waiting, "another session's denial must change nothing")

        server.inject(answer.denial())
        val failed = awaitState(coordinator) { it is PairingState.Failed }
        assertEquals(PairingState.Failed(SignInWithSignet.DECLINED, signIn = true), failed)
        assertEquals(false, signers.loggedIn)
        // Logged by reason only.
        val challenge = queryParam(url, "challenge")
        assertTrue(drops.none { challenge in it || stranger in it }, drops.toString())
        appScope.cancel()
    }

    @Test
    fun `a forged answer is dropped by reason and the attempt keeps waiting for the real one`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val drops = CopyOnWriteArrayList<String>()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val coordinator = SignetPairingCoordinator(
            scope = appScope,
            signers = signers,
            transportFactory = { server.newTransport() },
            onDrop = { drops.add(it) },
        )

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val answer = SignInFixtures(awaitSignInUrl(coordinator), persona = KeyGen.randomSigner())
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(answer.authEvent(origin = "https://evil.example")))))

        withTimeout(3_000) { while (drops.none { it == "sign-in answer dropped: auth event for another origin" }) delay(10) }
        delay(200)
        assertTrue(coordinator.state.value is PairingState.Waiting)
        assertTrue(drops.none { "TestKid" in it || "secret" in it }, drops.toString())
        coordinator.cancel()
        appScope.cancel()
    }

    @Test
    fun `cancelling a sign-in goes to Idle and a later approval is ignored`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signer = FakeSigner(server, appScope)
        signer.start()

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val answer = SignInFixtures(awaitSignInUrl(coordinator), persona = signer.identityKey)

        coordinator.cancel()
        assertEquals(PairingState.Idle, coordinator.state.value)

        signer.answerBunker()
        server.inject(answer.wrap(answer.rumor(answer.approvalContent(bunkerUri = bunkerFor(signer)))))
        delay(500)

        assertEquals(PairingState.Idle, coordinator.state.value)
        assertEquals(false, signers.loggedIn)
        assertNull(signers.signetConnection.value)
        withTimeout(2_000) { while (transports.none { it.closed }) delay(10) }
        appScope.cancel()
    }

    @Test
    fun `a second sign-in supersedes the first -- only the second attempt's answer counts`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val transports = CopyOnWriteArrayList<TrackingTransport>()
        val (coordinator, signers) = coordinatorWith(server, appScope, transports)
        val signerA = FakeSigner(server, appScope)
        val signerB = FakeSigner(server, appScope)
        signerA.start()
        signerB.start()

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val urlA = awaitSignInUrl(coordinator)
        coordinator.beginSignIn { listOf("wss://relay.test") }
        val urlB = awaitSignInUrl(coordinator, notThis = urlA)
        assertTrue(queryParam(urlA, "challenge") != queryParam(urlB, "challenge"))
        withTimeout(2_000) { while (!transports[0].closed) delay(10) }

        // The first attempt's answer arrives late: it must change nothing.
        val answerA = SignInFixtures(urlA, persona = signerA.identityKey)
        signerA.answerBunker()
        server.inject(answerA.wrap(answerA.rumor(answerA.approvalContent(bunkerUri = bunkerFor(signerA)))))
        delay(300)
        assertEquals(false, signers.loggedIn)
        assertTrue(coordinator.state.value is PairingState.Waiting)

        val answerB = SignInFixtures(urlB, persona = signerB.identityKey)
        signerB.answerBunker()
        server.inject(answerB.wrap(answerB.rumor(answerB.approvalContent(bunkerUri = bunkerFor(signerB)))))
        awaitState(coordinator) { it is PairingState.Connected }
        assertEquals(signerB.identityKey.pubkeyHex, signers.activePubkey.value)
        appScope.cancel()
    }

    @Test
    fun `a sign-in link is opened once per attempt, however often a screen asks`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test")
        val appScope = scope()
        val (coordinator, _) = coordinatorWith(server, appScope)

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val first = awaitSignInUrl(coordinator)
        assertTrue(coordinator.claimSignInLaunch(first))
        assertEquals(false, coordinator.claimSignInLaunch(first), "a screen composed again must not reopen My Signet")

        coordinator.beginSignIn { listOf("wss://relay.test") }
        val second = awaitSignInUrl(coordinator, notThis = first)
        assertEquals(false, coordinator.claimSignInLaunch(first), "a superseded attempt's link is never opened")
        assertTrue(coordinator.claimSignInLaunch(second))

        coordinator.cancel()
        assertEquals(false, coordinator.claimSignInLaunch(second))
        appScope.cancel()
    }

    // ---- Sign in: which relay -------------------------------------------

    private val trotters = "wss://relay.trotters.cc"
    private val damus = "wss://relay.damus.io"
    private val nos = "wss://nos.lol"

    /** A coordinator whose relay sockets come from [open], which also sees every URL asked for, in order. */
    private fun coordinatorByUrl(
        appScope: CoroutineScope,
        asked: CopyOnWriteArrayList<String>,
        open: (String) -> RelayTransport,
    ): SignetPairingCoordinator = SignetPairingCoordinator(
        scope = appScope,
        signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
        transportFactory = { url ->
            asked.add(url)
            open(url)
        },
    )

    /** Every state the coordinator has been in, in order, so a test can prove one never happened. */
    private fun recordStates(coordinator: SignetPairingCoordinator, into: CopyOnWriteArrayList<PairingState>): CoroutineScope {
        // Unconfined and undispatched: a StateFlow conflates, and a collector that
        // has to be scheduled onto another thread misses the intermediate states
        // when the machine is loaded (attempt 1 of 3 went unseen). Resumed inline
        // by the setter, it sees every value in order -- provided the setter runs
        // on one non-Unconfined thread, one set at a time. Sets from two threads,
        // or from inside another Unconfined coroutine, can still conflate, so a
        // "never happened" assertion is strong evidence rather than a proof.
        val recorder = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        recorder.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { coordinator.state.collect { into.add(it) } }
        return recorder
    }

    @Test
    fun `sign-in relays are ordered by the defaults, then the rest as given`() {
        assertEquals(listOf(trotters, damus, nos), signInRelayOrder(listOf(nos, damus, trotters)))
        assertEquals(
            listOf(trotters, nos, "wss://b.example", "wss://a.example"),
            signInRelayOrder(listOf("wss://b.example", nos, "wss://a.example", trotters)),
        )
        assertEquals(listOf(damus), signInRelayOrder(listOf(damus, damus)))
        assertEquals(emptyList(), signInRelayOrder(emptyList()))
    }

    @Test
    fun `a default relay written with a trailing slash or other case is still a default`() {
        assertEquals(
            listOf(trotters, damus, nos),
            signInRelayOrder(listOf("wss://NOS.lol/", "wss://relay.damus.io/", "WSS://Relay.Trotters.cc")),
        )
        assertEquals(
            listOf(trotters, "wss://other.example"),
            signInRelayOrder(listOf("wss://other.example/", "wss://relay.trotters.cc/", trotters)),
            "slash and case variants are one relay, and the list is returned normalised",
        )
    }

    @Test
    fun `a stored, alphabetically sorted relay list still signs in on the first default relay`() = runBlocking {
        val server = FakeRelayServer(trotters)
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { server.newTransport() }

        coordinator.beginSignIn { listOf(nos, damus, trotters) }
        val url = awaitSignInUrl(coordinator)

        assertEquals(trotters, asked.first(), "the first socket is the first default relay")
        assertEquals(listOf(trotters), asked.toList(), "a relay that opens ends the search")
        assertEquals(trotters, queryParam(url, "relay"))
        coordinator.cancel()
        appScope.cancel()
    }

    @Test
    fun `a relay that cannot be opened is skipped and the link names the next one`() = runBlocking {
        val server = FakeRelayServer(damus)
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { url ->
            if (url == trotters) UnreachableTransport() else server.newTransport()
        }

        coordinator.beginSignIn { listOf(nos, damus, trotters) }
        val url = awaitSignInUrl(coordinator)

        assertEquals(listOf(trotters, damus), asked.toList())
        assertEquals(damus, queryParam(url, "relay"), "My Signet is told the relay that is actually listening")
        coordinator.cancel()
        appScope.cancel()
    }

    @Test
    fun `a relay that refuses the subscription is skipped before My Signet is told about it`() = runBlocking {
        val refusing = FakeRelayServer(trotters).also { it.refuseReqs = "rate-limited" }
        val working = FakeRelayServer(damus)
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { url ->
            if (url == trotters) refusing.newTransport() else working.newTransport()
        }
        val states = CopyOnWriteArrayList<PairingState>()
        val recorder = recordStates(coordinator, states)

        coordinator.beginSignIn { listOf(trotters, damus) }
        val url = awaitSignInUrl(coordinator)

        assertEquals(listOf(trotters, damus), asked.toList())
        assertEquals(damus, queryParam(url, "relay"))
        assertTrue(
            states.none { it is PairingState.Waiting && it.signInUrl?.let { u -> queryParam(u, "relay") } == trotters },
            "the refusing relay's link must never have been published",
        )
        recorder.cancel()
        coordinator.cancel()
        appScope.cancel()
    }

    @Test
    fun `when every relay fails the sign-in fails as before and no link is ever published`() = runBlocking {
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { UnreachableTransport() }
        val states = CopyOnWriteArrayList<PairingState>()
        val recorder = recordStates(coordinator, states)

        coordinator.beginSignIn { listOf(nos, damus, trotters) }

        val failed = awaitState(coordinator) { it is PairingState.Failed }
        assertEquals(
            PairingState.Failed(
                SignInWithSignet.ALL_RELAYS_FAILED,
                signIn = true,
                relayAttempts = listOf(
                    RelayAttempt("relay.trotters.cc", RelayFailureKind.CONNECT),
                    RelayAttempt("relay.damus.io", RelayFailureKind.CONNECT),
                    RelayAttempt("nos.lol", RelayFailureKind.CONNECT),
                ),
            ),
            failed,
            "every relay tried is named, with why",
        )
        assertEquals(listOf(trotters, damus, nos), asked.toList(), "every candidate was tried, in order")
        assertTrue(states.none { it is PairingState.Waiting && it.signInUrl != null }, states.toString())
        assertEquals(
            listOf(RelayProgress(1, 3), RelayProgress(2, 3), RelayProgress(3, 3)),
            states.filterIsInstance<PairingState.Waiting>().mapNotNull { it.relayProgress }.distinct(),
            "the waiting state said which attempt it was on",
        )
        recorder.cancel()
        appScope.cancel()
    }

    @Test
    fun `a mix of refusals and connect failures ends with one headline that fits the list`() = runBlocking {
        val refusing = FakeRelayServer(trotters).also { it.refuseReqs = "blocked" }
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { url ->
            if (url == trotters) refusing.newTransport() else UnreachableTransport()
        }

        coordinator.beginSignIn { listOf(trotters, damus) }

        val failed = awaitState(coordinator) { it is PairingState.Failed } as PairingState.Failed
        assertEquals(SignInWithSignet.ALL_RELAYS_FAILED, failed.reason, "not the last relay's reason alone")
        assertEquals(
            listOf(RelayFailureKind.CLOSED, RelayFailureKind.CONNECT),
            failed.relayAttempts.map { it.kind },
        )
        appScope.cancel()
    }

    @Test
    fun `when every relay refuses the sign-in ends with the refused message`() = runBlocking {
        val server = FakeRelayServer("wss://relay.test").also { it.refuseReqs = "blocked" }
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { server.newTransport() }

        coordinator.beginSignIn { listOf(trotters, damus) }

        val failed = awaitState(coordinator) { it is PairingState.Failed }
        assertEquals(
            PairingState.Failed(
                SignInWithSignet.ALL_RELAYS_FAILED,
                signIn = true,
                relayAttempts = listOf(
                    RelayAttempt("relay.trotters.cc", RelayFailureKind.CLOSED),
                    RelayAttempt("relay.damus.io", RelayFailureKind.CLOSED),
                ),
            ),
            failed,
        )
        assertEquals(listOf(trotters, damus), asked.toList())
        appScope.cancel()
    }

    @Test
    fun `cancelling while the first relay is failing starts no second attempt`() = runBlocking {
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        val coordinator = coordinatorByUrl(appScope, asked) {
            object : RelayTransport {
                override val incoming: Flow<String> = emptyFlow()

                // Fails only after the cancel has landed, and cannot itself be
                // cancelled: what is left to stop the next attempt is the
                // generation check, which is what this test is about.
                override suspend fun connect() {
                    withContext(NonCancellable) { gate.await() }
                    throw IOException("no route to host")
                }

                override suspend fun send(text: String): Unit = throw IOException("not connected")
                override suspend fun close() = Unit
            }
        }

        coordinator.beginSignIn { listOf(trotters, damus, nos) }
        withTimeout(3_000) { while (asked.isEmpty()) delay(10) }
        coordinator.cancel()
        gate.complete(Unit)
        delay(500)

        assertEquals(listOf(trotters), asked.toList(), "no second relay after a cancel")
        assertEquals(PairingState.Idle, coordinator.state.value)
        appScope.cancel()
    }

    /** A relay that opens fine, says EOSE, and can CLOSE the subscription later on command. */
    private class LateCloseTransport : RelayTransport {
        private val channel = Channel<String>(Channel.UNLIMITED)

        @Volatile private var subscription: String? = null
        override val incoming: Flow<String> = channel.receiveAsFlow()
        override suspend fun connect() = Unit

        override suspend fun send(text: String) {
            val req = parseClientMessage(text)
            if (req is ClientMessage.Req) {
                subscription = req.subscriptionId
                channel.trySend(RelayMessage.Eose(req.subscriptionId).encode())
            }
        }

        override suspend fun close() = Unit

        fun closeSubscription() {
            val id = subscription ?: return
            channel.trySend(RelayMessage.Closed(id, "error: overloaded").encode())
        }
    }

    @Test
    fun `a relay that refuses after the link is out ends the sign-in and never moves to another relay`() = runBlocking {
        val first = LateCloseTransport()
        val appScope = scope()
        val asked = CopyOnWriteArrayList<String>()
        val coordinator = coordinatorByUrl(appScope, asked) { if (it == trotters) first else UnreachableTransport() }

        coordinator.beginSignIn { listOf(trotters, damus, nos) }
        val url = awaitSignInUrl(coordinator)
        assertEquals(trotters, queryParam(url, "relay"))

        first.closeSubscription()

        val failed = awaitState(coordinator, millis = 3_000) { it is PairingState.Failed }
        assertEquals(PairingState.Failed(SignInWithSignet.RELAY_REFUSED, signIn = true), failed)
        delay(300)
        assertEquals(listOf(trotters), asked.toList(), "My Signet was told this relay; no other is tried")
        appScope.cancel()
    }

    /**
     * A relay that takes the TCP connection and then says nothing: the TLS
     * handshake or the upgrade reply never comes, so [connect] never returns.
     * Notes whether the half-open socket was closed.
     */
    private class StalledTransport : RelayTransport {
        @Volatile var closed: Boolean = false
        override val incoming: Flow<String> = emptyFlow()
        override suspend fun connect(): Unit = awaitCancellation()
        override suspend fun send(text: String): Unit = throw IOException("not connected")
        override suspend fun close() {
            closed = true
        }
    }

    /** Virtual time: the sign-in's own waits run on [TestScope]'s clock, so twelve seconds cost nothing. */
    private fun TestScope.virtualAppScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    @Test
    fun `a relay that stalls after connecting is given up on after twelve seconds and the next one is tried`() = runTest {
        val working = FakeRelayServer(damus)
        val appScope = virtualAppScope()
        val asked = CopyOnWriteArrayList<String>()
        val stalled = StalledTransport()
        val coordinator = coordinatorByUrl(appScope, asked) { url ->
            if (url == trotters) stalled else working.newTransport()
        }
        val states = CopyOnWriteArrayList<PairingState>()
        val recorder = recordStates(coordinator, states)

        coordinator.beginSignIn { listOf(trotters, damus, nos) }
        advanceTimeBy(11_900)
        runCurrent()
        assertEquals(listOf(trotters), asked.toList(), "still waiting on the first relay just before the limit")
        assertTrue(states.none { it is PairingState.Waiting && it.signInUrl != null })

        advanceTimeBy(200)
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()

        assertEquals(listOf(trotters, damus), asked.toList())
        assertTrue(stalled.closed, "the half-open socket is closed, not left behind")
        val url = (coordinator.state.value as? PairingState.Waiting)?.signInUrl
        assertEquals(damus, url?.let { queryParam(it, "relay") }, "My Signet is told the relay that is actually listening")
        assertTrue(
            states.none { it is PairingState.Waiting && it.signInUrl?.let { u -> queryParam(u, "relay") } == trotters },
            "the stalled relay's link must never have been published",
        )
        recorder.cancel()
        coordinator.cancel()
        appScope.cancel()
    }

    @Test
    fun `when every relay stalls the sign-in fails as a network failure and no link is published`() = runTest {
        val appScope = virtualAppScope()
        val asked = CopyOnWriteArrayList<String>()
        val transports = CopyOnWriteArrayList<StalledTransport>()
        val coordinator = coordinatorByUrl(appScope, asked) { StalledTransport().also { transports.add(it) } }
        val states = CopyOnWriteArrayList<PairingState>()
        val recorder = recordStates(coordinator, states)

        coordinator.beginSignIn { listOf(trotters, damus, nos) }
        repeat(3) {
            advanceTimeBy(12_100)
            runCurrent()
        }

        assertEquals(
            PairingState.Failed(
                SignInWithSignet.ALL_RELAYS_FAILED,
                signIn = true,
                relayAttempts = listOf(
                    RelayAttempt("relay.trotters.cc", RelayFailureKind.TIMEOUT),
                    RelayAttempt("relay.damus.io", RelayFailureKind.TIMEOUT),
                    RelayAttempt("nos.lol", RelayFailureKind.TIMEOUT),
                ),
            ),
            coordinator.state.value,
        )
        assertEquals(listOf(trotters, damus, nos), asked.toList(), "every candidate was tried, in order")
        assertTrue(transports.all { it.closed }, "every half-open socket was closed")
        assertTrue(states.none { it is PairingState.Waiting && it.signInUrl != null }, states.toString())
        recorder.cancel()
        appScope.cancel()
    }

    @Test
    fun `cancelling during a stalled connect starts no further attempt and closes the socket`() = runTest {
        val appScope = virtualAppScope()
        val asked = CopyOnWriteArrayList<String>()
        val stalled = StalledTransport()
        val coordinator = coordinatorByUrl(appScope, asked) { stalled }

        coordinator.beginSignIn { listOf(trotters, damus, nos) }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(trotters), asked.toList())

        coordinator.cancel()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(listOf(trotters), asked.toList(), "no second relay after a cancel")
        assertTrue(stalled.closed, "the connector's socket was closed")
        assertEquals(PairingState.Idle, coordinator.state.value)
        appScope.cancel()
    }
}
