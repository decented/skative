package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RelayClientTest {

    private val signer = KeyGen.randomSigner()

    private suspend fun claim(content: String, kind: Int = 1): NostrEvent =
        signer.sign(UnsignedEvent(kind = kind, createdAt = 1_700_000_000, content = content))

    @Test
    fun `publish waits for the relay OK`() = runTest {
        val relay = InMemoryRelay()
        val client = RelayClient(relay.newTransport(), backgroundScope)
        client.connect()

        val event = claim("landed it")
        assertEquals(PublishResult.Accepted(""), client.publish(event))
        assertEquals(listOf(event), relay.events())
    }

    @Test
    fun `a rejected publish surfaces the relay's reason`() = runTest {
        val relay = InMemoryRelay(rejectPublishes = "blocked: pow too low")
        val client = RelayClient(relay.newTransport(), backgroundScope)
        client.connect()

        assertEquals(PublishResult.Rejected("blocked: pow too low"), client.publish(claim("nope")))
        assertTrue(relay.events().isEmpty())
    }

    @Test
    fun `a silent relay times out rather than hanging`() = runTest {
        val relay = InMemoryRelay(dropOks = true)
        val client = RelayClient(relay.newTransport(), backgroundScope)
        client.connect()

        assertEquals(PublishResult.TimedOut, client.publish(claim("into the void"), timeoutMillis = 500))
    }

    @Test
    fun `a subscription receives the stored backlog then EOSE`() = runTest {
        val relay = InMemoryRelay()
        val publisher = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val first = claim("one")
        val second = claim("two")
        publisher.publish(first)
        publisher.publish(second)

        val client = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val received = mutableListOf<NostrEvent>()
        val eose = CompletableDeferred<Unit>()
        client.subscribe(Filter(kinds = listOf(1)), onEose = { eose.complete(Unit) }) { received.add(it) }

        assertNotNull(withTimeoutOrNull(1_000) { eose.await() })
        assertEquals(listOf(first, second), received)
    }

    @Test
    fun `a subscription receives live events and stops after close`() = runTest {
        val relay = InMemoryRelay()
        val subscriberClient = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val publisher = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }

        val received = mutableListOf<NostrEvent>()
        val eose = CompletableDeferred<Unit>()
        val subscription = subscriberClient.subscribe(
            Filter(kinds = listOf(1)),
            onEose = { eose.complete(Unit) },
        ) { received.add(it) }
        withTimeoutOrNull(1_000) { eose.await() }

        val live = claim("live")
        publisher.publish(live)
        assertEquals(listOf(live), received)

        subscription.close()
        publisher.publish(claim("after close"))
        assertEquals(listOf(live), received)
    }

    @Test
    fun `filters keep other kinds out`() = runTest {
        val relay = InMemoryRelay()
        val publisher = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val client = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }

        val received = mutableListOf<NostrEvent>()
        val eose = CompletableDeferred<Unit>()
        client.subscribe(Filter(kinds = listOf(30580)), onEose = { eose.complete(Unit) }) { received.add(it) }
        withTimeoutOrNull(1_000) { eose.await() }

        publisher.publish(claim("a note", kind = 1))
        val wanted = claim("a claim", kind = 30580)
        publisher.publish(wanted)

        assertEquals(listOf(wanted), received)
    }

    @Test
    fun `query collects up to EOSE and closes`() = runTest {
        val relay = InMemoryRelay()
        val publisher = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val stored = listOf(claim("one"), claim("two"))
        stored.forEach { publisher.publish(it) }

        val client = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        assertEquals(stored, client.query(listOf(Filter(kinds = listOf(1))), timeoutMillis = 1_000))
    }

    @Test
    fun `forged events from a relay are dropped`() = runTest {
        val relay = InMemoryRelay()
        val client = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val received = mutableListOf<NostrEvent>()
        val eose = CompletableDeferred<Unit>()
        val subscription = client.subscribe(Filter(), onEose = { eose.complete(Unit) }) { received.add(it) }
        withTimeoutOrNull(1_000) { eose.await() }

        val forged = claim("real").copy(content = "forged")
        relay.broadcastRaw(RelayMessage.Event(subscription.id, forged).encode())
        relay.broadcastRaw("this is not a frame")

        assertTrue(received.isEmpty())
    }

    @Test
    fun `a NOTICE is surfaced rather than dropped`() = runTest {
        val relay = InMemoryRelay()
        val client = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        relay.broadcastRaw(RelayMessage.Notice("rate limited").encode())
        // The pump is a background coroutine; let it drain.
        assertNotNull(withTimeoutOrNull(1_000) {
            while (client.lastNotice.value == null) kotlinx.coroutines.yield()
            client.lastNotice.value
        })
        assertEquals("rate limited", client.lastNotice.value)
    }

    @Test
    fun `subscription ids are unique`() {
        val client = RelayClient(InMemoryRelay().newTransport(), kotlinx.coroutines.GlobalScope)
        val ids = List(50) { client.newSubscriptionId() }
        assertEquals(50, ids.toSet().size)
        assertTrue(ids.all { it.length <= 64 })
    }

    @Test
    fun `EOSE distinguishes a complete empty query from silence`() = runTest {
        val complete = RelayClient(InMemoryRelay().newTransport(), backgroundScope).also { it.connect() }
        assertEquals(RelayQueryResult(emptyList(), true), complete.queryResult(listOf(Filter()), 500))
        val transport = object : RelayTransport {
            override val incoming = kotlinx.coroutines.flow.emptyFlow<String>()
            override suspend fun connect() = Unit
            override suspend fun send(text: String) = Unit
            override suspend fun close() = Unit
        }
        val silent = RelayClient(transport, backgroundScope).also { it.connect() }
        assertEquals(RelayQueryResult(emptyList(), false), silent.queryResult(listOf(Filter()), 500))
    }

    @Test
    fun `CLOSED returns partial events without treating the backlog as complete`() = runTest {
        val relay = InMemoryRelay()
        val delegate = relay.newTransport()
        val event = claim("partial")
        val transport = object : RelayTransport by delegate {
            override suspend fun send(text: String) {
                when (val message = parseClientMessage(text)) {
                    is ClientMessage.Req -> {
                        relay.broadcastRaw(RelayMessage.Event(message.subscriptionId, event).encode())
                        relay.broadcastRaw(RelayMessage.Closed(message.subscriptionId, "rate-limited").encode())
                    }
                    else -> delegate.send(text)
                }
            }
        }
        val client = RelayClient(transport, backgroundScope).also { it.connect() }
        assertEquals(RelayQueryResult(listOf(event), false), client.queryResult(listOf(Filter()), 500))
    }

    @Test
    fun `cancelling a query still closes its subscription`() = runTest {
        val sent = mutableListOf<ClientMessage>()
        val transport = object : RelayTransport {
            override val incoming = kotlinx.coroutines.flow.emptyFlow<String>()
            override suspend fun connect() = Unit
            override suspend fun close() = Unit
            override suspend fun send(text: String) { parseClientMessage(text)?.let { sent.add(it) } }
        }
        val client = RelayClient(transport, backgroundScope).also { it.connect() }
        val query = async { client.queryResult(listOf(Filter())) }
        testScheduler.runCurrent()
        query.cancel()
        query.join()
        val req = sent.filterIsInstance<ClientMessage.Req>().single()
        assertEquals(req.subscriptionId, sent.filterIsInstance<ClientMessage.Close>().single().subscriptionId)
    }
}
