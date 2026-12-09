package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.QuietSigner
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [FeedSync.awaitIdle]: the inbox check's way of knowing a refresh has
 * actually been ingested, since [FeedSync.refreshOnce] returns as soon as the
 * events are queued.
 */
class FeedSyncIdleTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val session = QuietSigner()
    private val server = FakeRelayServer("wss://relay.test")
    private val pool = RelayPool(scope = scope, initialRelays = listOf("wss://relay.test"), transportFactory = { server.newTransport() })

    private val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(session, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
    }

    private val ingested = AtomicInteger()

    /** A sponsor request is the one rumor a wrap can carry that needs no friend, so a callback can stall it. */
    private var gate: CompletableDeferred<Unit>? = null

    private val feed by lazy {
        FeedSync(
            db = db,
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = pool,
            onSponsorRequest = { _, _, _ ->
                gate?.await()
                ingested.incrementAndGet()
            },
        )
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun seedOneWrap() {
        val sender = KeyGen.randomSigner()
        server.seed(Nip59.wrap(UnsignedEvent(kind = SkativeKinds.SPONSOR_REQUEST, createdAt = 1_000), sender, session.pubkeyHex))
    }

    @Test
    fun `awaitIdle returns once a refresh has been ingested`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        assertTrue(feed.awaitIdle(1_000), "nothing queued is already idle")

        seedOneWrap()
        feed.refreshOnce()
        assertTrue(feed.awaitIdle(5_000))
        assertEquals(1, ingested.get(), "the wrap was ingested by the time it said idle")
    }

    @Test
    fun `awaitIdle gives up at its timeout while an ingest is still running, then returns when it ends`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        val release = CompletableDeferred<Unit>().also { gate = it }

        seedOneWrap()
        feed.refreshOnce()
        assertFalse(feed.awaitIdle(300), "still busy, so it times out")
        assertEquals(0, ingested.get())

        release.complete(Unit)
        assertTrue(feed.awaitIdle(5_000))
        assertEquals(1, ingested.get())
    }

    private suspend fun sponsorWrap() =
        Nip59.wrap(UnsignedEvent(kind = SkativeKinds.SPONSOR_REQUEST, createdAt = 1_000), KeyGen.randomSigner(), session.pubkeyHex)

    @Test
    fun `a pump that start replaces cannot settle the new pump's work`() = runBlocking {
        feed.start(scope)
        val first = CompletableDeferred<Unit>().also { gate = it }
        // One in flight (holding the ingest lock) and two queued behind it, on the first pump.
        repeat(3) { feed.receiveQueued(sponsorWrap()) }
        val restart = scope.launch { feed.start(scope) }
        first.complete(Unit)
        restart.join()
        delay(500) // whatever the old pump still drains has drained

        val second = CompletableDeferred<Unit>().also { gate = it }
        feed.receiveQueued(sponsorWrap())
        assertFalse(feed.awaitIdle(300), "the new pump's item is still being ingested")

        second.complete(Unit)
        assertTrue(feed.awaitIdle(5_000))
    }
}
