package dev.forgesworn.skative.protocol

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * An in-memory relay: enough of NIP-01 to exercise [RelayClient] and, in the
 * NIP-46 tests, to sit between a client and a simulated bunker.
 *
 * Stores every accepted event, answers REQ from that store then EOSE, and fans
 * live events out to every matching open subscription across every connected
 * transport. No AUTH, no NIP-11, no limits.
 */
class InMemoryRelay(
    /** Set to reject every publish, to exercise the OK-false path. */
    var rejectPublishes: String? = null,
    /** Set to swallow OK frames entirely, to exercise the timeout path. */
    var dropOks: Boolean = false,
) {
    private val lock = Any()
    private val stored = mutableListOf<NostrEvent>()
    private val ports = mutableListOf<Port>()

    /** Everything the relay has been asked to store, in arrival order. */
    fun events(): List<NostrEvent> = synchronized(lock) { stored.toList() }

    fun newTransport(): RelayTransport = Port().also { synchronized(lock) { ports.add(it) } }

    private inner class Port : RelayTransport {
        private val channel = Channel<String>(Channel.UNLIMITED)
        private val subscriptions = mutableMapOf<String, List<Filter>>()

        override val incoming: Flow<String> = channel.receiveAsFlow()

        override suspend fun connect() = Unit

        override suspend fun close() {
            synchronized(lock) { ports.remove(this) }
            channel.close()
        }

        override suspend fun send(text: String) {
            when (val message = parseClientMessage(text)) {
                is ClientMessage.Event -> handlePublish(message.event)
                is ClientMessage.Req -> handleReq(message)
                is ClientMessage.Close -> synchronized(lock) { subscriptions.remove(message.subscriptionId) }
                else -> Unit
            }
        }

        private fun handlePublish(event: NostrEvent) {
            val rejection = rejectPublishes
            if (rejection != null) {
                if (!dropOks) emit(RelayMessage.Ok(event.id, false, rejection).encode())
                return
            }
            synchronized(lock) { stored.add(event) }
            if (!dropOks) emit(RelayMessage.Ok(event.id, true, "").encode())
            fanOut(event)
        }

        private fun handleReq(message: ClientMessage.Req) {
            val backlog = synchronized(lock) {
                subscriptions[message.subscriptionId] = message.filters
                stored.filter { event -> message.filters.any { it.matches(event) } }
            }
            backlog.forEach { emit(RelayMessage.Event(message.subscriptionId, it).encode()) }
            emit(RelayMessage.Eose(message.subscriptionId).encode())
        }

        fun deliver(event: NostrEvent) {
            val matching = synchronized(lock) {
                subscriptions.entries.filter { (_, filters) -> filters.any { it.matches(event) } }.map { it.key }
            }
            matching.forEach { emit(RelayMessage.Event(it, event).encode()) }
        }

        fun emit(text: String) {
            channel.trySend(text)
        }
    }

    private fun fanOut(event: NostrEvent) {
        val snapshot = synchronized(lock) { ports.toList() }
        snapshot.forEach { it.deliver(event) }
    }

    /** Stores and fans out [event] as though a client had published it. */
    fun inject(event: NostrEvent) {
        synchronized(lock) { stored.add(event) }
        fanOut(event)
    }

    /** Pushes a raw frame at every connected client, for malformed-input tests. */
    fun broadcastRaw(text: String) {
        synchronized(lock) { ports.toList() }.forEach { it.emit(text) }
    }
}
