package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.PublishResult
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelayPoolTest {

    private val signer: LocalSigner = KeyGen.randomSigner()

    private suspend fun note(content: String): NostrEvent =
        signer.sign(UnsignedEvent(kind = 1, createdAt = 1_700_000_000, content = content))

    /**
     * The pool's reconnect loop never ends, so it must not share a test
     * dispatcher's virtual clock: the backoff `delay` would be skipped and the
     * loop would spin the test to a standstill. Real time, real threads.
     */
    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * awaitReady() returns as soon as *any* relay is connected, so a test with
     * two live fake relays can race the second one's handshake and see it as
     * timed out. Test-only: wait until [count] relays show CONNECTED.
     */
    private suspend fun RelayPool.awaitConnected(count: Int) {
        withTimeout(10_000) {
            health.first { states -> states.values.count { it == RelayHealth.CONNECTED } >= count }
        }
    }

    private fun pool(
        scope: CoroutineScope,
        vararg servers: FakeRelayServer,
        extra: Map<String, () -> RelayTransport> = emptyMap(),
    ): RelayPool {
        val byUrl = servers.associate { it.url to { it.newTransport() } } + extra
        return RelayPool(
            scope = scope,
            initialRelays = byUrl.keys.toList(),
            transportFactory = { url -> byUrl.getValue(url).invoke() },
            reconnectDelayMillis = { 10 },
        )
    }

    @Test
    fun `publishing reports what every relay said`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val b = FakeRelayServer("wss://b")
        b.rejectPublishes = "blocked: pow required"
        val pool = pool(scope, a, b)

        pool.awaitConnected(2)
        val results = pool.publish(note("kickflip"))

        assertTrue(results.getValue("wss://a") is PublishResult.Accepted)
        assertTrue(results.getValue("wss://b") is PublishResult.Rejected)
        assertEquals(1, a.events().size)
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a relay that will not connect does not stop the others`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val pool = pool(scope, a, extra = mapOf("wss://dead" to { DeadTransport() }))

        pool.awaitReady()
        val results = pool.publish(note("nollie"))

        assertTrue(results.getValue("wss://a") is PublishResult.Accepted)
        assertTrue(results.getValue("wss://dead") is PublishResult.TimedOut)
        assertTrue(pool.anyAccepted(results))
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a query merges relays and returns each event once`() = runBlocking {
        val scope = scope()
        val shared = note("shared")
        val a = FakeRelayServer("wss://a").apply { seed(shared); seed(note("only-a")) }
        val b = FakeRelayServer("wss://b").apply { seed(shared) }
        val pool = pool(scope, a, b)

        pool.awaitConnected(2)
        val events = pool.query(listOf(Filter(kinds = listOf(1))))

        assertEquals(2, events.size)
        assertEquals(events.map { it.id }.distinct().size, events.size)
        pool.close()
        scope.cancel()
    }

    @Test
    fun `queryFirst takes the first relay that has the event and ignores a dead one`() = runBlocking {
        val scope = scope()
        val wanted = signer.sign(UnsignedEvent(kind = 0, createdAt = 1_700_000_000, content = """{"name":"TestKid"}"""))
        val empty = FakeRelayServer("wss://empty")
        val holder = FakeRelayServer("wss://holder").apply { seed(wanted) }
        val pool = pool(scope, empty, holder, extra = mapOf("wss://dead" to { DeadTransport() }))

        pool.awaitReady()
        // The pool is ready once any relay is; the holder may connect a moment after the empty one.
        val filters = listOf(Filter(kinds = listOf(0), authors = listOf(signer.pubkeyHex)))
        var result = pool.queryFirst(filters, 2_000)
        withTimeout(5_000) { while (result.event == null) { delay(20); result = pool.queryFirst(filters, 2_000) } }

        assertEquals(wanted, result.event)
        assertEquals("wss://holder", result.from)
        assertTrue("wss://holder" in result.queried && "wss://dead" !in result.queried)
        pool.close()
        scope.cancel()
    }

    @Test
    fun `queryFirst with nothing anywhere returns null once every relay has answered`() = runBlocking {
        val scope = scope()
        val pool = pool(scope, FakeRelayServer("wss://a"), FakeRelayServer("wss://b"))

        pool.awaitConnected(2)
        val result = pool.queryFirst(listOf(Filter(kinds = listOf(0), authors = listOf(signer.pubkeyHex))), 2_000)

        assertEquals(null, result.event)
        assertEquals(null, result.from)
        assertTrue(result.queried.isNotEmpty())
        pool.close()
        scope.cancel()
    }

    @Test
    fun `queryFirst with no connected relay returns at once`() = runBlocking {
        val scope = scope()
        val pool = pool(scope, extra = mapOf("wss://dead" to { DeadTransport() }))

        val result = withTimeout(2_000) { pool.queryFirst(listOf(Filter(kinds = listOf(0))), 10_000) }

        assertEquals(null, result.event)
        assertEquals(emptyList(), result.queried)
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a subscription delivers an event once even when two relays carry it`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val b = FakeRelayServer("wss://b")
        val pool = pool(scope, a, b)

        pool.awaitConnected(2)
        val seen = mutableListOf<NostrEvent>()
        val subscription = pool.subscribe(listOf(Filter(kinds = listOf(1)))) { synchronized(seen) { seen.add(it) } }

        val event = note("both")
        a.inject(event)
        b.inject(event)
        withTimeout(2_000) { while (synchronized(seen) { seen.isEmpty() }) delay(5) }
        delay(50)

        assertEquals(1, synchronized(seen) { seen.size })
        subscription.close()
        pool.close()
        scope.cancel()
    }

    @Test
    fun `changing the relay list opens and closes clients`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val b = FakeRelayServer("wss://b")
        val pool = pool(scope, a, b)
        pool.awaitReady()
        pool.publish(note("first"))

        pool.setRelays(listOf("wss://a"))
        val results = pool.publish(note("second"))

        assertEquals(setOf("wss://a"), results.keys)
        assertEquals(2, a.events().size)
        assertEquals(1, b.events().size)
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a relay that hangs up the moment it connects is backed off, not hammered`() = runBlocking {
        val scope = scope()
        val failureCounts = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val pool = RelayPool(
            scope = scope,
            initialRelays = listOf("wss://flapper"),
            transportFactory = { FlappingTransport() },
            reconnectDelayMillis = { failures -> failureCounts.add(failures); 5 },
        )

        withTimeout(4_000) { while (failureCounts.size < 4) delay(5) }

        // Connecting is not the same as staying connected. Counting a
        // one-millisecond connection as a success reset the backoff and turned
        // reconnection into a spin loop.
        assertEquals(listOf(1, 2, 3, 4), failureCounts.take(4))
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a connection that stays up long enough clears the backoff`() = runBlocking {
        val scope = scope()
        val failureCounts = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val a = FakeRelayServer("wss://a")
        val pool = RelayPool(
            scope = scope,
            initialRelays = listOf("wss://a"),
            transportFactory = { a.newTransport() },
            reconnectDelayMillis = { failures -> failureCounts.add(failures); 5 },
            stableConnectionMillis = 50,
        )

        pool.awaitReady()
        delay(120)
        a.dropConnections()
        withTimeout(4_000) { while (failureCounts.isEmpty()) delay(5) }

        assertEquals(1, failureCounts.first())
        pool.close()
        scope.cancel()
    }

    @Test
    fun `waking the pool does not skip the backoff of a relay that was connected`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val pool = RelayPool(
            scope = scope,
            initialRelays = listOf("wss://a"),
            transportFactory = { a.newTransport() },
            reconnectDelayMillis = { 400 },
        )
        pool.awaitReady()
        withTimeout(2_000) { while (a.connections < 1) delay(5) }

        // Wi-Fi comes back while this relay is perfectly healthy. A wake queued
        // on a connected entry used to sit in its channel and fire the instant
        // it next dropped, skipping the backoff entirely.
        pool.wakeAll()
        val droppedAt = System.currentTimeMillis()
        a.dropConnections()
        withTimeout(4_000) { while (a.connections < 2) delay(5) }

        assertTrue(
            System.currentTimeMillis() - droppedAt >= 200,
            "reconnected after ${System.currentTimeMillis() - droppedAt}ms, backoff was skipped",
        )
        pool.close()
        scope.cancel()
    }

    @Test
    fun `a dropped connection is reopened and open subscriptions are re-issued`() = runBlocking {
        val scope = scope()
        val a = FakeRelayServer("wss://a")
        val pool = pool(scope, a)

        val seen = mutableListOf<NostrEvent>()
        pool.subscribe(listOf(Filter(kinds = listOf(1)))) { synchronized(seen) { seen.add(it) } }
        withTimeout(2_000) { while (a.connections < 1) delay(5) }

        a.dropConnections()
        withTimeout(2_000) { while (a.connections < 2) delay(5) }

        a.inject(note("after the drop"))
        withTimeout(2_000) { while (synchronized(seen) { seen.isEmpty() }) delay(5) }

        assertEquals(1, synchronized(seen) { seen.size })
        pool.close()
        scope.cancel()
    }
}

/**
 * [BoundedSeenSet] is `RelayPool.PoolSubscriptionState`'s dedupe set, pulled
 * out on its own so the cap can be exercised without a live pool and a socket
 * (bug sweep 2026-09-15, review round 6: `seen` grew for the life of a
 * subscription).
 */
class BoundedSeenSetTest {

    @Test
    fun `an id is only reported new once`() {
        val seen = BoundedSeenSet(capacity = 10)
        assertTrue(seen.add("a"))
        assertTrue(!seen.add("a"))
    }

    @Test
    fun `the set never grows past its capacity`() {
        val seen = BoundedSeenSet(capacity = 100)
        repeat(1_000) { i -> seen.add("id-$i") }
        assertEquals(100, seen.size)
    }

    @Test
    fun `the oldest id is dropped first, so it is reported new again`() {
        val seen = BoundedSeenSet(capacity = 3)
        seen.add("first")
        seen.add("second")
        seen.add("third")
        // Pushes the set past capacity; "first" is the oldest and is the one
        // that has to go to make room.
        seen.add("fourth")

        assertEquals(3, seen.size)
        assertTrue(!seen.contains("first"), "the oldest id should have been evicted")
        assertTrue(seen.contains("second"), "an id still inside the window must not be dropped")
        assertTrue(seen.contains("third"))
        assertTrue(seen.contains("fourth"))
        assertTrue(seen.add("first"), "the evicted id should be treated as unseen again")
    }
}
