package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.PublishResult
import dev.forgesworn.skative.protocol.RelayClient
import dev.forgesworn.skative.protocol.RelayTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** What the pool believes about one relay. */
enum class RelayHealth { CONNECTING, CONNECTED, UNREACHABLE }

/** A subscription across every relay in the pool. */
interface PoolSubscription {
    val id: String
    suspend fun close()
}

/**
 * Every relay Skative talks to, as one thing.
 *
 * A relay is a rumour, not an authority: the same event usually arrives from
 * several of them, and any one of them can be down, slow, or lying. So the
 * pool fans a publish out to all of them and reports what each said
 * separately -- "published" means at least one relay took it, which the caller
 * decides -- and it merges subscriptions with a dedupe on event id, because
 * the UI must not show a friend's claim three times because three relays
 * carry it.
 *
 * Reconnection lives here rather than in [RelayClient] (which deliberately has
 * none): the retry policy needs to know about app lifecycle and network state,
 * which is Android's to know.
 */
class RelayPool(
    private val scope: CoroutineScope,
    initialRelays: List<String> = DEFAULT_RELAYS,
    private val transportFactory: (String) -> RelayTransport,
    /** Backoff schedule, as a function of the consecutive-failure count. */
    private val reconnectDelayMillis: (Int) -> Long = ::defaultBackoff,
    /** How long a connection must hold before it counts as evidence the relay is well. */
    private val stableConnectionMillis: Long = STABLE_CONNECTION_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val entries = ConcurrentHashMap<String, Entry>()
    private val subscriptions = ConcurrentHashMap<String, PoolSubscriptionState>()
    private val lock = Any()
    private var counter = 0L

    private val _relays = MutableStateFlow(initialRelays.map(::normaliseRelayUrl).distinct())
    val relays: StateFlow<List<String>> = _relays.asStateFlow()

    private val _health = MutableStateFlow<Map<String, RelayHealth>>(emptyMap())

    /** Per-relay connection state, for a diagnostics line in Settings. */
    val health: StateFlow<Map<String, RelayHealth>> = _health.asStateFlow()

    init {
        _relays.value.forEach { open(it) }
    }

    /** Replaces the relay list, opening what is new and closing what has gone. */
    fun setRelays(urls: List<String>) {
        val wanted = urls.map(::normaliseRelayUrl).distinct()
        _relays.value = wanted
        (entries.keys - wanted.toSet()).forEach { url ->
            entries.remove(url)?.let { entry ->
                entry.job.cancel()
                val client = entry.client
                // Cancelling the job does not guarantee the transport's
                // `onClosed` callback runs before this returns, so the
                // client this relay was using is dropped from every
                // subscription's `open` map here too, not only there.
                if (client != null) subscriptions.values.forEach { it.dropClient(client) }
                scope.launch { runCatching { client?.close() } }
            }
            _health.value = _health.value - url
        }
        wanted.filter { !entries.containsKey(it) }.forEach { open(it) }
    }

    /**
     * Publishes to every relay and reports each answer.
     *
     * A relay that is not connected yields [PublishResult.TimedOut] rather than
     * an exception: from the caller's point of view "we do not know whether it
     * landed" is the same outcome as a relay that never sent an OK, and the
     * outbox's retry decision is the same either way.
     */
    suspend fun publish(
        event: NostrEvent,
        timeoutMillis: Long = RelayClient.DEFAULT_TIMEOUT_MS,
    ): Map<String, PublishResult> = coroutineScope {
        val snapshot = entries.entries.toList()
        val results = snapshot.map { (url, entry) ->
            async {
                val client = entry.client
                url to if (client == null) {
                    PublishResult.TimedOut
                } else {
                    runCatching { client.publish(event, timeoutMillis) }.getOrDefault(PublishResult.TimedOut)
                }
            }
        }.awaitAll()
        results.toMap()
    }

    /** Whether a publish counts as landed: at least one relay said yes. */
    fun anyAccepted(results: Map<String, PublishResult>): Boolean =
        results.values.any { it is PublishResult.Accepted }

    /**
     * Subscribes on every relay, now and as they connect, delivering each
     * distinct event once.
     */
    suspend fun subscribe(
        filters: List<Filter>,
        onEose: () -> Unit = {},
        onEvent: (NostrEvent) -> Unit,
    ): PoolSubscription {
        val id = newSubscriptionId()
        val state = PoolSubscriptionState(id, filters, onEose, onEvent)
        subscriptions[id] = state
        entries.values.forEach { entry -> entry.client?.let { runCatching { state.openOn(it) } } }
        return object : PoolSubscription {
            override val id: String = state.id
            override suspend fun close() {
                subscriptions.remove(state.id)
                state.closeEverywhere()
            }
        }
    }

    /** A one-shot query merged across relays, deduplicated by event id. */
    suspend fun query(
        filters: List<Filter>,
        timeoutMillis: Long = RelayClient.DEFAULT_TIMEOUT_MS,
    ): List<NostrEvent> = coroutineScope {
        entries.values.toList()
            .map { entry ->
                async {
                    entry.client?.let { runCatching { it.query(filters, timeoutMillis) }.getOrDefault(emptyList()) }
                        ?: emptyList()
                }
            }
            .awaitAll()
            .flatten()
            .distinctBy { it.id }
    }

    /**
     * A one-shot query that also says who finished answering, bounded by
     * [timeoutMillis]; events from a relay that ran out of time are kept.
     *
     * A relay that is slow, connecting, or cannot be reached at all is the
     * same thing here: it did not say what it holds. They are listed in
     * [PoolQueryResult.unanswered], so a caller waiting on them can say which.
     */
    suspend fun queryResult(filters: List<Filter>, timeoutMillis: Long = RelayClient.DEFAULT_TIMEOUT_MS): PoolQueryResult = coroutineScope {
        val answers = entries.entries.toList().map { (url, entry) ->
            async {
                val result = try {
                    entry.client?.queryResult(filters, timeoutMillis)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
                url to result
            }
        }.awaitAll()
        val unanswered = answers.filter { (_, result) -> result?.complete != true }.map { it.first }
        PoolQueryResult(
            events = answers.flatMap { it.second?.events.orEmpty() }.distinctBy { it.id },
            complete = answers.isNotEmpty() && unanswered.isEmpty(),
            answered = answers.size > unanswered.size,
            unanswered = unanswered,
        )
    }

    /**
     * Asks every connected relay and returns the first event [accept] takes,
     * without waiting for the rest.
     *
     * [query] and [queryResult] wait for every relay, so one silent relay
     * (relay.damus.io, on 2026-10-01) holds every answer for the full
     * timeout. Here the first relay with something wins; the others finish
     * (or time out) on their own and are ignored. [FirstQueryResult.queried]
     * names the relays that were connected to be asked.
     */
    suspend fun queryFirst(
        filters: List<Filter>,
        timeoutMillis: Long = RelayClient.DEFAULT_TIMEOUT_MS,
        accept: (NostrEvent) -> Boolean = { true },
    ): FirstQueryResult {
        val asked = entries.entries.toList().mapNotNull { (url, entry) -> entry.client?.let { url to it } }
        if (asked.isEmpty()) return FirstQueryResult(null, null, emptyList())
        val found = CompletableDeferred<Pair<String, NostrEvent>?>()
        val remaining = java.util.concurrent.atomic.AtomicInteger(asked.size)
        asked.forEach { (url, client) ->
            scope.launch {
                try {
                    client.queryResult(filters, timeoutMillis).events.firstOrNull(accept)?.let { found.complete(url to it) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A relay that errors is a relay that said nothing.
                } finally {
                    if (remaining.decrementAndGet() == 0) found.complete(null)
                }
            }
        }
        val hit = found.await()
        return FirstQueryResult(hit?.second, hit?.first, asked.map { it.first })
    }

    /**
     * Suspends until at least one relay is connected, or the timeout expires.
     *
     * Connecting is asynchronous, so a publish issued in the same breath as the
     * pool was built would otherwise report every relay as timed out. Callers
     * that can wait -- the outbox, a test -- wait here first.
     */
    suspend fun awaitReady(timeoutMillis: Long = 10_000): Boolean = withTimeoutOrNull(timeoutMillis) {
        health.first { states -> states.values.any { it == RelayHealth.CONNECTED } }
        true
    } ?: false

    /**
     * Nudges every relay that is waiting on a backoff, e.g. when Wi-Fi comes
     * back.
     *
     * Only the ones that are actually waiting. A wake queued on a connected
     * entry sits in its conflated channel and fires the instant that connection
     * next drops, which skips the backoff exactly when it is most needed.
     */
    fun wakeAll() {
        entries.values.filter { it.client == null }.forEach { it.wake.trySend(Unit) }
    }

    suspend fun close() {
        entries.values.forEach { entry ->
            entry.job.cancel()
            runCatching { entry.client?.close() }
        }
        entries.clear()
        subscriptions.clear()
    }

    // ---- internals -------------------------------------------------------

    private fun open(url: String) {
        val entry = Entry(url)
        entries[url] = entry
        entry.job = scope.launch { entry.run() }
    }

    private fun newSubscriptionId(): String = synchronized(lock) { "pool${++counter}" }

    private inner class Entry(val url: String) {
        @Volatile
        var client: RelayClient? = null

        val wake = Channel<Unit>(Channel.CONFLATED)

        lateinit var job: Job

        suspend fun run() {
            var failures = 0
            while (scope.isActive) {
                setHealth(url, RelayHealth.CONNECTING)
                val closed = CompletableDeferred<Unit>()
                val transport = runCatching { WatchedTransport(transportFactory(url)) { closed.complete(Unit) } }
                    .getOrNull()
                val relayClient = transport?.let { RelayClient(it, scope) }
                val connected = relayClient != null && runCatching { relayClient.connect() }.isSuccess

                if (connected && entries[url] !== this) {
                    // setRelays (or a later reopen of this same url) already
                    // moved on without this entry while `connect()` was in
                    // flight: cancelling a job is cooperative and does not
                    // stop a suspend call that has already passed its last
                    // cancellation checkpoint. Registering this client now
                    // would leave a live socket that no subscription's `open`
                    // map ever drops and nothing ever closes (review round 6
                    // follow-up).
                    runCatching { relayClient?.close() }
                    return
                }

                if (connected) {
                    client = relayClient
                    setHealth(url, RelayHealth.CONNECTED)
                    val connectedAt = now()
                    subscriptions.values.forEach { runCatching { it.openOn(relayClient!!) } }
                    closed.await()
                    client = null
                    // The client that just closed no longer belongs in any
                    // subscription's `open` map -- left there, it is a dead
                    // entry that accumulates one more of itself every
                    // reconnect for the life of the subscription (review
                    // round 6).
                    subscriptions.values.forEach { it.dropClient(relayClient!!) }
                    // Connecting is not the same as staying connected. An
                    // overloaded relay accepts the socket and hangs up
                    // immediately; counting that as a success reset the backoff
                    // and turned reconnection into a spin loop on the phone's
                    // battery. Only a connection that held counts.
                    if (now() - connectedAt >= stableConnectionMillis) failures = 0 else failures++
                } else {
                    failures++
                    setHealth(url, RelayHealth.UNREACHABLE)
                }
                runCatching { relayClient?.close() }
                if (!scope.isActive) return
                waitBeforeRetry(reconnectDelayMillis(failures.coerceAtLeast(1)))
            }
        }

        /**
         * Sleeps for the backoff, or wakes early if the network came back.
         *
         * withTimeoutOrNull rather than a select over an `async { delay }`:
         * that async was launched in the pool's own scope and never cancelled
         * when the wake won the race, so every early reconnect left a sleeping
         * coroutine behind for the life of the process.
         */
        private suspend fun waitBeforeRetry(millis: Long) {
            withTimeoutOrNull(millis) { wake.receive() }
        }
    }

    private fun setHealth(url: String, health: RelayHealth) {
        _health.update { it + (url to health) }
    }

    private inner class PoolSubscriptionState(
        val id: String,
        val filters: List<Filter>,
        val onEose: () -> Unit,
        val onEvent: (NostrEvent) -> Unit,
    ) {
        private val seen = BoundedSeenSet(SEEN_CAP)
        private val open = ConcurrentHashMap<RelayClient, dev.forgesworn.skative.protocol.Subscription>()

        suspend fun openOn(client: RelayClient) {
            val subscription = client.subscribe(
                filters = filters,
                subscriptionId = id,
                onEose = { onEose() },
                onEvent = { event -> if (seen.add(event.id)) onEvent(event) },
            )
            open[client] = subscription
        }

        /** A relay client that has reconnected or closed no longer belongs here. */
        fun dropClient(client: RelayClient) {
            open.remove(client)
        }

        suspend fun closeEverywhere() {
            open.values.forEach { runCatching { it.close() } }
            open.clear()
        }
    }

    /** Wraps a transport so the pool learns when its socket has gone away. */
    private class WatchedTransport(
        private val delegate: RelayTransport,
        private val onClosed: () -> Unit,
    ) : RelayTransport {
        override val incoming: Flow<String> = delegate.incoming.onCompletion { onClosed() }
        override suspend fun connect() = delegate.connect()
        override suspend fun send(text: String) {
            RelayReqLog.log(text)
            delegate.send(text)
        }
        override suspend fun close() = delegate.close()
    }

    companion object {
        /** Decisions v0.2 section 8's relay set, which is also the update channel's. */
        val DEFAULT_RELAYS: List<String> = listOf(
            "wss://relay.trotters.cc",
            "wss://relay.damus.io",
            "wss://nos.lol",
        )

        /** How long a connection must hold before the backoff is cleared. */
        const val STABLE_CONNECTION_MS: Long = 30_000

        /** 1s doubling to a 60s ceiling, so a relay that is down is not hammered. */
        fun defaultBackoff(failures: Int): Long =
            (1_000L shl (failures - 1).coerceIn(0, 6)).coerceAtMost(60_000L)

        /**
         * The one way two relay URLs are compared: trailing slashes, and case
         * in the scheme and host, are not different relays. A path keeps its
         * case (it may mean something); a URL with no scheme is just
         * lowercased. Anything that asks "is this the same relay" or "is
         * this a default" goes through here -- see also
         * [dev.forgesworn.skative.identity.signInRelayOrder].
         */
        fun normaliseRelayUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd < 0) return trimmed.lowercase()
            val rest = trimmed.substring(schemeEnd + 3)
            val pathStart = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (pathStart < 0) rest else rest.substring(0, pathStart)
            val tail = if (pathStart < 0) "" else rest.substring(pathStart)
            return trimmed.substring(0, schemeEnd).lowercase() + "://" + authority.lowercase() + tail
        }

        /**
         * The host of a relay URL, without scheme, credentials, port or path
         * (an IPv6 literal keeps its brackets). What a log line or a failure
         * message names a relay by.
         */
        fun relayHost(url: String): String {
            val afterScheme = url.trim().substringAfter("://", url.trim())
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val hostAndPort = authority.substringAfterLast('@')
            return if (hostAndPort.startsWith("[")) {
                hostAndPort.substringBefore(']') + "]"
            } else {
                hostAndPort.substringBefore(':')
            }
        }

        /**
         * How many event ids one subscription remembers, to dedupe across
         * relays (review round 6): unbounded, `seen` grew for the life of the
         * subscription. Ten thousand is a friend feed's worth of events many
         * times over -- an id evicted to make room for a new one is one no
         * relay is likely to resend soon after.
         */
        const val SEEN_CAP: Int = 10_000
    }
}

/**
 * A capped, insertion-ordered "have I seen this id" set: the oldest id is
 * dropped to make room once [capacity] is exceeded, rather than letting the
 * set grow without bound for the life of a subscription (review round 6).
 *
 * Its own class, not inlined into [RelayPool.PoolSubscriptionState], so the
 * cap can be exercised directly rather than through a live pool and a socket.
 */
internal class BoundedSeenSet(private val capacity: Int) {
    private val lock = Any()
    private val ids = LinkedHashSet<String>()

    /** True the first time [id] is added; false if it was already present. */
    fun add(id: String): Boolean = synchronized(lock) {
        val added = ids.add(id)
        if (added && ids.size > capacity) {
            val oldest = ids.iterator()
            oldest.next()
            oldest.remove()
        }
        added
    }

    val size: Int get() = synchronized(lock) { ids.size }

    /** Read-only: whether [id] is currently remembered, without adding it. */
    fun contains(id: String): Boolean = synchronized(lock) { id in ids }
}

data class FirstQueryResult(
    /** The first event [RelayPool.queryFirst]'s `accept` took, or null when no relay had one. */
    val event: NostrEvent?,
    /** The relay that supplied it. */
    val from: String?,
    /** The relays that were connected, and so asked. */
    val queried: List<String>,
)

data class PoolQueryResult(
    val events: List<NostrEvent>,
    /** Every configured relay sent EOSE in time. */
    val complete: Boolean,
    /** At least one relay sent EOSE in time. */
    val answered: Boolean = complete,
    /** The configured relays that did not send EOSE in time: slow, connecting or unreachable. */
    val unanswered: List<String> = emptyList(),
)
