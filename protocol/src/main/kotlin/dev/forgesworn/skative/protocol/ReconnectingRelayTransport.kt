package dev.forgesworn.skative.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * A [RelayTransport] that outlives the socket under it: when one dies it opens
 * a fresh one from [factory] and sends every still-open REQ again, exactly as
 * it was first sent (same subscription id, same `since`).
 *
 * Built for NIP-46. A pairing, and the signing session after it, lives on
 * sockets the app opens itself rather than on [RelayClient]'s callers' pool,
 * and Android 17 destroys every TCP socket an app holds a few seconds after
 * it goes to the background ("Destroyed live tcp sockets for uids" in the
 * system log). Logging in means leaving Skative for My Signet, so the socket
 * that was waiting for My Signet's answer was gone before My Signet sent it,
 * and nothing ever listened again: the rider came back to "Waiting for My
 * Signet" and, three minutes later, "no signer answered the pairing QR"
 * although the answer was sitting on the relay. Re-sending the REQ with its
 * original `since` makes the relay hand that stored answer over.
 *
 * [RelayClient] keeps its "no reconnect here" rule: it sees one transport
 * whose frames simply keep coming. Frames sent while a replacement socket is
 * still being opened wait up to [sendWaitMillis] for it (and wake the retry
 * loop), then fail as an [IOException], which [RelayClient] and
 * [Nip46Client] already treat as "not sent on this relay".
 *
 * The first [connect] fails the way the wrapped transport's does, so a relay
 * that is unreachable from the start is still reported at once.
 *
 * Retries back off (see [defaultRetryDelay]) so a backgrounded app whose
 * network is blocked does not wake the radio every few seconds for the life
 * of the process; [wake] (the app coming back to the front) skips the wait
 * and starts the backoff over.
 *
 * Connecting is not the same as staying connected: a relay that accepts the
 * socket and hangs up at once used to be reopened straight away, forever, a
 * spin loop on the phone's battery. A socket that drops within
 * [stableConnectionMillis] counts as a failure, as in the app's relay pool.
 */
class ReconnectingRelayTransport(
    private val factory: () -> RelayTransport,
    private val scope: CoroutineScope,
    private val retryDelayMillis: (Int) -> Long = ::defaultRetryDelay,
    private val sendWaitMillis: Long = DEFAULT_SEND_WAIT_MS,
    private val stableConnectionMillis: Long = STABLE_CONNECTION_MS,
    /** A monotonic clock in milliseconds, for telling a socket that held from one that did not. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : RelayTransport {

    // Bounded, so a relay flooding the socket slows its reader (the OkHttp
    // transport's own buffer then fills and pushes back) rather than growing
    // this without limit.
    private val frames = Channel<String>(FRAME_BUFFER)
    override val incoming: Flow<String> = frames.receiveAsFlow()

    /** The socket frames go to right now; null while a replacement is being opened. */
    private val live = MutableStateFlow<RelayTransport?>(null)

    /** Open subscriptions, by id, as the REQ text first sent. Guarded by [subscriptionsLock]. */
    private val subscriptions = LinkedHashMap<String, String>()
    private val subscriptionsLock = Mutex()

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val connectLock = Mutex()
    @Volatile
    private var supervisor: Job? = null

    /** Set by [wake]: the next retry starts the backoff over. */
    @Volatile
    private var resetBackoff = false

    @Volatile
    private var closed = false

    /** How many sockets this transport has opened, including the first. For tests and logs. */
    @Volatile
    var connections: Int = 0
        private set

    override suspend fun connect() = connectLock.withLock {
        if (closed) throw IOException("relay transport is closed")
        if (supervisor != null) return@withLock
        val first = factory()
        try {
            first.connect()
        } catch (failure: Exception) {
            runCatching { first.close() }
            throw failure
        }
        // close() does not take connectLock, so it may have run while this
        // socket was opening and seen nothing to close.
        if (closed) {
            runCatching { first.close() }
            throw IOException("relay transport is closed")
        }
        connections += 1
        live.value = first
        supervisor = scope.launch { supervise(first) }
        if (closed) {
            live.value = null
            runCatching { first.close() }
        }
    }

    private suspend fun supervise(first: RelayTransport) {
        var socket = first
        // Sockets in a row that dropped before they had held for
        // [stableConnectionMillis]; the next reopen waits out their backoff.
        var shortLived = 0
        try {
            while (!closed) {
                val openedAt = now()
                // Ends normally when the socket closes or fails (the OkHttp
                // transport closes its channel on both).
                try {
                    socket.incoming.collect { frames.send(it) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed socket ends the same way as a closed one.
                }
                live.value = null
                runCatching { socket.close() }
                if (closed) return
                shortLived = if (now() - openedAt >= stableConnectionMillis) 0 else shortLived + 1
                val (next, failuresLeft) = reopen(shortLived) ?: return
                socket = next
                shortLived = failuresLeft
            }
        } finally {
            // Cancelled by close(), or closed while this socket was current:
            // never leave it open.
            withContext(NonCancellable) { runCatching { socket.close() } }
        }
    }

    /**
     * Opens a replacement socket and re-sends every open REQ, backing off
     * between failures. [priorFailures] is how many sockets in a row dropped
     * before they held: their backoff is waited out before the first attempt,
     * which is otherwise immediate. Returns the socket and the failure count
     * it was opened at, for the next drop to carry on from.
     */
    private suspend fun reopen(priorFailures: Int): Pair<RelayTransport, Int>? {
        var failures = priorFailures
        // A wake that arrived while the old socket was still up is spent:
        // the first attempt below is immediate anyway (or waits out a
        // short-lived socket's backoff, which a later wake still cuts short).
        wake.tryReceive()
        resetBackoff = false
        if (failures > 0) {
            withTimeoutOrNull(retryDelayMillis(failures)) { wake.receiveCatching() }
            if (resetBackoff) {
                resetBackoff = false
                failures = 0
            }
        }
        while (!closed) {
            currentCoroutineContext().ensureActive()
            val next = factory()
            val opened = try {
                next.connect()
                subscriptionsLock.withLock { subscriptions.values.forEach { next.send(it) } }
                true
            } catch (cancelled: CancellationException) {
                runCatching { next.close() }
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (opened && !closed) {
                connections += 1
                live.value = next
                // close() may have run between the check above and now, and
                // seen no live socket to close.
                if (closed) {
                    live.value = null
                    runCatching { next.close() }
                    return null
                }
                return next to failures
            }
            runCatching { next.close() }
            failures += 1
            withTimeoutOrNull(retryDelayMillis(failures)) { wake.receiveCatching() }
            if (resetBackoff) {
                resetBackoff = false
                failures = 0
            }
        }
        return null
    }

    override suspend fun send(text: String) {
        track(text)
        val socket = live.value ?: awaitSocket(except = null)
        try {
            socket.send(text)
        } catch (dead: IOException) {
            // The socket died but its reader has not noticed yet (OkHttp
            // refuses frames on a failed socket before it reports the
            // failure). Wait for its replacement rather than lose the frame.
            awaitSocket(except = socket).send(text)
        }
    }

    /** The live socket, once there is one other than [except]; wakes the retry loop to get it sooner. */
    private suspend fun awaitSocket(except: RelayTransport?): RelayTransport {
        wake.trySend(Unit)
        return withTimeoutOrNull(sendWaitMillis) {
            live.first { closed || (it != null && it !== except) }
        } ?: throw IOException("relay is reconnecting")
    }

    /** Remembers REQs (to replay on a new socket) and forgets them on CLOSE. */
    private suspend fun track(text: String) {
        // Only REQ and CLOSE matter; an EVENT frame is not worth parsing here.
        val head = text.trimStart().take(10)
        if (!head.contains("\"REQ\"") && !head.contains("\"CLOSE\"")) return
        when (val message = runCatching { parseClientMessage(text) }.getOrNull()) {
            is ClientMessage.Req -> subscriptionsLock.withLock { subscriptions[message.subscriptionId] = text }
            is ClientMessage.Close -> subscriptionsLock.withLock { subscriptions.remove(message.subscriptionId) }
            else -> Unit
        }
    }

    /**
     * Skips the current backoff, tries a new socket now and starts the
     * backoff over, e.g. when the app comes back to the front. Does nothing
     * while the socket is up.
     */
    fun wake() {
        resetBackoff = true
        wake.trySend(Unit)
    }

    override suspend fun close() {
        closed = true
        supervisor?.cancel()
        supervisor = null
        live.value?.let { runCatching { it.close() } }
        live.value = null
        wake.close()
        frames.close()
    }

    companion object {
        const val DEFAULT_SEND_WAIT_MS: Long = 5_000

        /** How long a socket must hold before its drop no longer counts as a failure (as `RelayPool`'s). */
        const val STABLE_CONNECTION_MS: Long = 30_000

        /** Frames held for the reader before the socket is made to wait; the OkHttp transport's own size. */
        private const val FRAME_BUFFER: Int = 4096

        /** Failures retried at no more than 5 s apart before the backoff grows. */
        const val FAST_RETRIES: Int = 5
        const val MAX_RETRY_DELAY_MS: Long = 60_000

        /**
         * 1 s, 2 s, 4 s, 5 s, 5 s -- a relay that blinked is back within
         * seconds -- then 10 s, 20 s, 40 s and every 60 s after, so a
         * backgrounded app with its network blocked is not retrying every
         * few seconds for the life of the process.
         */
        fun defaultRetryDelay(failures: Int): Long {
            val n = failures.coerceAtLeast(1)
            if (n <= FAST_RETRIES) return (1_000L shl (n - 1).coerceAtMost(3)).coerceAtMost(5_000L)
            val grown = 5_000L shl (n - FAST_RETRIES).coerceAtMost(4)
            return grown.coerceAtMost(MAX_RETRY_DELAY_MS)
        }
    }
}
