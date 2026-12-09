package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectingRelayTransportTest {

    private val author = KeyGen.randomSigner()

    private fun note(content: String): NostrEvent = author.signBlocking(
        UnsignedEvent(kind = 1, createdAt = System.currentTimeMillis() / 1000, tags = emptyList(), content = content),
    )

    @Test
    fun `an event stored while the socket was dead arrives on the replacement socket`() = runTest {
        val relay = InMemoryRelay()
        val sockets = CopyOnWriteArrayList<RelayTransport>()
        val transport = ReconnectingRelayTransport({ relay.newTransport().also { sockets += it } }, backgroundScope)
        val client = RelayClient(transport, backgroundScope)
        client.connect()
        val seen = CopyOnWriteArrayList<String>()
        client.subscribe(Filter(kinds = listOf(1))) { seen += it.id }

        // The OS destroys the socket (Android 17, app in the background)...
        sockets.single().close()
        // ...and the answer lands on the relay while nothing is listening.
        val answer = note("answer")
        relay.inject(answer)

        withTimeout(10_000) { while (answer.id !in seen) delay(10) }
        assertEquals(2, transport.connections)
    }

    @Test
    fun `a subscription closed before the socket died is not asked for again`() = runTest {
        val relay = InMemoryRelay()
        val sockets = CopyOnWriteArrayList<RelayTransport>()
        val transport = ReconnectingRelayTransport({ relay.newTransport().also { sockets += it } }, backgroundScope)
        val client = RelayClient(transport, backgroundScope)
        client.connect()
        val closedOne = CopyOnWriteArrayList<String>()
        val openOne = CopyOnWriteArrayList<String>()
        client.subscribe(Filter(kinds = listOf(1))) { closedOne += it.id }.close()
        client.subscribe(Filter(kinds = listOf(1))) { openOne += it.id }

        sockets.single().close()
        val later = note("later")
        relay.inject(later)

        withTimeout(10_000) { while (later.id !in openOne) delay(10) }
        assertTrue(closedOne.isEmpty())
    }

    @Test
    fun `a relay that cannot be reached at all fails the first connect at once`() = runTest {
        val transport = ReconnectingRelayTransport({
            object : RelayTransport {
                override val incoming: Flow<String> = emptyFlow()
                override suspend fun connect(): Unit = throw IOException("no route to host")
                override suspend fun send(text: String): Unit = throw IOException("no route to host")
                override suspend fun close() = Unit
            }
        }, backgroundScope)
        assertFailsWith<IOException> { transport.connect() }
    }

    /** A socket that, like OkHttp's, refuses frames once it has died. */
    private class Socket(private val port: RelayTransport) : RelayTransport by port {
        @Volatile var dead = false
        override suspend fun send(text: String) {
            if (dead) throw IOException("socket closed")
            port.send(text)
        }
        suspend fun die() {
            dead = true
            port.close()
        }
    }

    @Test
    fun `a publish on a socket that just died goes out on its replacement`() = runTest {
        val relay = InMemoryRelay()
        val sockets = CopyOnWriteArrayList<Socket>()
        var attempts = 0
        val transport = ReconnectingRelayTransport({
            attempts += 1
            val socket = Socket(relay.newTransport()).also { sockets += it }
            // The first replacement fails, as a network still blocked would.
            if (attempts == 2) {
                object : RelayTransport by socket {
                    override suspend fun connect(): Unit = throw IOException("network blocked")
                }
            } else {
                socket
            }
        }, backgroundScope)
        val client = RelayClient(transport, backgroundScope)
        client.connect()
        sockets.first().die()

        val result = client.publish(note("sent after coming back"), timeoutMillis = 10_000)
        assertTrue(result is PublishResult.Accepted, "got $result")
        assertEquals(3, attempts)
        assertEquals(2, transport.connections)
    }

    // ---- backoff, wake, and close() racing a connect ----------------------

    /** A socket whose connect can be held open or made to fail, and which says whether it was left open. */
    private class FakeSocket(
        private val gate: CompletableDeferred<Unit>? = null,
        private val failConnect: Boolean = false,
    ) : RelayTransport {
        private val channel = Channel<String>(Channel.UNLIMITED)
        override val incoming: Flow<String> = channel.receiveAsFlow()
        @Volatile var connected = false
        @Volatile var closed = false
        val leaked: Boolean get() = connected && !closed

        override suspend fun connect() {
            // Not cancellable, like a TCP handshake already under way.
            gate?.let { withContext(NonCancellable) { it.await() } }
            if (failConnect) throw IOException("network blocked")
            connected = true
        }

        override suspend fun send(text: String) {
            if (closed) throw IOException("socket closed")
        }

        override suspend fun close() {
            closed = true
            channel.close()
        }
    }

    private suspend fun TestScope.waitFor(what: String, condition: () -> Boolean) {
        withTimeout(600_000) { while (!condition()) delay(50) }
        assertTrue(condition(), what)
    }

    @Test
    fun `the default retry delay stays short for five failures, then grows to a one-minute cap`() {
        val delays = (1..10).map { ReconnectingRelayTransport.defaultRetryDelay(it) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), delays)
        assertEquals(60_000L, ReconnectingRelayTransport.defaultRetryDelay(1_000))
    }

    @Test
    fun `retries back off while the network is blocked and start over after a success`() = runTest {
        var blocked = false
        val attempts = CopyOnWriteArrayList<Long>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val transport = ReconnectingRelayTransport({
            attempts += testScheduler.currentTime
            FakeSocket(failConnect = blocked).also { sockets += it }
        }, backgroundScope, now = { testScheduler.currentTime })
        transport.connect()

        // A socket that held: its drop is not itself a failure.
        delay(ReconnectingRelayTransport.STABLE_CONNECTION_MS)
        blocked = true
        sockets.last().close()
        waitFor("eight attempts after the drop") { attempts.size >= 9 }
        val gaps = attempts.drop(1).zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L, 10_000L, 20_000L), gaps.take(7))

        // The network comes back: the next retry connects...
        blocked = false
        waitFor("reconnected") { transport.connections == 2 }
        // ...and a later drop, once that socket has held, starts the backoff over.
        delay(ReconnectingRelayTransport.STABLE_CONNECTION_MS)
        blocked = true
        attempts.clear()
        sockets.last().close()
        waitFor("three attempts after the second drop") { attempts.size >= 3 }
        assertEquals(listOf(1_000L), attempts.zipWithNext { a, b -> b - a }.take(1))
        transport.close()
    }

    /** Review 2026-12-08 M24: a relay that accepts every socket and hangs up at once. */
    @Test
    fun `a relay that accepts and drops at once is retried with backoff, not in a spin`() = runTest {
        val attempts = CopyOnWriteArrayList<Long>()
        val transport = ReconnectingRelayTransport({
            attempts += testScheduler.currentTime
            val socket = FakeSocket()
            object : RelayTransport by socket {
                override suspend fun connect() {
                    socket.connect()
                    socket.close() // accepted, then dropped
                }
            }
        }, backgroundScope, now = { testScheduler.currentTime })
        transport.connect()

        waitFor("six reopens") { attempts.size >= 7 }
        val gaps = attempts.zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L, 10_000L), gaps.take(6))
        transport.close()
    }

    @Test
    fun `wake retries at once and starts the backoff over`() = runTest {
        var blocked = false
        val attempts = CopyOnWriteArrayList<Long>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val transport = ReconnectingRelayTransport({
            attempts += testScheduler.currentTime
            FakeSocket(failConnect = blocked).also { sockets += it }
        }, backgroundScope)
        transport.connect()
        blocked = true
        sockets.last().close()
        // Seven failures in: the next wait is 20 s.
        waitFor("seven failed attempts") { attempts.size >= 8 }
        val before = attempts.size
        val wokenAt = testScheduler.currentTime
        transport.wake()
        waitFor("an attempt straight after wake") { attempts.size > before }
        assertTrue(attempts[before] - wokenAt < 1_000, "retried ${attempts[before] - wokenAt} ms after wake")
        waitFor("the attempt after that") { attempts.size > before + 1 }
        assertEquals(1_000L, attempts[before + 1] - attempts[before], "backoff starts over after wake")
        transport.close()
    }

    @Test
    fun `close during the first connect leaves no socket open`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val socket = FakeSocket(gate = gate)
        val transport = ReconnectingRelayTransport({ socket }, backgroundScope)
        val connecting = backgroundScope.launch { runCatching { transport.connect() } }
        delay(10)
        transport.close()
        gate.complete(Unit)
        connecting.join()
        delay(10)
        assertTrue(socket.connected, "the socket did connect")
        assertTrue(!socket.leaked, "a socket connected after close() must be closed")
    }

    @Test
    fun `close during a reconnect leaves no socket open`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val transport = ReconnectingRelayTransport({
            FakeSocket(gate = if (sockets.isEmpty()) null else gate).also { sockets += it }
        }, backgroundScope)
        transport.connect()
        sockets.single().close()
        waitFor("the replacement is connecting") { sockets.size == 2 }
        transport.close()
        gate.complete(Unit)
        delay(100)
        assertTrue(sockets[1].connected, "the replacement did connect")
        assertTrue(sockets.none { it.leaked }, "no socket may stay open after close()")
    }
}
