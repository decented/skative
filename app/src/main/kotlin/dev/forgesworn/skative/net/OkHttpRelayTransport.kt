package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.RelayTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The [RelayTransport] the app supplies to `:protocol`: one relay, one
 * WebSocket, one shot.
 *
 * Deliberately not reusable. A socket that has failed cannot be revived, and a
 * transport that pretended otherwise would leave [RelayPool]'s reconnect loop
 * with no way to tell a live connection from a dead one. The pool builds a
 * fresh instance per attempt.
 *
 * [incoming] closes when the socket does, which is exactly the signal the pool
 * waits on to start reconnecting.
 */
class OkHttpRelayTransport(
    private val url: String,
    private val client: OkHttpClient = defaultClient,
) : RelayTransport {

    /**
     * Frames waiting to be parsed.
     *
     * Deep, and written to with a *blocking* send. The reader below runs on
     * OkHttp's own thread while [dev.forgesworn.skative.protocol.RelayClient]
     * verifies a Schnorr signature per event on the other side, so the
     * consumer is always slower than the socket. The old 64-slot buffer with a
     * `trySend` did not slow the socket down when it filled -- it silently
     * dropped whatever arrived next, which on a backlog is a friend's claim or
     * a vouch, gone with nothing logged and nothing to retry.
     *
     * Back-pressure is the right answer instead: parking this one socket's
     * reader is what TCP flow control is for, and the relay stops sending. It
     * is bounded rather than unlimited so a relay that never stops cannot
     * grow the heap without limit.
     */
    private val frames = Channel<String>(FRAME_BUFFER)
    private val opened = CompletableDeferred<Unit>()

    @Volatile
    private var socket: WebSocket? = null

    override val incoming: Flow<String> = frames.receiveAsFlow()

    override suspend fun connect() {
        if (socket != null) {
            opened.await()
            return
        }
        val request = Request.Builder().url(httpUrl(url)).build()
        socket = client.newWebSocket(request, Listener())
        opened.await()
    }

    override suspend fun send(text: String) {
        val open = socket ?: throw IOException("relay $url is not connected")
        if (!open.send(text)) throw IOException("relay $url would not take the frame")
    }

    override suspend fun close() {
        socket?.close(NORMAL_CLOSURE, null)
        socket?.cancel()
        socket = null
        frames.close()
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Blocks this socket's reader when the buffer is full, which is
            // the point: the relay is then throttled by TCP rather than having
            // its events quietly thrown away. OkHttp gives each web socket its
            // own reader, so waiting here stalls this relay and no other.
            frames.trySendBlocking(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            opened.completeExceptionally(IOException("relay $url: ${t.message}", t))
            frames.close()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            opened.complete(Unit)
            frames.close()
        }
    }

    companion object {
        private const val NORMAL_CLOSURE = 1000

        /**
         * How many frames may wait to be verified. A relay's opening backlog
         * is a couple of hundred events per subscription; this is room for
         * several of those at once, and a ceiling on what one misbehaving
         * relay can hold in memory.
         */
        private const val FRAME_BUFFER = 4096

        /**
         * `readTimeout` is zero because a WebSocket read has no deadline; the
         * ping interval is what actually notices a socket that has gone away
         * on a phone moving between networks.
         */
        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** OkHttp wants http(s) for a WebSocket URL; relays are written ws(s). */
        fun httpUrl(relayUrl: String): String = when {
            relayUrl.startsWith("wss://", ignoreCase = true) -> "https://" + relayUrl.substring(6)
            relayUrl.startsWith("ws://", ignoreCase = true) -> "http://" + relayUrl.substring(5)
            else -> relayUrl
        }
    }
}
