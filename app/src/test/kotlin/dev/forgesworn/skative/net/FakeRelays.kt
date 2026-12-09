package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.ClientMessage
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.RelayMessage
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.encode
import dev.forgesworn.skative.protocol.matches
import dev.forgesworn.skative.protocol.parseClientMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Just enough NIP-01 to drive [RelayPool]: stores what it is sent, answers a
 * REQ from that store then EOSE, and fans live events at open subscriptions.
 */
class FakeRelayServer(val url: String) {

    private val lock = Any()
    private val stored = mutableListOf<NostrEvent>()
    private val ports = mutableListOf<Port>()

    /** Set to reject every publish with this message. */
    var rejectPublishes: String? = null

    /** Set to reject only the publishes it names a reason for (null takes the event). */
    var rejectIf: ((NostrEvent) -> String?)? = null

    /** Set to swallow OK frames, to exercise the timeout path. */
    var dropOks: Boolean = false

    /** Set to answer every REQ with CLOSED and this message, as a relay refusing the read does. */
    var refuseReqs: String? = null

    /** How many transports this server has handed out, for reconnect assertions. */
    var connections: Int = 0
        private set

    private val requested = mutableListOf<List<Filter>>()
    private var closed = 0

    /** Every REQ this server was sent, oldest first, as its filters. */
    fun reqs(): List<List<Filter>> = synchronized(lock) { requested.toList() }

    /** How many CLOSE frames this server was sent. */
    fun closes(): Int = synchronized(lock) { closed }

    fun events(): List<NostrEvent> = synchronized(lock) { stored.toList() }

    fun seed(event: NostrEvent) {
        synchronized(lock) { stored.add(event) }
    }

    fun newTransport(): RelayTransport = Port().also { synchronized(lock) { ports.add(it) } }

    /** Pushes an event at every open subscription that matches it. */
    fun inject(event: NostrEvent) {
        synchronized(lock) { stored.add(event) }
        synchronized(lock) { ports.toList() }.forEach { it.deliver(event) }
    }

    /** Drops every connection, as a relay restarting would. */
    fun dropConnections() {
        synchronized(lock) { ports.toList().also { ports.clear() } }.forEach { it.hangUp() }
    }

    private inner class Port : RelayTransport {
        private val channel = Channel<String>(Channel.UNLIMITED)
        private val subscriptions = mutableMapOf<String, List<Filter>>()

        override val incoming: Flow<String> = channel.receiveAsFlow()

        override suspend fun connect() {
            connections++
        }

        override suspend fun close() {
            synchronized(lock) { ports.remove(this) }
            channel.close()
        }

        override suspend fun send(text: String) {
            when (val message = parseClientMessage(text)) {
                is ClientMessage.Event -> publish(message.event)
                is ClientMessage.Req -> req(message)
                is ClientMessage.Close -> synchronized(lock) {
                    closed++
                    subscriptions.remove(message.subscriptionId)
                }
                else -> Unit
            }
        }

        fun hangUp() {
            channel.close()
        }

        private fun publish(event: NostrEvent) {
            val rejection = rejectPublishes ?: rejectIf?.invoke(event)
            if (rejection != null) {
                if (!dropOks) channel.trySend(RelayMessage.Ok(event.id, false, rejection).encode())
                return
            }
            synchronized(lock) { stored.add(event) }
            if (!dropOks) channel.trySend(RelayMessage.Ok(event.id, true, "").encode())
        }

        private fun req(message: ClientMessage.Req) {
            val refusal = refuseReqs
            if (refusal != null) {
                channel.trySend(RelayMessage.Closed(message.subscriptionId, refusal).encode())
                return
            }
            val backlog = synchronized(lock) {
                requested.add(message.filters)
                subscriptions[message.subscriptionId] = message.filters
                stored.filter { event -> message.filters.any { it.matches(event) } }
            }
            backlog.forEach { channel.trySend(RelayMessage.Event(message.subscriptionId, it).encode()) }
            channel.trySend(RelayMessage.Eose(message.subscriptionId).encode())
        }

        fun deliver(event: NostrEvent) {
            val matching = synchronized(lock) {
                subscriptions.entries.filter { (_, filters) -> filters.any { it.matches(event) } }.map { it.key }
            }
            matching.forEach { channel.trySend(RelayMessage.Event(it, event).encode()) }
        }
    }
}

/** A transport whose connect always throws, standing in for a relay that is down. */
class DeadTransport : RelayTransport {
    override val incoming: Flow<String> = Channel<String>(Channel.UNLIMITED).receiveAsFlow()
    override suspend fun connect() = throw java.io.IOException("no route to host")
    override suspend fun send(text: String) = throw java.io.IOException("not connected")
    override suspend fun close() = Unit
}

/**
 * A relay that accepts the connection and hangs up immediately, which is what
 * an overloaded or rate-limiting relay does. The pool used to read that as a
 * success and reset its backoff, so it reconnected in a tight loop forever.
 */
class FlappingTransport : RelayTransport {
    override val incoming: Flow<String> = kotlinx.coroutines.flow.emptyFlow()
    override suspend fun connect() = Unit
    override suspend fun send(text: String) = Unit
    override suspend fun close() = Unit
}

/**
 * A relay that connects and then never says anything: no OK, no EOSE, no
 * hang-up. What relay.damus.io did to a profile lookup on 2026-10-01.
 */
class SilentTransport : RelayTransport {
    override val incoming: Flow<String> = Channel<String>(Channel.UNLIMITED).receiveAsFlow()
    override suspend fun connect() = Unit
    override suspend fun send(text: String) = Unit
    override suspend fun close() = Unit
}
