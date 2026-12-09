package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Partial query results remain useful for feeds, but cannot prove a profile is absent. */
data class RelayQueryResult(val events: List<NostrEvent>, val complete: Boolean)

/**
 * A relay socket, abstracted so `:protocol` stays pure JVM.
 *
 * `:app` supplies the OkHttp WebSocket implementation; the tests supply an
 * in-memory one. [incoming] is a hot stream of raw text frames -- it is
 * collected exactly once, by [RelayClient], so an implementation backed by a
 * buffered channel is both sufficient and preferable to a `SharedFlow` that
 * would drop frames arriving before the collector attaches.
 */
interface RelayTransport {
    val incoming: Flow<String>
    suspend fun connect()
    suspend fun send(text: String)
    suspend fun close()
}

/** What a relay did with a published event. */
sealed interface PublishResult {
    /** `["OK", id, true, message]`. */
    data class Accepted(val message: String) : PublishResult

    /** `["OK", id, false, message]` -- the message carries the NIP-01 reason prefix. */
    data class Rejected(val message: String) : PublishResult

    /** No OK arrived inside the timeout. The event may or may not have landed. */
    data object TimedOut : PublishResult
}

/** A live subscription. Closing it sends CLOSE and stops the callbacks. */
interface Subscription {
    val id: String
    suspend fun close()
}

/**
 * NIP-01 client over a [RelayTransport]: subscriptions with callbacks, and
 * publishes that wait for the relay's OK.
 *
 * There is no reconnect logic here on purpose. Reconnection is a policy
 * decision that depends on app lifecycle and network state, which is Android's
 * to know; this class owns the protocol only, and a transport that has died
 * surfaces as timeouts rather than being papered over.
 */
class RelayClient(
    private val transport: RelayTransport,
    private val scope: CoroutineScope,
    /**
     * Whether to drop events whose id or signature does not check out. On by
     * default: a relay is not trusted, and an unverified event reaching the
     * claim parser would let any relay operator forge a friend's vouch.
     */
    private val verifyEvents: Boolean = true,
) {
    private val subscriptions = ConcurrentHashMap<String, Handlers>()
    private val pendingOk = ConcurrentHashMap<String, CompletableDeferred<PublishResult>>()
    private val counter = AtomicLong(0)
    private var pump: Job? = null

    private val _notices = MutableStateFlow<String?>(null)

    /** The last NOTICE the relay sent, for surfacing in a diagnostics screen. */
    val lastNotice: StateFlow<String?> = _notices

    private class Handlers(
        val onEvent: (NostrEvent) -> Unit,
        val onEose: () -> Unit,
        val onClosed: (String) -> Unit,
    )

    /** Connects the transport and starts consuming frames. Idempotent. */
    suspend fun connect() {
        if (pump?.isActive == true) return
        transport.connect()
        val started = CompletableDeferred<Unit>()
        pump = scope.launch {
            transport.incoming
                .onStart { started.complete(Unit) }
                .collect { handle(it) }
        }
        started.await()
    }

    /**
     * Opens a subscription. [onEvent] fires per matching event, [onEose] once
     * the stored backlog is exhausted, [onClosed] if the relay drops it.
     */
    suspend fun subscribe(
        filters: List<Filter>,
        subscriptionId: String = newSubscriptionId(),
        onEose: () -> Unit = {},
        onClosed: (String) -> Unit = {},
        onEvent: (NostrEvent) -> Unit,
    ): Subscription {
        subscriptions[subscriptionId] = Handlers(onEvent, onEose, onClosed)
        transport.send(ClientMessage.Req(subscriptionId, filters).encode())
        return object : Subscription {
            override val id = subscriptionId
            override suspend fun close() {
                if (subscriptions.remove(subscriptionId) != null) {
                    runCatching { transport.send(ClientMessage.Close(subscriptionId).encode()) }
                }
            }
        }
    }

    suspend fun subscribe(
        filter: Filter,
        subscriptionId: String = newSubscriptionId(),
        onEose: () -> Unit = {},
        onClosed: (String) -> Unit = {},
        onEvent: (NostrEvent) -> Unit,
    ): Subscription = subscribe(listOf(filter), subscriptionId, onEose, onClosed, onEvent)

    /**
     * Publishes [event] and waits up to [timeoutMillis] for the matching OK.
     *
     * A relay that never answers yields [PublishResult.TimedOut] rather than an
     * exception: "we do not know" is a real outcome for a fire-and-forget
     * protocol, and the caller's retry decision differs from its decision on an
     * outright rejection.
     */
    suspend fun publish(event: NostrEvent, timeoutMillis: Long = DEFAULT_TIMEOUT_MS): PublishResult {
        val waiter = CompletableDeferred<PublishResult>()
        pendingOk[event.id] = waiter
        try {
            transport.send(ClientMessage.Event(event).encode())
            return withTimeoutOrNull(timeoutMillis) { waiter.await() } ?: PublishResult.TimedOut
        } finally {
            pendingOk.remove(event.id)
        }
    }

    /**
     * Subscribes, collects everything up to EOSE, closes and returns it. The
     * one-shot query shape most of the app wants.
     */
    suspend fun query(filters: List<Filter>, timeoutMillis: Long = DEFAULT_TIMEOUT_MS): List<NostrEvent> =
        queryResult(filters, timeoutMillis).events

    /** Complete means EOSE, never a timeout or a relay refusing the subscription. */
    suspend fun queryResult(filters: List<Filter>, timeoutMillis: Long = DEFAULT_TIMEOUT_MS): RelayQueryResult {
        val collected = mutableListOf<NostrEvent>()
        val done = CompletableDeferred<Boolean>()
        val subscription = subscribe(
            filters = filters,
            onEose = { done.complete(true) },
            onClosed = { done.complete(false) },
            onEvent = { synchronized(collected) { collected.add(it) } },
        )
        try {
            val complete = withTimeoutOrNull(timeoutMillis) { done.await() } ?: false
            return RelayQueryResult(synchronized(collected) { collected.toList() }, complete)
        } finally {
            subscription.close()
        }
    }

    suspend fun close() {
        pump?.cancel()
        pump = null
        subscriptions.clear()
        pendingOk.values.forEach { it.complete(PublishResult.TimedOut) }
        pendingOk.clear()
        transport.close()
    }

    fun newSubscriptionId(): String = "sk${counter.incrementAndGet()}-${Entropy.bytes(6).toHex()}"

    private fun handle(text: String) {
        when (val message = RelayMessage.parse(text)) {
            is RelayMessage.Event -> {
                val handlers = subscriptions[message.subscriptionId] ?: return
                if (verifyEvents && !message.event.verify()) return
                handlers.onEvent(message.event)
            }
            is RelayMessage.Eose -> subscriptions[message.subscriptionId]?.onEose?.invoke()
            is RelayMessage.Closed -> {
                subscriptions.remove(message.subscriptionId)?.onClosed?.invoke(message.message)
            }
            is RelayMessage.Ok -> {
                val result = if (message.accepted) {
                    PublishResult.Accepted(message.message)
                } else {
                    PublishResult.Rejected(message.message)
                }
                pendingOk[message.eventId]?.complete(result)
            }
            is RelayMessage.Notice -> _notices.value = message.message
            is RelayMessage.Auth, null -> Unit
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000
    }
}
